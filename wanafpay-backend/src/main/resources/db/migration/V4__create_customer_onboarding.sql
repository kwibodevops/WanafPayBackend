CREATE TABLE customer_onboarding (
    customer_id UUID PRIMARY KEY REFERENCES customers(id),
    country_code VARCHAR(2) NOT NULL REFERENCES markets(country_code),
    currency_code VARCHAR(3) NOT NULL,
    partner_code VARCHAR(20) NOT NULL,
    mode VARCHAR(12) NOT NULL CHECK (mode = 'SIMULATED'),
    kyc_reference UUID NOT NULL UNIQUE,
    status VARCHAR(20) NOT NULL DEFAULT 'KYC_PENDING'
        CHECK (status IN ('KYC_PENDING', 'KYC_REJECTED', 'WALLET_PENDING', 'WALLET_ACTIVE')),
    wallet_reference UUID UNIQUE,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CHECK (
        (country_code = 'TZ' AND currency_code = 'TZS' AND partner_code = 'SELCOM')
        OR (country_code = 'AE' AND currency_code = 'AED' AND partner_code = 'UAE_PARTNER')
    ),
    CHECK ((status = 'WALLET_ACTIVE') = (wallet_reference IS NOT NULL))
);
