ALTER TABLE ledger.journals ALTER COLUMN wallet_reference DROP NOT NULL,
    DROP CONSTRAINT journals_movement_check,
    DROP CONSTRAINT ledger_merchant_journal_owner,
    ADD CONSTRAINT journals_movement_check CHECK (movement IN (
        'TOP_UP','CASH_OUT','DOMESTIC_TRANSFER','XBR_SEND','XBR_RECEIVE','XBR_RETURN_DEBIT',
        'XBR_RETURN_CREDIT','MERCHANT_PAYMENT','MERCHANT_REFUND','MERCHANT_PAYOUT')),
    ADD CONSTRAINT ledger_merchant_journal_owner CHECK (
        (movement IN ('MERCHANT_PAYMENT','MERCHANT_REFUND','MERCHANT_PAYOUT')) = (merchant_id IS NOT NULL)
    ),
    ADD CONSTRAINT ledger_journal_wallet_required CHECK (
        (movement = 'MERCHANT_PAYOUT') = (wallet_reference IS NULL)
    );

ALTER TABLE merchant_payment_requests
    ADD COLUMN sandbox_developer BOOLEAN NOT NULL DEFAULT false,
    DROP CONSTRAINT merchant_payment_requests_merchant_id_order_reference_key,
    ADD CONSTRAINT merchant_payment_request_order_environment
        UNIQUE (merchant_id, sandbox_developer, order_reference);

CREATE TABLE merchant_settlements (
    id UUID PRIMARY KEY,
    merchant_id UUID NOT NULL REFERENCES merchants(id),
    request_reference VARCHAR(100) NOT NULL,
    payout_change_id UUID NOT NULL REFERENCES merchant_payout_changes(id),
    amount_minor BIGINT NOT NULL CHECK (amount_minor > 0),
    currency_code VARCHAR(3) NOT NULL,
    status VARCHAR(12) NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING','CONFIRMED','FAILED')),
    journal_id UUID UNIQUE REFERENCES ledger.journals(id),
    requested_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    resolved_at TIMESTAMPTZ,
    UNIQUE (merchant_id, request_reference),
    CHECK ((status = 'CONFIRMED') = (journal_id IS NOT NULL)),
    CHECK ((status = 'PENDING') = (resolved_at IS NULL))
);
CREATE INDEX merchant_pending_settlement ON merchant_settlements(merchant_id) WHERE status='PENDING';

CREATE TABLE merchant_live_access (
    merchant_id UUID PRIMARY KEY REFERENCES merchants(id),
    status VARCHAR(12) NOT NULL DEFAULT 'UNDER_REVIEW' CHECK (status IN ('UNDER_REVIEW','APPROVED','DECLINED')),
    requested_by VARCHAR(100) NOT NULL,
    requested_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    decided_by VARCHAR(100),
    decided_at TIMESTAMPTZ,
    CHECK ((status = 'UNDER_REVIEW' AND decided_by IS NULL AND decided_at IS NULL)
        OR (status <> 'UNDER_REVIEW' AND decided_by IS NOT NULL AND decided_at IS NOT NULL
            AND decided_by <> requested_by))
);

CREATE TABLE merchant_api_credentials (
    id UUID PRIMARY KEY,
    merchant_id UUID NOT NULL REFERENCES merchants(id),
    environment VARCHAR(8) NOT NULL CHECK (environment IN ('SANDBOX','LIVE')),
    scope VARCHAR(20) NOT NULL CHECK (scope IN ('CHECKOUT_READ','CHECKOUT_WRITE')),
    secret_hash BYTEA NOT NULL UNIQUE CHECK (octet_length(secret_hash)=32),
    created_by VARCHAR(100) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    revoked_at TIMESTAMPTZ
);
CREATE INDEX merchant_credentials_lookup ON merchant_api_credentials(merchant_id, created_at DESC);

CREATE TABLE merchant_webhook_events (
    id UUID PRIMARY KEY,
    merchant_id UUID NOT NULL REFERENCES merchants(id),
    event_type VARCHAR(40) NOT NULL,
    subject_id UUID NOT NULL,
    payload TEXT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    attempt_count INTEGER NOT NULL DEFAULT 0 CHECK (attempt_count >= 0),
    delivered_at TIMESTAMPTZ,
    last_http_status INTEGER,
    UNIQUE(merchant_id,event_type,subject_id)
);
CREATE INDEX merchant_webhook_lookup ON merchant_webhook_events(merchant_id, created_at DESC);
