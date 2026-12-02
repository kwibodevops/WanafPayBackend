-- Replace the V10 operation and hold checks while retaining all existing rows.
DO $$
DECLARE
    constraint_name TEXT;
BEGIN
    FOR constraint_name IN
        SELECT conname FROM pg_constraint
        WHERE conrelid = 'wallet_funding_operations'::regclass
          AND contype = 'c'
          AND pg_get_constraintdef(oid) LIKE '%CASH_OUT%'
    LOOP
        EXECUTE format('ALTER TABLE wallet_funding_operations DROP CONSTRAINT %I', constraint_name);
    END LOOP;
END;
$$;

ALTER TABLE wallet_funding_operations
    ALTER COLUMN operation TYPE VARCHAR(20),
    ADD COLUMN recipient_customer_id UUID REFERENCES customers(id),
    ADD CONSTRAINT wallet_operation_supported
        CHECK (operation IN ('TOP_UP', 'CASH_OUT', 'DOMESTIC_TRANSFER')),
    ADD CONSTRAINT wallet_operation_hold_required
        CHECK ((operation IN ('CASH_OUT', 'DOMESTIC_TRANSFER')) = (hold_id IS NOT NULL)),
    ADD CONSTRAINT wallet_operation_recipient_required CHECK (
        (operation = 'DOMESTIC_TRANSFER' AND recipient_customer_id IS NOT NULL
            AND recipient_customer_id <> customer_id)
        OR (operation <> 'DOMESTIC_TRANSFER' AND recipient_customer_id IS NULL)
    );

CREATE OR REPLACE FUNCTION ledger.guard_funding_hold_outcome() RETURNS trigger
LANGUAGE plpgsql AS $$
DECLARE
    provider_status TEXT;
    provider_reference UUID;
    provider_operation TEXT;
    provider_recipient UUID;
BEGIN
    SELECT p.status, p.id, p.operation, p.recipient_wallet_reference
    INTO provider_status, provider_reference, provider_operation, provider_recipient
    FROM wallet_funding_operations f
    JOIN partner_simulator_operations p ON p.id = f.partner_reference
    WHERE f.hold_id = OLD.id;

    IF FOUND THEN
        IF NEW.status = 'RELEASED' AND provider_status <> 'FAILED' THEN
            RAISE EXCEPTION 'Managed hold release requires definitive partner failure' USING ERRCODE = '23514';
        END IF;
        IF NEW.status = 'CONSUMED' AND (provider_status <> 'CONFIRMED' OR NOT EXISTS (
            SELECT 1 FROM ledger.journals
            WHERE id = NEW.consumed_journal_id AND movement = provider_operation
                AND partner_event_reference = 'funding:' || provider_reference::TEXT
                AND recipient_wallet_reference IS NOT DISTINCT FROM provider_recipient
        )) THEN
            RAISE EXCEPTION 'Managed hold consumption requires its confirmed partner debit' USING ERRCODE = '23514';
        END IF;
    END IF;
    RETURN NEW;
END;
$$;
