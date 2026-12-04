-- Merchant dashboard support: notifications, merchant support tickets and payment list details.

-- 1. Merchant notifications ------------------------------------------------------------
-- audience decides which merchant roles see a notification:
--   ALL       every active team member
--   PAYMENTS  OWNER, FINANCE, SUPPORT (and a CASHIER of the same branch)
--   FINANCE   OWNER, FINANCE
--   USER      OWNER and the one recipient username
CREATE TABLE merchant_notifications (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    merchant_id UUID NOT NULL REFERENCES merchants(id),
    event_type VARCHAR(32) NOT NULL CHECK (event_type IN (
        'PAYMENT_RECEIVED', 'REFUND_SENT', 'SETTLEMENT_CONFIRMED', 'SETTLEMENT_FAILED',
        'KYB_APPROVED', 'KYB_REJECTED', 'LIVE_ACCESS_APPROVED', 'LIVE_ACCESS_DECLINED',
        'SUPPORT_REPLY', 'SUPPORT_RESOLVED')),
    audience VARCHAR(8) NOT NULL CHECK (audience IN ('ALL', 'PAYMENTS', 'FINANCE', 'USER')),
    recipient VARCHAR(100),
    branch_id UUID,
    subject_ref VARCHAR(150) NOT NULL,
    currency_code VARCHAR(3),
    amount_minor BIGINT,
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    UNIQUE (merchant_id, event_type, subject_ref),
    CHECK ((audience = 'USER') = (recipient IS NOT NULL)),
    CHECK ((amount_minor IS NULL) = (currency_code IS NULL))
);
CREATE INDEX merchant_notification_feed ON merchant_notifications (merchant_id, created_at DESC, id);

-- Read state is per team member, so one person reading does not hide it for the others.
CREATE TABLE merchant_notification_reads (
    notification_id UUID NOT NULL REFERENCES merchant_notifications(id),
    username VARCHAR(100) NOT NULL,
    read_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (notification_id, username)
);

CREATE FUNCTION notify_merchant_payment() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    INSERT INTO merchant_notifications
        (merchant_id, event_type, audience, branch_id, subject_ref, currency_code, amount_minor, created_at)
    SELECT NEW.merchant_id, 'PAYMENT_RECEIVED', 'PAYMENTS', r.branch_id, NEW.id::text,
           NEW.currency_code, NEW.amount_minor, NEW.confirmed_at
    FROM merchant_payment_requests r
    WHERE r.id = NEW.request_id AND NOT r.sandbox_developer
    ON CONFLICT (merchant_id, event_type, subject_ref) DO NOTHING;
    RETURN NEW;
END;
$$;
CREATE TRIGGER merchant_payment_notification AFTER INSERT ON merchant_payments
FOR EACH ROW EXECUTE FUNCTION notify_merchant_payment();

CREATE FUNCTION notify_merchant_refund() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    INSERT INTO merchant_notifications
        (merchant_id, event_type, audience, branch_id, subject_ref, currency_code, amount_minor, created_at)
    SELECT NEW.merchant_id, 'REFUND_SENT', 'PAYMENTS', r.branch_id, NEW.id::text,
           p.currency_code, NEW.amount_minor, NEW.refunded_at
    FROM merchant_payments p JOIN merchant_payment_requests r ON r.id = p.request_id
    WHERE p.id = NEW.payment_id AND NOT r.sandbox_developer
    ON CONFLICT (merchant_id, event_type, subject_ref) DO NOTHING;
    RETURN NEW;
END;
$$;
CREATE TRIGGER merchant_refund_notification AFTER INSERT ON merchant_refunds
FOR EACH ROW EXECUTE FUNCTION notify_merchant_refund();

CREATE FUNCTION notify_merchant_settlement() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.status IN ('CONFIRMED', 'FAILED') AND OLD.status IS DISTINCT FROM NEW.status THEN
        INSERT INTO merchant_notifications
            (merchant_id, event_type, audience, subject_ref, currency_code, amount_minor)
        VALUES (NEW.merchant_id, 'SETTLEMENT_' || NEW.status, 'FINANCE', NEW.id::text,
            NEW.currency_code, NEW.amount_minor)
        ON CONFLICT (merchant_id, event_type, subject_ref) DO NOTHING;
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER merchant_settlement_notification AFTER UPDATE OF status ON merchant_settlements
FOR EACH ROW EXECUTE FUNCTION notify_merchant_settlement();

CREATE FUNCTION notify_merchant_kyb() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.kyb_status IN ('APPROVED', 'REJECTED') AND OLD.kyb_status IS DISTINCT FROM NEW.kyb_status THEN
        INSERT INTO merchant_notifications (merchant_id, event_type, audience, subject_ref)
        VALUES (NEW.id, 'KYB_' || NEW.kyb_status, 'ALL',
            NEW.id::text || ':' || to_char(clock_timestamp(), 'YYYYMMDDHH24MISSUS'))
        ON CONFLICT (merchant_id, event_type, subject_ref) DO NOTHING;
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER merchant_kyb_notification AFTER UPDATE OF kyb_status ON merchants
FOR EACH ROW EXECUTE FUNCTION notify_merchant_kyb();

CREATE FUNCTION notify_merchant_live_access() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.status IN ('APPROVED', 'DECLINED')
            AND (TG_OP = 'INSERT' OR OLD.status IS DISTINCT FROM NEW.status) THEN
        INSERT INTO merchant_notifications (merchant_id, event_type, audience, subject_ref)
        VALUES (NEW.merchant_id, 'LIVE_ACCESS_' || NEW.status, 'ALL',
            NEW.merchant_id::text || ':' || to_char(COALESCE(NEW.decided_at, clock_timestamp()), 'YYYYMMDDHH24MISSUS'))
        ON CONFLICT (merchant_id, event_type, subject_ref) DO NOTHING;
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER merchant_live_access_notification AFTER INSERT OR UPDATE OF status ON merchant_live_access
FOR EACH ROW EXECUTE FUNCTION notify_merchant_live_access();

-- 2. Merchant support tickets ----------------------------------------------------------
-- Merchant tickets reuse the existing support case queue, so WanafPay staff handle them
-- with the tools they already have. origin = 'MERCHANT' marks them.
ALTER TABLE support_cases DROP CONSTRAINT support_cases_origin_check;
ALTER TABLE support_cases
    ADD CONSTRAINT support_cases_origin_check CHECK (origin IN ('MANUAL', 'RECONCILIATION', 'MERCHANT')),
    ADD COLUMN merchant_id UUID REFERENCES merchants(id),
    ADD CONSTRAINT support_case_merchant_origin CHECK ((origin = 'MERCHANT') = (merchant_id IS NOT NULL));
CREATE INDEX support_case_merchant ON support_cases (merchant_id, updated_at DESC, id) WHERE merchant_id IS NOT NULL;

-- Only events marked merchant_visible show their note to the merchant. Staff notes stay internal
-- unless the staff member chooses to share the reply.
ALTER TABLE support_case_events ADD COLUMN merchant_visible BOOLEAN NOT NULL DEFAULT false;

CREATE FUNCTION notify_merchant_support() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    ticket support_cases%ROWTYPE;
BEGIN
    SELECT * INTO ticket FROM support_cases WHERE id = NEW.case_id;
    IF ticket.merchant_id IS NULL OR NEW.action = 'OPENED' OR EXISTS (
            SELECT 1 FROM merchant_staff s WHERE s.merchant_id = ticket.merchant_id AND s.username = NEW.actor) THEN
        RETURN NEW;
    END IF;
    IF NEW.action = 'RESOLVED' THEN
        INSERT INTO merchant_notifications (merchant_id, event_type, audience, recipient, subject_ref)
        VALUES (ticket.merchant_id, 'SUPPORT_RESOLVED', 'USER', ticket.opened_by,
            ticket.id::text || ':' || NEW.id::text)
        ON CONFLICT (merchant_id, event_type, subject_ref) DO NOTHING;
    ELSIF NEW.merchant_visible AND NEW.note IS NOT NULL THEN
        INSERT INTO merchant_notifications (merchant_id, event_type, audience, recipient, subject_ref)
        VALUES (ticket.merchant_id, 'SUPPORT_REPLY', 'USER', ticket.opened_by,
            ticket.id::text || ':' || NEW.id::text)
        ON CONFLICT (merchant_id, event_type, subject_ref) DO NOTHING;
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER merchant_support_notification AFTER INSERT ON support_case_events
FOR EACH ROW EXECUTE FUNCTION notify_merchant_support();

-- 3. Payment list filters --------------------------------------------------------------
CREATE INDEX merchant_payment_history ON merchant_payments (merchant_id, confirmed_at DESC, id);
