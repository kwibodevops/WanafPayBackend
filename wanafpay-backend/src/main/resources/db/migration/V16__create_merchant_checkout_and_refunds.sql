DO $$
DECLARE
    old_check TEXT;
BEGIN
    SELECT conname INTO STRICT old_check FROM pg_constraint
    WHERE conrelid = 'ledger.accounts'::regclass AND contype = 'c'
      AND pg_get_constraintdef(oid) LIKE '%PARTNER_CLEARING%'
      AND pg_get_constraintdef(oid) LIKE '%CUSTOMER_WALLET%';
    EXECUTE format('ALTER TABLE ledger.accounts DROP CONSTRAINT %I', old_check);
END;
$$;

ALTER TABLE ledger.accounts ADD COLUMN merchant_id UUID REFERENCES merchants(id),
    ADD CONSTRAINT ledger_account_owner_kind CHECK (
        (account_type = 'PARTNER_CLEARING' AND merchant_id IS NULL AND wallet_reference IS NULL AND account_key = 'CLEARING')
        OR (account_type = 'CUSTOMER_WALLET' AND merchant_id IS NULL AND wallet_reference IS NOT NULL
            AND account_key = 'WALLET:' || wallet_reference::TEXT)
        OR (account_type = 'MERCHANT_PAYABLE' AND merchant_id IS NOT NULL AND wallet_reference IS NULL
            AND account_key = 'MERCHANT:' || merchant_id::TEXT)
    );

ALTER TABLE ledger.journals DROP CONSTRAINT journals_movement_check,
    ADD COLUMN merchant_id UUID REFERENCES merchants(id),
    ADD CONSTRAINT journals_movement_check CHECK (movement IN (
        'TOP_UP', 'CASH_OUT', 'DOMESTIC_TRANSFER', 'XBR_SEND', 'XBR_RECEIVE', 'XBR_RETURN_DEBIT',
        'XBR_RETURN_CREDIT', 'MERCHANT_PAYMENT', 'MERCHANT_REFUND')),
    ADD CONSTRAINT ledger_merchant_journal_owner CHECK (
        (movement IN ('MERCHANT_PAYMENT', 'MERCHANT_REFUND')) = (merchant_id IS NOT NULL)
    );

CREATE TABLE merchant_payment_requests (
    id UUID PRIMARY KEY,
    merchant_id UUID NOT NULL REFERENCES merchants(id),
    branch_id UUID,
    kind VARCHAR(14) NOT NULL CHECK (kind IN ('CHECKOUT', 'STATIC_QR', 'DYNAMIC_QR', 'PAYMENT_LINK', 'INVOICE')),
    order_reference VARCHAR(100) NOT NULL,
    description VARCHAR(160) NOT NULL,
    currency_code VARCHAR(3) NOT NULL,
    amount_minor BIGINT,
    min_amount_minor BIGINT,
    max_amount_minor BIGINT,
    reusable BOOLEAN NOT NULL,
    due_at TIMESTAMPTZ,
    expires_at TIMESTAMPTZ,
    revoked_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    created_by VARCHAR(100) NOT NULL,
    UNIQUE(merchant_id, order_reference),
    UNIQUE(id, merchant_id),
    FOREIGN KEY(branch_id, merchant_id) REFERENCES merchant_branches(id, merchant_id),
    CHECK (
        (amount_minor IS NOT NULL AND amount_minor > 0 AND min_amount_minor IS NULL AND max_amount_minor IS NULL)
        OR (amount_minor IS NULL AND reusable AND min_amount_minor IS NOT NULL AND max_amount_minor IS NOT NULL
            AND min_amount_minor > 0 AND max_amount_minor >= min_amount_minor)
    ),
    CHECK (NOT reusable OR kind IN ('STATIC_QR', 'PAYMENT_LINK')),
    CHECK (kind <> 'STATIC_QR' OR reusable),
    CHECK ((kind = 'INVOICE') = (due_at IS NOT NULL)),
    CHECK (kind = 'STATIC_QR' OR expires_at IS NOT NULL)
);

CREATE TABLE merchant_payments (
    id UUID PRIMARY KEY,
    request_id UUID NOT NULL,
    merchant_id UUID NOT NULL REFERENCES merchants(id),
    customer_id UUID NOT NULL REFERENCES customers(id),
    pocket_id UUID REFERENCES ledger.pockets(id),
    request_reference VARCHAR(100) NOT NULL,
    amount_minor BIGINT NOT NULL CHECK (amount_minor > 0),
    currency_code VARCHAR(3) NOT NULL,
    journal_id UUID NOT NULL UNIQUE REFERENCES ledger.journals(id),
    confirmed_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    UNIQUE(request_id, customer_id, request_reference),
    UNIQUE(id, merchant_id),
    FOREIGN KEY(request_id, merchant_id) REFERENCES merchant_payment_requests(id, merchant_id)
);

CREATE TABLE merchant_refunds (
    id UUID PRIMARY KEY,
    payment_id UUID NOT NULL,
    merchant_id UUID NOT NULL REFERENCES merchants(id),
    request_reference VARCHAR(100) NOT NULL,
    amount_minor BIGINT NOT NULL CHECK (amount_minor > 0),
    requested_amount_minor BIGINT CHECK (requested_amount_minor = amount_minor),
    reason_code VARCHAR(40) NOT NULL,
    journal_id UUID NOT NULL UNIQUE REFERENCES ledger.journals(id),
    refunded_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    UNIQUE(payment_id, request_reference),
    FOREIGN KEY(payment_id, merchant_id) REFERENCES merchant_payments(id, merchant_id)
);

CREATE TRIGGER protect_merchant_payments
BEFORE UPDATE OR DELETE OR TRUNCATE ON merchant_payments
FOR EACH STATEMENT EXECUTE FUNCTION ledger.reject_posted_change();

CREATE TRIGGER protect_merchant_refunds
BEFORE UPDATE OR DELETE OR TRUNCATE ON merchant_refunds
FOR EACH STATEMENT EXECUTE FUNCTION ledger.reject_posted_change();

CREATE OR REPLACE FUNCTION ledger.enforce_wallet_hold_transition() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'INSERT' THEN
        IF NEW.status <> 'ACTIVE' THEN
            RAISE EXCEPTION 'Wallet holds must start active' USING ERRCODE = '23514';
        END IF;
        RETURN NEW;
    END IF;

    IF ROW(NEW.id, NEW.wallet_reference, NEW.request_reference, NEW.amount_minor, NEW.created_at)
       IS DISTINCT FROM
       ROW(OLD.id, OLD.wallet_reference, OLD.request_reference, OLD.amount_minor, OLD.created_at) THEN
        RAISE EXCEPTION 'Wallet hold identity and original amount are immutable' USING ERRCODE = '23514';
    END IF;

    IF OLD.status <> 'ACTIVE' OR NEW.status NOT IN ('RELEASED', 'CONSUMED') THEN
        RAISE EXCEPTION 'Only an active wallet hold can be closed' USING ERRCODE = '23514';
    END IF;

    IF NEW.status = 'CONSUMED' AND NOT EXISTS (
        SELECT 1 FROM ledger.journals
        WHERE id = NEW.consumed_journal_id AND movement IN ('CASH_OUT', 'DOMESTIC_TRANSFER', 'XBR_SEND', 'MERCHANT_PAYMENT')
    ) THEN
        RAISE EXCEPTION 'Hold consumption requires a debit journal' USING ERRCODE = '23514';
    END IF;

    RETURN NEW;
END;
$$;

