CREATE TABLE customers (
    id UUID PRIMARY KEY,
    phone VARCHAR(16) NOT NULL UNIQUE CHECK (phone ~ '^[+][1-9][0-9]{7,14}$'),
    country_code VARCHAR(2) NOT NULL REFERENCES markets(country_code),
    pin_hash TEXT,
    phone_verified_at TIMESTAMPTZ,
    pin_changed_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CHECK ((phone_verified_at IS NULL) = (pin_hash IS NULL)),
    CHECK ((pin_changed_at IS NULL) = (pin_hash IS NULL))
);

CREATE TABLE customer_otp_challenges (
    id UUID PRIMARY KEY,
    customer_id UUID NOT NULL REFERENCES customers(id),
    purpose VARCHAR(16) NOT NULL CHECK (purpose IN ('REGISTRATION', 'RECOVERY')),
    code_mac BYTEA NOT NULL CHECK (octet_length(code_mac) = 32),
    issued_at TIMESTAMPTZ NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL CHECK (expires_at > issued_at),
    failed_attempts SMALLINT NOT NULL DEFAULT 0 CHECK (failed_attempts BETWEEN 0 AND 5),
    closed_at TIMESTAMPTZ
);

CREATE INDEX customer_otp_history
    ON customer_otp_challenges (customer_id, issued_at DESC);
