ALTER TABLE cross_border_transfers DROP CONSTRAINT cross_border_transfers_status_check,
    ADD CONSTRAINT cross_border_transfers_status_check
        CHECK (status IN ('PENDING', 'ACCEPTED', 'FALLBACK_AVAILABLE', 'FAILED', 'DELIVERED', 'RETURNED'));

ALTER TABLE cross_border_simulator_attempts
    ADD COLUMN sending_partner_reference VARCHAR(100),
    ADD CONSTRAINT cross_border_attempt_scope UNIQUE (id, transfer_id);

ALTER TABLE ledger.journals DROP CONSTRAINT journals_movement_check,
    ADD CONSTRAINT journals_movement_check CHECK (movement IN
        ('TOP_UP', 'CASH_OUT', 'DOMESTIC_TRANSFER',
         'XBR_SEND', 'XBR_RECEIVE', 'XBR_RETURN_DEBIT', 'XBR_RETURN_CREDIT'));

-- Keep the original wallet-reference rules for existing movements and extend them to the new one-wallet legs.
DO $$
DECLARE
    old_check TEXT;
BEGIN
    SELECT conname INTO STRICT old_check FROM pg_constraint
    WHERE conrelid = 'ledger.journals'::regclass AND contype = 'c'
      AND pg_get_constraintdef(oid) LIKE '%recipient_wallet_reference%'
      AND pg_get_constraintdef(oid) LIKE '%DOMESTIC_TRANSFER%';
    EXECUTE format('ALTER TABLE ledger.journals DROP CONSTRAINT %I', old_check);
END;
$$;

ALTER TABLE ledger.journals ADD CONSTRAINT journal_recipient_scope CHECK (
    (movement = 'DOMESTIC_TRANSFER' AND recipient_wallet_reference IS NOT NULL
        AND recipient_wallet_reference <> wallet_reference)
    OR (movement <> 'DOMESTIC_TRANSFER' AND recipient_wallet_reference IS NULL)
);

CREATE TABLE cross_border_settlement_events (
    id UUID PRIMARY KEY,
    transfer_id UUID NOT NULL REFERENCES cross_border_transfers(id),
    attempt_id UUID NOT NULL,
    event_type VARCHAR(10) NOT NULL CHECK (event_type IN ('DELIVERED', 'RETURNED')),
    source_partner VARCHAR(20) NOT NULL,
    destination_partner VARCHAR(20) NOT NULL,
    sending_partner_reference VARCHAR(100) NOT NULL,
    receiving_partner_reference VARCHAR(100) NOT NULL,
    source_amount_minor BIGINT NOT NULL CHECK (source_amount_minor > 0),
    destination_amount_minor BIGINT NOT NULL CHECK (destination_amount_minor >= 0),
    source_journal_id UUID UNIQUE REFERENCES ledger.journals(id),
    destination_journal_id UUID UNIQUE REFERENCES ledger.journals(id),
    recorded_by VARCHAR(100) NOT NULL,
    recorded_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    UNIQUE (transfer_id, event_type),
    UNIQUE (source_partner, event_type, sending_partner_reference),
    UNIQUE (destination_partner, event_type, receiving_partner_reference),
    FOREIGN KEY (attempt_id, transfer_id) REFERENCES cross_border_simulator_attempts(id, transfer_id),
    CHECK (event_type <> 'DELIVERED' OR destination_amount_minor > 0)
);

CREATE OR REPLACE FUNCTION ledger.guard_cross_border_hold() RETURNS trigger
LANGUAGE plpgsql AS $$
DECLARE
    transfer_status TEXT;
    transfer_ref UUID;
BEGIN
    SELECT status, id INTO transfer_status, transfer_ref FROM cross_border_transfers WHERE hold_id = OLD.id;
    IF NOT FOUND THEN
        RETURN NEW;
    END IF;
    IF NEW.status = 'RELEASED' AND transfer_status NOT IN ('FAILED', 'RETURNED') THEN
        RAISE EXCEPTION 'Cross-border hold release requires final failure or return' USING ERRCODE = '23514';
    END IF;
    IF NEW.status = 'CONSUMED' AND (transfer_status <> 'ACCEPTED' OR NOT EXISTS (
        SELECT 1 FROM ledger.journals j
        JOIN cross_border_settlement_events e ON e.transfer_id = transfer_ref AND e.event_type = 'DELIVERED'
        WHERE j.id = NEW.consumed_journal_id AND j.movement = 'XBR_SEND'
            AND j.partner_event_reference = 'xbr:send:' || e.id::TEXT
    )) THEN
        RAISE EXCEPTION 'Cross-border hold requires its confirmed delivery debit' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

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
        WHERE id = NEW.consumed_journal_id AND movement IN ('CASH_OUT', 'DOMESTIC_TRANSFER', 'XBR_SEND')
    ) THEN
        RAISE EXCEPTION 'Hold consumption requires a debit journal' USING ERRCODE = '23514';
    END IF;

    RETURN NEW;
END;
$$;

