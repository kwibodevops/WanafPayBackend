ALTER TABLE ledger.journals ADD CONSTRAINT journal_hold_source_key
    UNIQUE (id, wallet_reference, amount_minor);

ALTER TABLE ledger.wallet_holds ADD CONSTRAINT wallet_hold_matching_debit
    FOREIGN KEY (consumed_journal_id, wallet_reference, amount_minor)
    REFERENCES ledger.journals (id, wallet_reference, amount_minor);

-- Refuse to install over an inconsistent existing hold instead of rewriting its history.
DO $$
BEGIN
    IF EXISTS (
        SELECT 1
        FROM ledger.wallet_holds h JOIN ledger.journals j ON j.id = h.consumed_journal_id
        WHERE j.movement = 'TOP_UP'
    ) THEN
        RAISE EXCEPTION 'An existing wallet hold references a top-up journal' USING ERRCODE = '23514';
    END IF;
END;
$$;

CREATE FUNCTION ledger.enforce_wallet_hold_transition() RETURNS trigger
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
        WHERE id = NEW.consumed_journal_id AND movement IN ('CASH_OUT', 'DOMESTIC_TRANSFER')
    ) THEN
        RAISE EXCEPTION 'Hold consumption requires a debit journal' USING ERRCODE = '23514';
    END IF;

    RETURN NEW;
END;
$$;

CREATE TRIGGER enforce_wallet_hold_transition
BEFORE INSERT OR UPDATE ON ledger.wallet_holds
FOR EACH ROW EXECUTE FUNCTION ledger.enforce_wallet_hold_transition();

CREATE TRIGGER protect_wallet_hold_history
BEFORE DELETE OR TRUNCATE ON ledger.wallet_holds
FOR EACH STATEMENT EXECUTE FUNCTION ledger.reject_posted_change();
