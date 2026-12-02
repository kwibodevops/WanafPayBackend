CREATE TABLE reconciliation_runs (
    id UUID PRIMARY KEY,
    partner_code VARCHAR(20) NOT NULL,
    currency_code VARCHAR(3) NOT NULL,
    statement_reference VARCHAR(100) NOT NULL,
    from_at TIMESTAMPTZ NOT NULL,
    to_at TIMESTAMPTZ NOT NULL,
    categories TEXT NOT NULL,
    submitted_by VARCHAR(100) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    UNIQUE (partner_code, statement_reference),
    CHECK (from_at < to_at),
    CHECK ((partner_code='SELCOM' AND currency_code='TZS') OR (partner_code='UAE_PARTNER' AND currency_code='AED'))
);

CREATE TABLE reconciliation_items (
    run_id UUID NOT NULL REFERENCES reconciliation_runs(id),
    category VARCHAR(24) NOT NULL CHECK (category IN ('WALLET_BALANCE','TRANSACTION','FX_FEE','MERCHANT_SETTLEMENT')),
    reference VARCHAR(150) NOT NULL,
    expected_amount_minor NUMERIC(38,0),
    partner_amount_minor NUMERIC(38,0),
    outcome VARCHAR(20) NOT NULL CHECK (outcome IN ('MATCHED','MISSING_PARTNER','MISSING_LEDGER','AMOUNT_MISMATCH')),
    PRIMARY KEY(run_id, category, reference),
    CHECK (
        (outcome='MATCHED' AND expected_amount_minor IS NOT NULL AND partner_amount_minor IS NOT NULL
            AND partner_amount_minor=expected_amount_minor)
        OR (outcome='MISSING_PARTNER' AND expected_amount_minor IS NOT NULL AND partner_amount_minor IS NULL)
        OR (outcome='MISSING_LEDGER' AND expected_amount_minor IS NULL AND partner_amount_minor IS NOT NULL)
        OR (outcome='AMOUNT_MISMATCH' AND expected_amount_minor IS NOT NULL AND partner_amount_minor IS NOT NULL
            AND expected_amount_minor<>partner_amount_minor)
    )
);

CREATE INDEX reconciliation_exception_lookup ON reconciliation_items(run_id, outcome, category, reference);

CREATE TRIGGER protect_reconciliation_runs
BEFORE UPDATE OR DELETE OR TRUNCATE ON reconciliation_runs
FOR EACH STATEMENT EXECUTE FUNCTION ledger.reject_posted_change();

CREATE TRIGGER protect_reconciliation_items
BEFORE UPDATE OR DELETE OR TRUNCATE ON reconciliation_items
FOR EACH STATEMENT EXECUTE FUNCTION ledger.reject_posted_change();
