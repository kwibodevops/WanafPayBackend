CREATE TABLE transaction_limit_versions (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    country_code VARCHAR(2) NOT NULL REFERENCES markets(country_code),
    operation VARCHAR(24) NOT NULL CHECK (operation IN
        ('DOMESTIC_TRANSFER', 'CROSS_BORDER_TRANSFER', 'CASH_OUT', 'MERCHANT_PAYMENT')),
    max_amount_minor BIGINT NOT NULL CHECK (max_amount_minor > 0),
    review_from_minor BIGINT CHECK (review_from_minor > 0 AND review_from_minor <= max_amount_minor),
    created_by VARCHAR(100) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX transaction_limit_lookup
    ON transaction_limit_versions (country_code, operation, id DESC);

CREATE TABLE customer_risk_reviews (
    id UUID PRIMARY KEY,
    review_sequence BIGINT GENERATED ALWAYS AS IDENTITY UNIQUE,
    customer_id UUID NOT NULL REFERENCES customers(id),
    reason_code VARCHAR(40) NOT NULL CHECK (reason_code ~ '^[A-Z][A-Z0-9_]{2,39}$'),
    status VARCHAR(12) NOT NULL DEFAULT 'OPEN' CHECK (status IN ('OPEN', 'CLEARED', 'RESTRICTED')),
    opened_by VARCHAR(100) NOT NULL,
    opened_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    decided_by VARCHAR(100),
    decided_at TIMESTAMPTZ,
    decision_code VARCHAR(40) CHECK (decision_code ~ '^[A-Z][A-Z0-9_]{2,39}$'),
    CHECK (
        (status = 'OPEN' AND decided_by IS NULL AND decided_at IS NULL AND decision_code IS NULL)
        OR
        (status <> 'OPEN' AND decided_by IS NOT NULL AND decided_at IS NOT NULL AND decision_code IS NOT NULL)
    )
);

CREATE UNIQUE INDEX one_open_customer_review
    ON customer_risk_reviews (customer_id) WHERE status = 'OPEN';

CREATE INDEX customer_risk_review_lookup
    ON customer_risk_reviews (customer_id, review_sequence DESC);
