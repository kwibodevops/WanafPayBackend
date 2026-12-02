CREATE TABLE wallet_funding_operations (
    id UUID PRIMARY KEY,
    customer_id UUID NOT NULL REFERENCES customers(id),
    request_reference VARCHAR(100) NOT NULL CHECK (request_reference ~ '^[A-Za-z0-9][A-Za-z0-9._:-]{0,99}$'),
    operation VARCHAR(8) NOT NULL CHECK (operation IN ('TOP_UP', 'CASH_OUT')),
    amount_minor BIGINT NOT NULL CHECK (amount_minor > 0),
    partner_code VARCHAR(20) NOT NULL,
    currency_code VARCHAR(3) NOT NULL,
    partner_reference UUID NOT NULL UNIQUE REFERENCES partner_simulator_operations(id),
    hold_id UUID UNIQUE REFERENCES ledger.wallet_holds(id),
    journal_id UUID UNIQUE REFERENCES ledger.journals(id),
    status VARCHAR(12) NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING', 'CONFIRMED', 'FAILED')),
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    resolved_at TIMESTAMPTZ,
    UNIQUE (customer_id, request_reference),
    CHECK ((operation = 'CASH_OUT') = (hold_id IS NOT NULL)),
    CHECK ((status = 'CONFIRMED') = (journal_id IS NOT NULL)),
    CHECK ((status = 'PENDING') = (resolved_at IS NULL)),
    CHECK ((partner_code = 'SELCOM' AND currency_code = 'TZS')
        OR (partner_code = 'UAE_PARTNER' AND currency_code = 'AED'))
);

CREATE FUNCTION ledger.guard_funding_hold_outcome() RETURNS trigger
LANGUAGE plpgsql AS $$
DECLARE
    provider_status TEXT;
    provider_reference UUID;
BEGIN
    SELECT p.status, p.id INTO provider_status, provider_reference
    FROM wallet_funding_operations f
    JOIN partner_simulator_operations p ON p.id = f.partner_reference
    WHERE f.hold_id = OLD.id;

    IF FOUND THEN
        IF NEW.status = 'RELEASED' AND provider_status <> 'FAILED' THEN
            RAISE EXCEPTION 'Funding hold release requires definitive partner failure' USING ERRCODE = '23514';
        END IF;
        IF NEW.status = 'CONSUMED' AND (provider_status <> 'CONFIRMED' OR NOT EXISTS (
            SELECT 1 FROM ledger.journals
            WHERE id = NEW.consumed_journal_id AND movement = 'CASH_OUT'
                AND partner_event_reference = 'funding:' || provider_reference::TEXT
        )) THEN
            RAISE EXCEPTION 'Funding hold consumption requires its confirmed partner debit' USING ERRCODE = '23514';
        END IF;
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER protect_funding_hold_outcome
BEFORE UPDATE ON ledger.wallet_holds
FOR EACH ROW EXECUTE FUNCTION ledger.guard_funding_hold_outcome();
