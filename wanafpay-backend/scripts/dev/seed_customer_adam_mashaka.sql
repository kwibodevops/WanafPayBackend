-- LOCAL DEVELOPMENT ONLY. Creates one fully verified TZ customer with an active,
-- funded wallet so every screen can be tried with real data:
--   Adam Mashaka · +255767939809 · mashakaadam123@gmail.com
--
-- Run it with seed_customer_adam_mashaka.sh (it passes the variables below).
--   :auth_secret  base64 WANAFPAY_CUSTOMER_AUTH_SECRET (the same one the backend uses)
--   :pin          the 6-digit PIN Adam will use
-- Safe to run more than once: what already exists is left as it is
-- (except the PIN, which is set again).
--
-- It follows the backend's own rules: the PIN hash is made exactly like
-- CustomerAuthService (bcrypt of base64 HMAC-SHA256 "pin:<customerId>:<pin>"),
-- and money is added as balanced TOP_UP journals (debit CLEARING, credit WALLET)
-- like LedgerPostingService. Ledger rows are append-only: they can't be deleted.

\set ON_ERROR_STOP on
BEGIN;

CREATE EXTENSION IF NOT EXISTS pgcrypto;

SELECT set_config('seed.secret', :'auth_secret', true);
SELECT set_config('seed.pin', :'pin', true);

DO $$
DECLARE
    -- Fixed ids, so the seed is the same every time and easy to find.
    v_customer  UUID := '5eed0a1d-a7a0-4d00-8000-255767939809';
    v_wallet    UUID := '5eed0a1d-a7a0-4d00-8001-255767939809';
    v_kyc       UUID := '5eed0a1d-a7a0-4d00-8002-255767939809';
    v_phone     TEXT := '+255767939809';
    v_pin       TEXT := current_setting('seed.pin');
    v_secret    BYTEA;
    v_clearing  UUID;
    v_wallet_ac UUID;
    v_journal   UUID;
    v_pocket    UUID;
    v_existing  UUID;
    r RECORD;
BEGIN
    IF v_pin !~ '^[0-9]{6}$' THEN
        RAISE EXCEPTION 'The PIN must be exactly 6 digits';
    END IF;
    v_secret := decode(current_setting('seed.secret'), 'base64');
    IF octet_length(v_secret) < 32 THEN
        RAISE EXCEPTION 'auth_secret must be the base64 WANAFPAY_CUSTOMER_AUTH_SECRET (at least 32 bytes)';
    END IF;
    IF to_regclass('public.customer_profiles') IS NULL THEN
        RAISE EXCEPTION 'Start the backend once first so Flyway creates customer_profiles (V24)';
    END IF;

    -- 1. The customer: phone verified, PIN set.
    SELECT id INTO v_existing FROM customers WHERE phone = v_phone;
    IF v_existing IS NOT NULL AND v_existing <> v_customer THEN
        -- Already registered through the app: keep that id.
        v_customer := v_existing;
    END IF;
    INSERT INTO customers (id, phone, country_code, pin_hash, phone_verified_at, pin_changed_at)
    VALUES (
        v_customer, v_phone, 'TZ',
        crypt(encode(hmac(convert_to('pin:' || v_customer::text || ':' || v_pin, 'UTF8'), v_secret, 'sha256'), 'base64'),
              gen_salt('bf', 10)),
        clock_timestamp(), clock_timestamp()
    )
    ON CONFLICT (phone) DO UPDATE
        SET pin_hash = EXCLUDED.pin_hash,
            phone_verified_at = COALESCE(customers.phone_verified_at, EXCLUDED.phone_verified_at),
            pin_changed_at = EXCLUDED.pin_changed_at;

    -- 2. Profile (KYC details). Edit the placeholders below as needed.
    INSERT INTO customer_profiles
        (customer_id, full_name, email, date_of_birth, gender, id_document_type, id_number, region, occupation, kyc_verified_at)
    VALUES
        (v_customer, 'Adam Mashaka', 'mashakaadam123@gmail.com',
         DATE '1990-01-01',          -- PLACEHOLDER date of birth
         'MALE',
         'NIDA', 'DEV-SEED-0001',    -- PLACEHOLDER: not a real NIDA number
         'Dar es Salaam',            -- PLACEHOLDER region
         'BUSINESS',                 -- PLACEHOLDER occupation code
         clock_timestamp())
    ON CONFLICT (customer_id) DO UPDATE
        SET full_name = EXCLUDED.full_name, email = EXCLUDED.email, updated_at = clock_timestamp();

    -- 3. KYC approved and wallet active (TZ · TZS · SELCOM, simulated).
    SELECT wallet_reference INTO v_existing FROM customer_onboarding WHERE customer_id = v_customer;
    IF NOT FOUND THEN
        INSERT INTO customer_onboarding
            (customer_id, country_code, currency_code, partner_code, mode, kyc_reference, status, wallet_reference)
        VALUES (v_customer, 'TZ', 'TZS', 'SELCOM', 'SIMULATED', v_kyc, 'WALLET_ACTIVE', v_wallet);
    ELSIF v_existing IS NULL THEN
        UPDATE customer_onboarding SET status = 'WALLET_ACTIVE', wallet_reference = v_wallet, updated_at = clock_timestamp()
        WHERE customer_id = v_customer;
    ELSE
        v_wallet := v_existing;
    END IF;

    -- 4. Ledger accounts: the partner clearing account and Adam's wallet account.
    INSERT INTO ledger.accounts (id, mode, partner_code, currency_code, account_key, account_type, wallet_reference)
    VALUES (gen_random_uuid(), 'SIMULATED', 'SELCOM', 'TZS', 'CLEARING', 'PARTNER_CLEARING', NULL)
    ON CONFLICT (mode, partner_code, currency_code, account_key) DO NOTHING;
    INSERT INTO ledger.accounts (id, mode, partner_code, currency_code, account_key, account_type, wallet_reference)
    VALUES (gen_random_uuid(), 'SIMULATED', 'SELCOM', 'TZS', 'WALLET:' || v_wallet::text, 'CUSTOMER_WALLET', v_wallet)
    ON CONFLICT (mode, partner_code, currency_code, account_key) DO NOTHING;
    SELECT id INTO v_clearing FROM ledger.accounts
        WHERE mode = 'SIMULATED' AND partner_code = 'SELCOM' AND currency_code = 'TZS' AND account_key = 'CLEARING';
    SELECT id INTO v_wallet_ac FROM ledger.accounts
        WHERE mode = 'SIMULATED' AND partner_code = 'SELCOM' AND currency_code = 'TZS' AND account_key = 'WALLET:' || v_wallet::text;

    -- 5. Money in: two top-ups, TZS 1,250,000 and TZS 300,000 (amounts in minor units ×100).
    FOR r IN SELECT * FROM (VALUES
        ('dev-seed:adam:top-up:1', 125000000::BIGINT),
        ('dev-seed:adam:top-up:2', 30000000::BIGINT)
    ) AS t(reference, amount) LOOP
        IF NOT EXISTS (SELECT 1 FROM ledger.journals
                       WHERE mode = 'SIMULATED' AND partner_code = 'SELCOM' AND partner_event_reference = r.reference) THEN
            v_journal := gen_random_uuid();
            INSERT INTO ledger.journals
                (id, mode, partner_code, currency_code, partner_event_reference, movement, wallet_reference, amount_minor)
            VALUES (v_journal, 'SIMULATED', 'SELCOM', 'TZS', r.reference, 'TOP_UP', v_wallet, r.amount);
            INSERT INTO ledger.entries (journal_id, account_id, mode, partner_code, currency_code, side, amount_minor)
            VALUES (v_journal, v_clearing, 'SIMULATED', 'SELCOM', 'TZS', 'DEBIT', r.amount),
                   (v_journal, v_wallet_ac, 'SIMULATED', 'SELCOM', 'TZS', 'CREDIT', r.amount);
        END IF;
    END LOOP;

    -- 6. Two pockets with money set aside: Emergency TZS 100,000 and Ada ya shule TZS 250,000.
    FOR r IN SELECT * FROM (VALUES
        ('Emergency', 10000000::BIGINT, 'dev-seed:adam:pocket:emergency'),
        ('Ada ya shule', 25000000::BIGINT, 'dev-seed:adam:pocket:school')
    ) AS t(name, amount, reference) LOOP
        SELECT id INTO v_pocket FROM ledger.pockets WHERE wallet_reference = v_wallet AND lower(name) = lower(r.name);
        IF v_pocket IS NULL THEN
            v_pocket := gen_random_uuid();
            INSERT INTO ledger.pockets (id, wallet_reference, name) VALUES (v_pocket, v_wallet, r.name);
        END IF;
        INSERT INTO ledger.pocket_moves (id, wallet_reference, pocket_id, request_reference, direction, amount_minor)
        VALUES (gen_random_uuid(), v_wallet, v_pocket, r.reference, 'TO_POCKET', r.amount)
        ON CONFLICT (wallet_reference, request_reference) DO NOTHING;
    END LOOP;

    -- 7. Limit policies for Tanzania, only where none exist yet (sending is blocked
    --    without one: LIMIT_POLICY_REQUIRED). Same numbers as the app's demo.
    FOR r IN SELECT * FROM (VALUES
        ('DOMESTIC_TRANSFER', 500000000::BIGINT, 40000000::BIGINT),
        ('CROSS_BORDER_TRANSFER', 500000000::BIGINT, 40000000::BIGINT),
        ('CASH_OUT', 300000000::BIGINT, NULL::BIGINT),
        ('MERCHANT_PAYMENT', 500000000::BIGINT, NULL::BIGINT)
    ) AS t(operation, maximum, review) LOOP
        IF NOT EXISTS (SELECT 1 FROM transaction_limit_versions WHERE country_code = 'TZ' AND operation = r.operation) THEN
            INSERT INTO transaction_limit_versions (country_code, operation, max_amount_minor, review_from_minor, created_by)
            VALUES ('TZ', r.operation, r.maximum, r.review, 'dev-seed');
        END IF;
    END LOOP;

    INSERT INTO access_audit_events (actor, action, http_status) VALUES ('dev-seed', 'DEV_SEED_CUSTOMER', 200);

    RAISE NOTICE 'Adam Mashaka ready: customer % · wallet %', v_customer, v_wallet;
END
$$;

-- What was made (balance = top-ups; available = balance − pockets).
SELECT c.id AS customer_id, c.phone, p.full_name, p.email, o.status AS wallet_status, o.wallet_reference,
       (SELECT COALESCE(sum(CASE e.side WHEN 'CREDIT' THEN e.amount_minor ELSE -e.amount_minor END), 0)::bigint / 100
          FROM ledger.entries e JOIN ledger.accounts a ON a.id = e.account_id
         WHERE a.account_key = 'WALLET:' || o.wallet_reference::text) AS balance_tzs,
       (SELECT COALESCE(sum(CASE m.direction WHEN 'TO_POCKET' THEN m.amount_minor ELSE -m.amount_minor END), 0)::bigint / 100
          FROM ledger.pocket_moves m WHERE m.wallet_reference = o.wallet_reference) AS in_pockets_tzs
FROM customers c
JOIN customer_profiles p ON p.customer_id = c.id
JOIN customer_onboarding o ON o.customer_id = c.id
WHERE c.phone = '+255767939809';

COMMIT;
