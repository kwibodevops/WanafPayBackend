ALTER TABLE ledger.accounts DROP CONSTRAINT ledger_account_owner_kind,
    ADD CONSTRAINT ledger_account_owner_kind CHECK (
        (account_type = 'PARTNER_CLEARING' AND merchant_id IS NULL AND wallet_reference IS NULL AND account_key = 'CLEARING')
        OR (account_type = 'ADJUSTMENT_CLEARING' AND merchant_id IS NULL AND wallet_reference IS NULL
            AND account_key = 'ADJUSTMENT_CLEARING')
        OR (account_type = 'CUSTOMER_WALLET' AND merchant_id IS NULL AND wallet_reference IS NOT NULL
            AND account_key = 'WALLET:' || wallet_reference::TEXT)
        OR (account_type = 'MERCHANT_PAYABLE' AND merchant_id IS NOT NULL AND wallet_reference IS NULL
            AND account_key = 'MERCHANT:' || merchant_id::TEXT)
    );

ALTER TABLE ledger.journals DROP CONSTRAINT journals_movement_check,
    ADD CONSTRAINT journals_movement_check CHECK (movement IN (
        'TOP_UP','CASH_OUT','DOMESTIC_TRANSFER','XBR_SEND','XBR_RECEIVE','XBR_RETURN_DEBIT','XBR_RETURN_CREDIT',
        'MERCHANT_PAYMENT','MERCHANT_REFUND','MERCHANT_PAYOUT','ADJUSTMENT_CREDIT','ADJUSTMENT_DEBIT'
    ));

CREATE TABLE wallet_adjustments (
    id UUID PRIMARY KEY,
    case_id UUID NOT NULL REFERENCES support_cases(id),
    wallet_reference UUID NOT NULL REFERENCES customer_onboarding(wallet_reference),
    currency_code VARCHAR(3) NOT NULL,
    expected_balance_minor NUMERIC(38,0) NOT NULL,
    partner_balance_minor NUMERIC(38,0) NOT NULL,
    direction VARCHAR(6) NOT NULL CHECK (direction IN ('CREDIT','DEBIT')),
    amount_minor BIGINT NOT NULL CHECK (amount_minor>0),
    reason VARCHAR(500) NOT NULL CHECK (btrim(reason)<>''),
    status VARCHAR(10) NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING','APPROVED','REJECTED')),
    proposed_by VARCHAR(100) NOT NULL,
    proposed_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    decided_by VARCHAR(100),
    decided_at TIMESTAMPTZ,
    decision_note VARCHAR(500),
    journal_id UUID UNIQUE REFERENCES ledger.journals(id),
    CHECK ((direction='CREDIT' AND partner_balance_minor-expected_balance_minor=amount_minor)
        OR (direction='DEBIT' AND expected_balance_minor-partner_balance_minor=amount_minor)),
    CHECK ((status='APPROVED') = (journal_id IS NOT NULL)),
    CHECK ((status='PENDING' AND decided_by IS NULL AND decided_at IS NULL AND decision_note IS NULL)
        OR (status<>'PENDING' AND decided_by IS NOT NULL AND decided_by<>proposed_by
            AND decided_at IS NOT NULL AND decision_note IS NOT NULL))
);
CREATE UNIQUE INDEX active_case_adjustment ON wallet_adjustments(case_id) WHERE status IN ('PENDING','APPROVED');

CREATE TABLE customer_operation_notifications (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    customer_id UUID NOT NULL REFERENCES customers(id),
    event_type VARCHAR(32) NOT NULL,
    direction VARCHAR(8) NOT NULL CHECK (direction IN ('IN','OUT','STATUS')),
    subject_id UUID NOT NULL,
    journal_id UUID REFERENCES ledger.journals(id),
    currency_code VARCHAR(3),
    amount_minor BIGINT,
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    read_at TIMESTAMPTZ,
    UNIQUE (customer_id,event_type,direction,subject_id)
);
CREATE INDEX customer_notification_queue ON customer_operation_notifications(customer_id,created_at DESC,id);

CREATE FUNCTION notify_customer_journal() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    INSERT INTO customer_operation_notifications
        (customer_id,event_type,direction,subject_id,journal_id,currency_code,amount_minor,created_at)
    SELECT w.customer_id,NEW.movement,
        CASE WHEN NEW.movement IN ('TOP_UP','XBR_RECEIVE','XBR_RETURN_CREDIT','MERCHANT_REFUND','ADJUSTMENT_CREDIT')
             THEN 'IN' ELSE 'OUT' END,
        NEW.id,NEW.id,NEW.currency_code,NEW.amount_minor,NEW.posted_at
    FROM customer_onboarding w WHERE w.wallet_reference=NEW.wallet_reference AND w.mode=NEW.mode
    UNION ALL
    SELECT w.customer_id,NEW.movement,'IN',NEW.id,NEW.id,NEW.currency_code,NEW.amount_minor,NEW.posted_at
    FROM customer_onboarding w WHERE w.wallet_reference=NEW.recipient_wallet_reference AND w.mode=NEW.mode
    ON CONFLICT (customer_id,event_type,direction,subject_id) DO NOTHING;
    RETURN NEW;
END;
$$;

CREATE TRIGGER notify_customer_posted_journal AFTER INSERT ON ledger.journals
FOR EACH ROW EXECUTE FUNCTION notify_customer_journal();

CREATE FUNCTION notify_customer_transfer_status() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    INSERT INTO customer_operation_notifications
        (customer_id,event_type,direction,subject_id,currency_code,amount_minor)
    SELECT NEW.sender_customer_id,'XBR_' || NEW.status,'STATUS',NEW.id,q.source_currency,q.total_debit_minor
    FROM cross_border_fx_quotes q WHERE q.id=NEW.quote_id
    ON CONFLICT (customer_id,event_type,direction,subject_id) DO NOTHING;
    RETURN NEW;
END;
$$;

CREATE TRIGGER notify_customer_transfer_terminal_status AFTER UPDATE OF status ON cross_border_transfers
FOR EACH ROW WHEN (OLD.status IS DISTINCT FROM NEW.status AND NEW.status IN ('FAILED','RETURNED'))
EXECUTE FUNCTION notify_customer_transfer_status();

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
        WHERE id = NEW.consumed_journal_id AND movement IN ('CASH_OUT', 'DOMESTIC_TRANSFER', 'XBR_SEND', 'MERCHANT_PAYMENT', 'ADJUSTMENT_DEBIT')
    ) THEN
        RAISE EXCEPTION 'Hold consumption requires a debit journal' USING ERRCODE = '23514';
    END IF;

    RETURN NEW;
END;
$$;

CREATE FUNCTION ledger.require_approved_adjustment() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM wallet_adjustments a WHERE a.journal_id=NEW.id AND a.status='APPROVED'
            AND NEW.partner_event_reference='adjustment:' || a.id::TEXT
            AND a.wallet_reference=NEW.wallet_reference AND a.currency_code=NEW.currency_code
            AND a.amount_minor=NEW.amount_minor AND NEW.movement='ADJUSTMENT_' || a.direction
    ) THEN
        RAISE EXCEPTION 'Adjustment journal requires its matching approved case decision' USING ERRCODE='23514';
    END IF;
    RETURN NULL;
END;
$$;

CREATE CONSTRAINT TRIGGER require_approved_adjustment
AFTER INSERT ON ledger.journals DEFERRABLE INITIALLY DEFERRED
FOR EACH ROW WHEN (NEW.movement IN ('ADJUSTMENT_CREDIT','ADJUSTMENT_DEBIT'))
EXECUTE FUNCTION ledger.require_approved_adjustment();
