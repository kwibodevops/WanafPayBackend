CREATE TABLE partner_simulator_operations (
    id UUID PRIMARY KEY,
    mode VARCHAR(12) NOT NULL DEFAULT 'SIMULATED' CHECK (mode = 'SIMULATED'),
    partner_code VARCHAR(20) NOT NULL,
    currency_code VARCHAR(3) NOT NULL,
    operation VARCHAR(20) NOT NULL CHECK (operation IN ('TOP_UP', 'CASH_OUT', 'DOMESTIC_TRANSFER')),
    request_reference VARCHAR(100) NOT NULL CHECK (request_reference ~ '^[A-Za-z0-9][A-Za-z0-9._:-]{0,99}$'),
    wallet_reference UUID NOT NULL,
    recipient_wallet_reference UUID,
    amount_minor BIGINT NOT NULL CHECK (amount_minor > 0),
    status VARCHAR(12) NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING', 'CONFIRMED', 'FAILED')),
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    resolved_at TIMESTAMPTZ,
    UNIQUE (partner_code, request_reference),
    FOREIGN KEY (wallet_reference, mode, partner_code, currency_code)
        REFERENCES customer_onboarding(wallet_reference, mode, partner_code, currency_code),
    FOREIGN KEY (recipient_wallet_reference, mode, partner_code, currency_code)
        REFERENCES customer_onboarding(wallet_reference, mode, partner_code, currency_code),
    CHECK ((partner_code = 'SELCOM' AND currency_code = 'TZS')
        OR (partner_code = 'UAE_PARTNER' AND currency_code = 'AED')),
    CHECK ((status = 'PENDING') = (resolved_at IS NULL)),
    CHECK (
        (operation = 'DOMESTIC_TRANSFER' AND recipient_wallet_reference IS NOT NULL
            AND recipient_wallet_reference <> wallet_reference)
        OR (operation IN ('TOP_UP', 'CASH_OUT') AND recipient_wallet_reference IS NULL)
    )
);
