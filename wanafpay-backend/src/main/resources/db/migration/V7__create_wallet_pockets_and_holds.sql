CREATE TABLE ledger.pockets (
    id UUID PRIMARY KEY,
    wallet_reference UUID NOT NULL REFERENCES customer_onboarding(wallet_reference),
    name VARCHAR(60) NOT NULL CHECK (btrim(name) <> ''),
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    UNIQUE (id, wallet_reference)
);

CREATE UNIQUE INDEX wallet_pocket_name
    ON ledger.pockets (wallet_reference, lower(name));

CREATE TABLE ledger.pocket_moves (
    id UUID PRIMARY KEY,
    wallet_reference UUID NOT NULL,
    pocket_id UUID NOT NULL,
    request_reference VARCHAR(100) NOT NULL,
    direction VARCHAR(16) NOT NULL CHECK (direction IN ('TO_POCKET', 'TO_WALLET')),
    amount_minor BIGINT NOT NULL CHECK (amount_minor > 0),
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    UNIQUE (wallet_reference, request_reference),
    FOREIGN KEY (pocket_id, wallet_reference) REFERENCES ledger.pockets(id, wallet_reference)
);

CREATE INDEX pocket_moves_by_pocket ON ledger.pocket_moves (pocket_id);

CREATE TRIGGER protect_wallet_pocket_moves
BEFORE UPDATE OR DELETE OR TRUNCATE ON ledger.pocket_moves
FOR EACH STATEMENT EXECUTE FUNCTION ledger.reject_posted_change();

CREATE TABLE ledger.wallet_holds (
    id UUID PRIMARY KEY,
    wallet_reference UUID NOT NULL REFERENCES customer_onboarding(wallet_reference),
    request_reference VARCHAR(100) NOT NULL,
    amount_minor BIGINT NOT NULL CHECK (amount_minor > 0),
    status VARCHAR(10) NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE', 'RELEASED', 'CONSUMED')),
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    closed_at TIMESTAMPTZ,
    consumed_journal_id UUID UNIQUE REFERENCES ledger.journals(id),
    UNIQUE (wallet_reference, request_reference),
    CHECK ((status = 'ACTIVE') = (closed_at IS NULL)),
    CHECK ((status = 'CONSUMED') = (consumed_journal_id IS NOT NULL))
);

CREATE INDEX active_wallet_holds
    ON ledger.wallet_holds (wallet_reference) WHERE status = 'ACTIVE';

CREATE VIEW ledger.pocket_balances AS
SELECT p.id, p.wallet_reference, p.name, p.created_at,
       COALESCE(sum(CASE WHEN m.direction = 'TO_POCKET' THEN m.amount_minor
                        ELSE -m.amount_minor END), 0) AS balance_minor
FROM ledger.pockets p LEFT JOIN ledger.pocket_moves m ON m.pocket_id = p.id
GROUP BY p.id;

CREATE VIEW ledger.wallet_balances AS
SELECT w.wallet_reference, w.customer_id, w.currency_code,
       posted.amount AS posted_minor, allocated.amount AS allocated_minor,
       holds.amount AS held_minor,
       posted.amount - allocated.amount - holds.amount AS available_minor
FROM customer_onboarding w
CROSS JOIN LATERAL (
    SELECT COALESCE(sum(CASE WHEN e.side = 'CREDIT' THEN e.amount_minor ELSE -e.amount_minor END), 0) AS amount
    FROM ledger.accounts a JOIN ledger.entries e ON e.account_id = a.id
    WHERE a.wallet_reference = w.wallet_reference
) posted
CROSS JOIN LATERAL (
    SELECT COALESCE(sum(p.balance_minor), 0) AS amount
    FROM ledger.pocket_balances p WHERE p.wallet_reference = w.wallet_reference
) allocated
CROSS JOIN LATERAL (
    SELECT COALESCE(sum(h.amount_minor), 0) AS amount
    FROM ledger.wallet_holds h WHERE h.wallet_reference = w.wallet_reference AND h.status = 'ACTIVE'
) holds
WHERE w.mode = 'SIMULATED' AND w.status = 'WALLET_ACTIVE';

CREATE INDEX ledger_accounts_wallet_lookup ON ledger.accounts(wallet_reference);
CREATE INDEX ledger_journals_sender_history ON ledger.journals(wallet_reference, posted_at DESC);
CREATE INDEX ledger_journals_recipient_history ON ledger.journals(recipient_wallet_reference, posted_at DESC);
