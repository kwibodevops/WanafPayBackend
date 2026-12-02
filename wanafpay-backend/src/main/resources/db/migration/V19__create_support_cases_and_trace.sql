CREATE TABLE support_cases (
    id UUID PRIMARY KEY,
    origin VARCHAR(16) NOT NULL CHECK (origin IN ('MANUAL','RECONCILIATION')),
    topic VARCHAR(20) NOT NULL CHECK (topic IN ('PAYMENT','TRANSFER','PAYOUT','REFUND','RECONCILIATION','OTHER')),
    summary VARCHAR(180) NOT NULL CHECK (btrim(summary) <> ''),
    transaction_reference VARCHAR(150),
    reconciliation_run_id UUID,
    reconciliation_category VARCHAR(24),
    reconciliation_reference VARCHAR(150),
    status VARCHAR(12) NOT NULL DEFAULT 'OPEN' CHECK (status IN ('OPEN','IN_PROGRESS','RESOLVED')),
    opened_by VARCHAR(100) NOT NULL,
    assigned_to VARCHAR(100),
    opened_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    resolved_at TIMESTAMPTZ,
    UNIQUE (reconciliation_run_id,reconciliation_category,reconciliation_reference),
    FOREIGN KEY (reconciliation_run_id,reconciliation_category,reconciliation_reference)
        REFERENCES reconciliation_items(run_id,category,reference) MATCH FULL,
    CHECK ((origin='RECONCILIATION') = (reconciliation_run_id IS NOT NULL)),
    CHECK ((status='RESOLVED') = (resolved_at IS NOT NULL)),
    CHECK (status='OPEN' OR assigned_to IS NOT NULL)
);

CREATE INDEX support_case_queue ON support_cases(status,updated_at DESC,id);
CREATE INDEX support_case_assignee ON support_cases(assigned_to,updated_at DESC,id);

CREATE TABLE support_case_events (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    case_id UUID NOT NULL REFERENCES support_cases(id),
    actor VARCHAR(100) NOT NULL,
    action VARCHAR(16) NOT NULL CHECK (action IN ('OPENED','ASSIGNED','NOTE','RESOLVED','REOPENED')),
    note VARCHAR(2000),
    assignee VARCHAR(100),
    occurred_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp()
);

CREATE INDEX support_case_timeline ON support_case_events(case_id,id);

CREATE TRIGGER protect_support_case_events
BEFORE UPDATE OR DELETE OR TRUNCATE ON support_case_events
FOR EACH STATEMENT EXECUTE FUNCTION ledger.reject_posted_change();

CREATE FUNCTION add_support_case_opened_event() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    INSERT INTO support_case_events (case_id,actor,action) VALUES (NEW.id,NEW.opened_by,'OPENED');
    RETURN NEW;
END;
$$;

CREATE TRIGGER support_case_opened AFTER INSERT ON support_cases
FOR EACH ROW EXECUTE FUNCTION add_support_case_opened_event();

CREATE FUNCTION queue_reconciliation_exception() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    INSERT INTO support_cases (id,origin,topic,summary,transaction_reference,
        reconciliation_run_id,reconciliation_category,reconciliation_reference,opened_by)
    VALUES (gen_random_uuid(),'RECONCILIATION','RECONCILIATION',
        'Reconciliation: ' || NEW.category || ' / ' || NEW.outcome,NEW.reference,
        NEW.run_id,NEW.category,NEW.reference,'system:reconciliation')
    ON CONFLICT (reconciliation_run_id,reconciliation_category,reconciliation_reference) DO NOTHING;
    RETURN NEW;
END;
$$;

CREATE TRIGGER queue_reconciliation_item_support_case AFTER INSERT ON reconciliation_items
FOR EACH ROW WHEN (NEW.outcome <> 'MATCHED') EXECUTE FUNCTION queue_reconciliation_exception();

INSERT INTO support_cases (id,origin,topic,summary,transaction_reference,
    reconciliation_run_id,reconciliation_category,reconciliation_reference,opened_by)
SELECT gen_random_uuid(),'RECONCILIATION','RECONCILIATION',
       'Reconciliation: ' || category || ' / ' || outcome,reference,run_id,category,reference,'system:reconciliation'
FROM reconciliation_items WHERE outcome <> 'MATCHED'
ON CONFLICT (reconciliation_run_id,reconciliation_category,reconciliation_reference) DO NOTHING;

CREATE VIEW support_transaction_trace AS
SELECT 'WALLET_OPERATION'::text AS kind, f.id, f.status::text AS status, f.operation::text AS operation,
    f.currency_code::text AS currency, f.amount_minor, f.created_at AS occurred_at, f.request_reference::text,
    ARRAY[f.partner_reference::text] AS partner_references,
    array_remove(ARRAY[f.journal_id::text],NULL) AS journal_ids,
    ARRAY[f.id::text,f.partner_reference::text,f.journal_id::text,f.hold_id::text,
          f.request_reference,'funding:' || f.partner_reference::text]::text[] AS search_keys
FROM wallet_funding_operations f
UNION ALL
SELECT 'PARTNER_OPERATION',p.id,p.status,p.operation,p.currency_code,p.amount_minor,p.created_at,p.request_reference,
    ARRAY[p.id::text],ARRAY[]::text[],ARRAY[p.id::text,p.request_reference]::text[]
FROM partner_simulator_operations p
UNION ALL
SELECT 'CROSS_BORDER',t.id,t.status,'CROSS_BORDER_TRANSFER',q.source_currency,q.total_debit_minor,t.consent_recorded_at,
    t.request_reference,p.partner_refs,p.journals,
    ARRAY[t.id::text,t.quote_id::text,t.hold_id::text,t.request_reference]::text[] || p.partner_refs || p.journals || p.event_keys
FROM cross_border_transfers t
JOIN cross_border_fx_quotes q ON q.id=t.quote_id
CROSS JOIN LATERAL (
    SELECT ARRAY(
        SELECT value FROM (
            SELECT a.id::text AS value FROM cross_border_simulator_attempts a WHERE a.transfer_id=t.id
            UNION SELECT a.sending_partner_reference FROM cross_border_simulator_attempts a WHERE a.transfer_id=t.id
            UNION SELECT e.sending_partner_reference FROM cross_border_settlement_events e WHERE e.transfer_id=t.id
            UNION SELECT e.receiving_partner_reference FROM cross_border_settlement_events e WHERE e.transfer_id=t.id
        ) refs WHERE value IS NOT NULL ORDER BY value
    ) AS partner_refs,
    ARRAY(
        SELECT value FROM (
            SELECT e.source_journal_id::text AS value FROM cross_border_settlement_events e WHERE e.transfer_id=t.id
            UNION SELECT e.destination_journal_id::text FROM cross_border_settlement_events e WHERE e.transfer_id=t.id
        ) ids WHERE value IS NOT NULL ORDER BY value
    ) AS journals,
    ARRAY(
        SELECT value FROM (
            SELECT e.id::text AS value FROM cross_border_settlement_events e WHERE e.transfer_id=t.id
            UNION SELECT 'XBR_' || e.event_type || ':' || e.sending_partner_reference FROM cross_border_settlement_events e WHERE e.transfer_id=t.id
            UNION SELECT 'XBR_' || e.event_type || ':' || e.receiving_partner_reference FROM cross_border_settlement_events e WHERE e.transfer_id=t.id
        ) keys ORDER BY value
    ) AS event_keys
) p
UNION ALL
SELECT 'MERCHANT_PAYMENT',p.id,'CONFIRMED','MERCHANT_PAYMENT',p.currency_code,p.amount_minor,p.confirmed_at,p.request_reference,
    ARRAY[]::text[],ARRAY[p.journal_id::text],
    ARRAY[p.id::text,p.request_id::text,p.journal_id::text,p.request_reference,r.order_reference]::text[]
FROM merchant_payments p JOIN merchant_payment_requests r ON r.id=p.request_id
UNION ALL
SELECT 'MERCHANT_REFUND',f.id,'CONFIRMED','MERCHANT_REFUND',p.currency_code,f.amount_minor,f.refunded_at,f.request_reference,
    ARRAY[]::text[],ARRAY[f.journal_id::text],
    ARRAY[f.id::text,f.payment_id::text,f.journal_id::text,f.request_reference]::text[]
FROM merchant_refunds f JOIN merchant_payments p ON p.id=f.payment_id
UNION ALL
SELECT 'MERCHANT_SETTLEMENT',s.id,s.status,'MERCHANT_PAYOUT',s.currency_code,s.amount_minor,s.requested_at,s.request_reference,
    ARRAY[]::text[],array_remove(ARRAY[s.journal_id::text],NULL),
    ARRAY[s.id::text,s.journal_id::text,s.request_reference]::text[]
FROM merchant_settlements s
UNION ALL
SELECT 'LEDGER_JOURNAL',j.id,'POSTED',j.movement,j.currency_code,j.amount_minor,j.posted_at,j.partner_event_reference,
    ARRAY[]::text[],ARRAY[j.id::text],
    ARRAY[j.id::text,j.partner_event_reference,j.wallet_reference::text,j.recipient_wallet_reference::text]::text[]
FROM ledger.journals j WHERE j.mode='SIMULATED';
