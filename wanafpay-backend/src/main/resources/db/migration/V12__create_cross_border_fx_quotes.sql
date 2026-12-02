CREATE TABLE cross_border_fx_quotes (
    id UUID PRIMARY KEY,
    sender_customer_id UUID NOT NULL REFERENCES customers(id),
    recipient_customer_id UUID NOT NULL REFERENCES customers(id),
    sender_wallet_reference UUID NOT NULL,
    recipient_wallet_reference UUID NOT NULL,
    request_reference VARCHAR(100) NOT NULL CHECK (request_reference ~ '^[A-Za-z0-9][A-Za-z0-9._:-]{0,99}$'),
    mode VARCHAR(12) NOT NULL DEFAULT 'SIMULATED' CHECK (mode = 'SIMULATED'),
    source_partner VARCHAR(20) NOT NULL,
    destination_partner VARCHAR(20) NOT NULL,
    source_currency VARCHAR(3) NOT NULL,
    destination_currency VARCHAR(3) NOT NULL,
    send_amount_minor BIGINT NOT NULL CHECK (send_amount_minor > 0),
    fee_minor BIGINT NOT NULL CHECK (fee_minor >= 0),
    total_debit_minor BIGINT NOT NULL,
    receive_amount_minor BIGINT NOT NULL CHECK (receive_amount_minor > 0),
    rate NUMERIC(24,12) NOT NULL CHECK (rate > 0),
    fee_bps INTEGER NOT NULL CHECK (fee_bps BETWEEN 0 AND 10000),
    rate_source VARCHAR(24) NOT NULL CHECK (rate_source = 'SIMULATED_FX_DESK'),
    created_at TIMESTAMPTZ NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL CHECK (expires_at > created_at),
    UNIQUE (sender_customer_id, request_reference),
    FOREIGN KEY (sender_wallet_reference, mode, source_partner, source_currency)
        REFERENCES customer_onboarding (wallet_reference, mode, partner_code, currency_code),
    FOREIGN KEY (recipient_wallet_reference, mode, destination_partner, destination_currency)
        REFERENCES customer_onboarding (wallet_reference, mode, partner_code, currency_code),
    CHECK (sender_customer_id <> recipient_customer_id),
    CHECK (sender_wallet_reference <> recipient_wallet_reference),
    CHECK (total_debit_minor::NUMERIC = send_amount_minor::NUMERIC + fee_minor),
    CHECK (fee_minor = ceil(send_amount_minor::NUMERIC * fee_bps / 10000)),
    CHECK (receive_amount_minor = round(send_amount_minor::NUMERIC * rate)),
    CHECK ((source_currency = 'TZS' AND destination_currency = 'AED'
            AND source_partner = 'SELCOM' AND destination_partner = 'UAE_PARTNER')
        OR (source_currency = 'AED' AND destination_currency = 'TZS'
            AND source_partner = 'UAE_PARTNER' AND destination_partner = 'SELCOM'))
);

CREATE FUNCTION reject_fx_quote_change() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'Issued FX quotes are immutable' USING ERRCODE = '23514';
END;
$$;

CREATE TRIGGER protect_issued_fx_quote
BEFORE UPDATE OR DELETE OR TRUNCATE ON cross_border_fx_quotes
FOR EACH STATEMENT EXECUTE FUNCTION reject_fx_quote_change();
