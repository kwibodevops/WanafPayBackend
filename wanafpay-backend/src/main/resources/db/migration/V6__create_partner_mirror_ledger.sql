CREATE SCHEMA ledger;

ALTER TABLE customer_onboarding ADD CONSTRAINT onboarding_wallet_scope_unique
    UNIQUE (wallet_reference, mode, partner_code, currency_code);

CREATE TABLE ledger.accounts (
    id UUID PRIMARY KEY,
    mode VARCHAR(12) NOT NULL CHECK (mode = 'SIMULATED'),
    partner_code VARCHAR(20) NOT NULL,
    currency_code VARCHAR(3) NOT NULL,
    account_key TEXT NOT NULL,
    account_type VARCHAR(24) NOT NULL,
    wallet_reference UUID,
    UNIQUE (mode, partner_code, currency_code, account_key),
    UNIQUE (id, mode, partner_code, currency_code),
    FOREIGN KEY (wallet_reference, mode, partner_code, currency_code)
        REFERENCES customer_onboarding (wallet_reference, mode, partner_code, currency_code),
    CHECK (
        (account_type = 'PARTNER_CLEARING' AND wallet_reference IS NULL AND account_key = 'CLEARING')
        OR (account_type = 'CUSTOMER_WALLET' AND wallet_reference IS NOT NULL
            AND account_key = 'WALLET:' || wallet_reference::TEXT)
    )
);

CREATE TABLE ledger.journals (
    id UUID PRIMARY KEY,
    mode VARCHAR(12) NOT NULL CHECK (mode = 'SIMULATED'),
    partner_code VARCHAR(20) NOT NULL,
    currency_code VARCHAR(3) NOT NULL,
    partner_event_reference VARCHAR(100) NOT NULL CHECK (btrim(partner_event_reference) <> ''),
    movement VARCHAR(20) NOT NULL CHECK (movement IN ('TOP_UP', 'CASH_OUT', 'DOMESTIC_TRANSFER')),
    wallet_reference UUID NOT NULL,
    recipient_wallet_reference UUID,
    amount_minor BIGINT NOT NULL CHECK (amount_minor > 0),
    posted_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    UNIQUE (mode, partner_code, partner_event_reference),
    UNIQUE (id, mode, partner_code, currency_code),
    FOREIGN KEY (wallet_reference, mode, partner_code, currency_code)
        REFERENCES customer_onboarding (wallet_reference, mode, partner_code, currency_code),
    FOREIGN KEY (recipient_wallet_reference, mode, partner_code, currency_code)
        REFERENCES customer_onboarding (wallet_reference, mode, partner_code, currency_code),
    CHECK (
        (movement = 'DOMESTIC_TRANSFER' AND recipient_wallet_reference IS NOT NULL
            AND recipient_wallet_reference <> wallet_reference)
        OR (movement IN ('TOP_UP', 'CASH_OUT') AND recipient_wallet_reference IS NULL)
    )
);

CREATE TABLE ledger.entries (
    journal_id UUID NOT NULL,
    account_id UUID NOT NULL,
    mode VARCHAR(12) NOT NULL,
    partner_code VARCHAR(20) NOT NULL,
    currency_code VARCHAR(3) NOT NULL,
    side VARCHAR(6) NOT NULL CHECK (side IN ('DEBIT', 'CREDIT')),
    amount_minor BIGINT NOT NULL CHECK (amount_minor > 0),
    PRIMARY KEY (journal_id, side),
    UNIQUE (journal_id, account_id),
    FOREIGN KEY (journal_id, mode, partner_code, currency_code)
        REFERENCES ledger.journals (id, mode, partner_code, currency_code),
    FOREIGN KEY (account_id, mode, partner_code, currency_code)
        REFERENCES ledger.accounts (id, mode, partner_code, currency_code)
);

CREATE INDEX ledger_entries_account_lookup ON ledger.entries (account_id);

CREATE FUNCTION ledger.reject_posted_change() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'Posted ledger data is append-only' USING ERRCODE = '23514';
END;
$$;

CREATE TRIGGER protect_ledger_accounts
BEFORE UPDATE OR DELETE OR TRUNCATE ON ledger.accounts
FOR EACH STATEMENT EXECUTE FUNCTION ledger.reject_posted_change();

CREATE TRIGGER protect_ledger_journals
BEFORE UPDATE OR DELETE OR TRUNCATE ON ledger.journals
FOR EACH STATEMENT EXECUTE FUNCTION ledger.reject_posted_change();

CREATE TRIGGER protect_ledger_entries
BEFORE UPDATE OR DELETE OR TRUNCATE ON ledger.entries
FOR EACH STATEMENT EXECUTE FUNCTION ledger.reject_posted_change();

CREATE FUNCTION ledger.require_balanced_journal() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM ledger.entries
        WHERE journal_id = NEW.id
        GROUP BY journal_id
        HAVING count(*) = 2 AND min(amount_minor) = NEW.amount_minor
            AND max(amount_minor) = NEW.amount_minor
    ) THEN
        RAISE EXCEPTION 'Ledger journal % requires one equal debit and credit', NEW.id
            USING ERRCODE = '23514';
    END IF;
    RETURN NULL;
END;
$$;

CREATE CONSTRAINT TRIGGER journal_must_balance
AFTER INSERT ON ledger.journals DEFERRABLE INITIALLY DEFERRED
FOR EACH ROW EXECUTE FUNCTION ledger.require_balanced_journal();
