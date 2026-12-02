CREATE TABLE merchants (
    id UUID PRIMARY KEY,
    country_code VARCHAR(2) NOT NULL REFERENCES markets(country_code),
    legal_name VARCHAR(120) NOT NULL CHECK (btrim(legal_name) <> ''),
    registration_number VARCHAR(60) NOT NULL,
    business_evidence_ref VARCHAR(100) NOT NULL,
    ownership_evidence_ref VARCHAR(100) NOT NULL,
    settlement_evidence_ref VARCHAR(100) NOT NULL,
    kyb_status VARCHAR(12) NOT NULL DEFAULT 'SUBMITTED' CHECK (kyb_status IN ('SUBMITTED','APPROVED','REJECTED')),
    submitted_by VARCHAR(100) NOT NULL,
    submitted_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    decided_by VARCHAR(100),
    decided_at TIMESTAMPTZ,
    decision_code VARCHAR(40),
    UNIQUE (country_code, registration_number),
    CHECK (
        (kyb_status = 'SUBMITTED' AND decided_by IS NULL AND decided_at IS NULL AND decision_code IS NULL)
        OR (kyb_status <> 'SUBMITTED' AND decided_by IS NOT NULL AND decided_at IS NOT NULL AND decision_code IS NOT NULL)
    )
);

CREATE TABLE merchant_branches (
    id UUID PRIMARY KEY,
    merchant_id UUID NOT NULL REFERENCES merchants(id),
    name VARCHAR(80) NOT NULL CHECK (btrim(name) <> ''),
    UNIQUE (id, merchant_id)
);

CREATE UNIQUE INDEX merchant_branch_name ON merchant_branches (merchant_id, lower(name));

CREATE TABLE merchant_staff (
    merchant_id UUID NOT NULL REFERENCES merchants(id),
    username VARCHAR(100) NOT NULL,
    role VARCHAR(10) NOT NULL CHECK (role IN ('OWNER','FINANCE','CASHIER')),
    branch_id UUID,
    updated_by VARCHAR(100) NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    revoked_at TIMESTAMPTZ,
    PRIMARY KEY (merchant_id, username),
    FOREIGN KEY (branch_id, merchant_id) REFERENCES merchant_branches(id, merchant_id),
    CHECK ((role = 'CASHIER') = (branch_id IS NOT NULL)),
    CHECK (role <> 'OWNER' OR revoked_at IS NULL)
);

CREATE UNIQUE INDEX merchant_one_owner ON merchant_staff (merchant_id) WHERE role = 'OWNER';

CREATE TABLE merchant_payout_changes (
    id UUID PRIMARY KEY,
    merchant_id UUID NOT NULL REFERENCES merchants(id),
    destination_ref VARCHAR(100) NOT NULL,
    destination_last_four VARCHAR(4) NOT NULL CHECK (destination_last_four ~ '^[0-9]{4}$'),
    rail VARCHAR(14) NOT NULL CHECK (rail IN ('BANK','MOBILE_MONEY')),
    schedule VARCHAR(8) NOT NULL CHECK (schedule IN ('MANUAL','DAILY')),
    status VARCHAR(12) NOT NULL DEFAULT 'PENDING' CHECK (status IN ('PENDING','APPROVED','REJECTED')),
    proposed_by VARCHAR(100) NOT NULL,
    proposed_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    decided_by VARCHAR(100),
    decided_at TIMESTAMPTZ,
    decision_code VARCHAR(40),
    CHECK (
        (status = 'PENDING' AND decided_by IS NULL AND decided_at IS NULL AND decision_code IS NULL)
        OR (status <> 'PENDING' AND decided_by IS NOT NULL AND decided_at IS NOT NULL AND decision_code IS NOT NULL
            AND decided_by <> proposed_by)
    )
);

CREATE UNIQUE INDEX merchant_pending_payout_change
    ON merchant_payout_changes (merchant_id) WHERE status = 'PENDING';

CREATE INDEX merchant_payout_history
    ON merchant_payout_changes (merchant_id, decided_at DESC) WHERE status = 'APPROVED';

CREATE TABLE merchant_admin_events (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    merchant_id UUID NOT NULL REFERENCES merchants(id),
    actor VARCHAR(100) NOT NULL,
    action VARCHAR(40) NOT NULL,
    subject_ref TEXT,
    occurred_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp()
);
