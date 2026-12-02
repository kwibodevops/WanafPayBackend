CREATE TABLE cross_border_transfers (
    id UUID PRIMARY KEY,
    quote_id UUID NOT NULL UNIQUE REFERENCES cross_border_fx_quotes(id),
    sender_customer_id UUID NOT NULL REFERENCES customers(id),
    request_reference VARCHAR(100) NOT NULL,
    purpose_code VARCHAR(24) NOT NULL CHECK (purpose_code IN ('FAMILY_SUPPORT', 'PERSONAL_TRANSFER')),
    hold_id UUID NOT NULL UNIQUE REFERENCES ledger.wallet_holds(id),
    consent_recorded_by VARCHAR(100) NOT NULL,
    consent_recorded_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    status VARCHAR(24) NOT NULL DEFAULT 'PENDING'
        CHECK (status IN ('PENDING', 'ACCEPTED', 'FALLBACK_AVAILABLE', 'FAILED')),
    UNIQUE (sender_customer_id, request_reference)
);

CREATE TABLE cross_border_simulator_attempts (
    id UUID PRIMARY KEY,
    transfer_id UUID NOT NULL REFERENCES cross_border_transfers(id),
    route VARCHAR(8) NOT NULL CHECK (route IN ('DIRECT', 'TERRAPAY')),
    status VARCHAR(12) NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING', 'ACCEPTED', 'FAILED')),
    submitted_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    resolved_at TIMESTAMPTZ,
    UNIQUE (transfer_id, route),
    CHECK ((status = 'PENDING') = (resolved_at IS NULL))
);

CREATE FUNCTION ledger.guard_cross_border_hold() RETURNS trigger
LANGUAGE plpgsql AS $$
DECLARE
    transfer_status TEXT;
BEGIN
    SELECT status INTO transfer_status FROM cross_border_transfers WHERE hold_id = OLD.id;
    IF FOUND AND (NEW.status <> 'RELEASED' OR transfer_status <> 'FAILED') THEN
        RAISE EXCEPTION 'Cross-border hold can only be released after final failure at this stage'
            USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER protect_cross_border_hold
BEFORE UPDATE ON ledger.wallet_holds
FOR EACH ROW EXECUTE FUNCTION ledger.guard_cross_border_hold();
