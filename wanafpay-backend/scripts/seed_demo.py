#!/usr/bin/env python3
"""Seed WanafPay merchant demo data in a selected local development database."""

import argparse
import base64
from datetime import datetime, timedelta, timezone
from getpass import getpass
import json
import os
import re
import subprocess
from urllib.parse import urlencode
from uuid import uuid4

from verify_b3_concurrency import Simulator, TestFailure, require

DB = "wanafpay_demo"
URL = "http://127.0.0.1:8081"
PASSWORD = "WanafPay-Demo-2026!"
OWNER = {"TZ": "owner.tz@example.test", "AE": "owner.ae@example.test"}

FIXTURES = """
DO $$
BEGIN
    IF current_database() <> '__TARGET_DATABASE__' THEN
        RAISE EXCEPTION 'Connected to a database other than the requested development database';
    END IF;
    IF EXISTS (
        SELECT 1
        FROM merchants m
        JOIN (VALUES
            ('TZ','DEMO-TZ-001','Demo Dar Market','owner.tz@example.test'),
            ('AE','DEMO-AE-001','Demo Dubai Market','owner.ae@example.test'),
            ('TZ','DEMO-TZ-002','Demo Pending Shop','owner.tz@example.test')
        ) AS seed(country,number,name,owner)
        ON m.country_code=seed.country AND m.registration_number=seed.number
        WHERE m.legal_name IS DISTINCT FROM seed.name
           OR m.submitted_by IS DISTINCT FROM seed.owner
           OR m.business_evidence_ref IS DISTINCT FROM 'ref_demo_business'
    ) THEN
        RAISE EXCEPTION 'A demo registration number belongs to an existing non-demo merchant';
    END IF;
END
$$;

INSERT INTO merchant_accounts(email, phone, password_hash)
SELECT email, phone, '$2b$12$tsN8qSG/wM09eOITKGHJsetWKXlVu4tbzzjwnIPdyhhC92KOnkKSi'
FROM (VALUES
    ('owner.tz@example.test', '+255000000001'),
    ('owner.ae@example.test', '+971000000002'),
    ('developer@example.test', '+255000000003'),
    ('finance@example.test', '+255000000004'),
    ('support@example.test', '+255000000005'),
    ('cashier@example.test', '+255000000006')
) AS users(email, phone)
ON CONFLICT (email) DO NOTHING;

INSERT INTO merchants(id,country_code,legal_name,registration_number,
    business_evidence_ref,ownership_evidence_ref,settlement_evidence_ref,kyb_status,
    submitted_by,decided_by,decided_at,decision_code)
SELECT gen_random_uuid(), country, name, number,
       'ref_demo_business', 'ref_demo_ownership', 'ref_demo_settlement', status,
       owner, CASE WHEN status='APPROVED' THEN 'admin' END,
       CASE WHEN status='APPROVED' THEN clock_timestamp() END,
       CASE WHEN status='APPROVED' THEN 'DEMO_APPROVED' END
FROM (VALUES
    ('TZ','Demo Dar Market','DEMO-TZ-001','owner.tz@example.test','APPROVED'),
    ('AE','Demo Dubai Market','DEMO-AE-001','owner.ae@example.test','APPROVED'),
    ('TZ','Demo Pending Shop','DEMO-TZ-002','owner.tz@example.test','SUBMITTED')
) AS seed(country,name,number,owner,status)
ON CONFLICT (country_code,registration_number) DO NOTHING;

INSERT INTO merchant_branches(id,merchant_id,name)
SELECT gen_random_uuid(),id,'Demo Counter' FROM merchants
WHERE country_code='TZ' AND registration_number='DEMO-TZ-001'
ON CONFLICT DO NOTHING;

INSERT INTO merchant_staff(merchant_id,username,role,branch_id,updated_by)
SELECT m.id, account, role, CASE WHEN role='CASHIER' THEN b.id END, 'admin'
FROM (VALUES
    ('TZ','DEMO-TZ-001','owner.tz@example.test','OWNER'),
    ('AE','DEMO-AE-001','owner.ae@example.test','OWNER'),
    ('TZ','DEMO-TZ-002','owner.tz@example.test','OWNER'),
    ('TZ','DEMO-TZ-001','developer@example.test','DEVELOPER'),
    ('AE','DEMO-AE-001','developer@example.test','DEVELOPER'),
    ('TZ','DEMO-TZ-001','finance@example.test','FINANCE'),
    ('TZ','DEMO-TZ-001','support@example.test','SUPPORT'),
    ('TZ','DEMO-TZ-001','cashier@example.test','CASHIER')
) AS seed(country,number,account,role)
JOIN merchants m ON m.country_code=seed.country AND m.registration_number=seed.number
LEFT JOIN merchant_branches b ON b.merchant_id=m.id AND b.name='Demo Counter'
ON CONFLICT (merchant_id,username) DO NOTHING;

INSERT INTO merchant_payout_changes(id,merchant_id,destination_ref,destination_last_four,
    rail,schedule,status,proposed_by,decided_by,decided_at,decision_code)
SELECT gen_random_uuid(),m.id,'ref_demo_destination','1234','BANK','MANUAL',
       'APPROVED',m.submitted_by,'admin',clock_timestamp(),'DEMO_APPROVED'
FROM merchants m WHERE (m.country_code,m.registration_number) IN (('TZ','DEMO-TZ-001'),('AE','DEMO-AE-001'))
AND NOT EXISTS (SELECT 1 FROM merchant_payout_changes p WHERE p.merchant_id=m.id);

INSERT INTO merchant_payment_requests(id,merchant_id,kind,order_reference,description,currency_code,
    amount_minor,reusable,expires_at,created_by,sandbox_developer)
SELECT gen_random_uuid(),m.id,'CHECKOUT','DEMO-SANDBOX-CHECKOUT','Sample sandbox checkout',a.currency_code,
       2500,false,clock_timestamp()+interval '7 days',m.submitted_by,true
FROM merchants m JOIN markets a ON a.country_code=m.country_code
WHERE (m.country_code,m.registration_number) IN (('TZ','DEMO-TZ-001'),('AE','DEMO-AE-001'))
ON CONFLICT DO NOTHING;
"""


class StaffClient(Simulator):
    """Reuse the existing loopback HTTP client with workspace authentication."""

    def __init__(self, username, password, prefix):
        super().__init__(URL, password)
        self.authorization = "Basic " + base64.b64encode(f"{username}:{password}".encode()).decode()
        self.prefix = prefix

    def call(self, method, path, body=None):
        # The base checker sends credentials on admin routes only.
        from urllib.error import HTTPError, URLError
        from urllib.request import ProxyHandler, Request, build_opener
        from verify_b3_concurrency import NoRedirect

        headers = {
            "Authorization": self.authorization,
            "Accept": "application/json",
            "X-WanafPay-Simulator": "true",
        }
        data = None
        if body is not None:
            headers["Content-Type"] = "application/json"
            data = json.dumps(body).encode()
        request = Request(self.url + path, data=data, headers=headers, method=method)
        try:
            with build_opener(ProxyHandler({}), NoRedirect()).open(request, timeout=20) as response:
                raw = response.read()
                return response.status, json.loads(raw) if raw else {}
        except HTTPError as failure:
            with failure:
                raw = failure.read()
                return failure.code, json.loads(raw) if raw else {}
        except (URLError, TimeoutError, ValueError) as failure:
            raise TestFailure(f"{method} {path} did not complete: {failure}") from failure

    def merchant(self, method, path, body=None):
        return self.expect(method, self.prefix + path, 200, body)


def psql(database, username, password, command):
    env = {**os.environ, "PGPASSWORD": password}
    result = subprocess.run(
        ["psql", "-X", "-w", "-qAt", "-v", "ON_ERROR_STOP=1", "-h", "127.0.0.1",
         "-p", "5432", "-U", username, "-d", database, "--single-transaction", "-f", "-"],
        input=command, text=True, env=env, capture_output=True, check=False,
    )
    if result.returncode:
        raise TestFailure(result.stderr.strip() or "psql failed.")
    return result.stdout.strip()


def seed_market(admin, merchant, country, currency, branch):
    history = merchant.merchant("GET", "/payments?" + urlencode({"search": "DEMO-SEED-PAID"}))
    if history["items"]:
        payment_id = history["items"][0]["id"]
    else:
        customer = admin.customer(country)
        funding = admin.expect("POST", f"/v1/admin/customers/{customer}/funding", 200, {
            "operation": "TOP_UP", "requestReference": "demo-fund-" + uuid4().hex, "amountMinor": 100_000,
        })
        admin.expect("POST", f"/v1/admin/partners/simulator/operations/{funding['partner']}/{funding['partnerReference']}/outcome",
                     200, {"status": "CONFIRMED"})
        admin.expect("POST", f"/v1/admin/customers/{customer}/funding/{funding['id']}/reconcile", 200)
        request = merchant.merchant("POST", "/payment-requests", {
            "kind": "CHECKOUT", "orderReference": "DEMO-SEED-PAID-" + uuid4().hex[:8],
            "description": "Sample confirmed wallet payment", "amountMinor": 5000, "branchId": branch,
            "reusable": False, "expiresAt": (datetime.now(timezone.utc) + timedelta(days=7)).isoformat(),
        })
        result = admin.expect("POST", f"/v1/admin/pay/{request['request']['id']}/confirm", 200, {
            "customerId": customer, "requestReference": "DEMO-CUSTOMER-PAY", "currencyCode": currency,
            "amountMinor": 5000, "approved": True,
        })
        payment_id = result["payment"]["id"]
    merchant.merchant("POST", f"/payments/{payment_id}/refunds", {
        "requestReference": "DEMO-REFUND", "amountMinor": 1000, "reasonCode": "CUSTOMER_REQUEST",
    })
    settlement = merchant.merchant("POST", "/settlements", {
        "requestReference": "DEMO-SETTLEMENT", "amountMinor": 1000,
    })
    print(f"{country}: payment {payment_id}, settlement {settlement['id']} ({settlement['status']})")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--db-user", default="wanafpay")
    parser.add_argument("--users-only", action="store_true", help="seed workspace fixtures without calling the simulator")
    parser.add_argument("--db-name", default=DB, help="local development database (default: wanafpay_demo)")
    args = parser.parse_args()
    if not re.fullmatch(r"[A-Za-z0-9_][A-Za-z0-9_-]{0,62}", args.db_name):
        parser.error("use a database name made of letters, numbers, underscores, or hyphens")
    if args.db_name.lower() in {"postgres", "template0", "template1"}:
        parser.error("choose a WanafPay development database")
    def run_sql(command):
        return psql(args.db_name, args.db_user, db_password, command)

    db_password = getpass("PostgreSQL password: ")
    try:
        run_sql(FIXTURES.replace("__TARGET_DATABASE__", args.db_name))
        if not args.users_only:
            admin = StaffClient("admin", getpass("Local WanafPay admin password: "), "")
            admin.expect("GET", "/actuator/health", 200)
            clients = {}
            for country, owner in OWNER.items():
                expected = run_sql(f"""
                    SELECT id FROM merchants WHERE country_code='{country}' AND registration_number='DEMO-{country}-001';
                """)
                merchant = StaffClient(owner, PASSWORD, f"/v1/merchants/{expected}")
                workspaces = merchant.expect("GET", "/v1/merchant-auth/workspaces", 200)
                require(any(item["merchantId"] == expected for item in workspaces),
                        "The running backend is not using the selected database or the demo login already has a different password.")
                clients[country] = merchant
            branch = run_sql("""
                SELECT b.id FROM merchant_branches b JOIN merchants m ON m.id=b.merchant_id
                WHERE m.country_code='TZ' AND m.registration_number='DEMO-TZ-001' AND b.name='Demo Counter';
            """)
            for country, currency in (("TZ", "TZS"), ("AE", "AED")):
                run_sql(f"""
                    INSERT INTO transaction_limit_versions(country_code,operation,max_amount_minor,created_by)
                    SELECT '{country}','MERCHANT_PAYMENT',100000,'admin'
                    WHERE NOT EXISTS (
                        SELECT 1 FROM transaction_limit_versions WHERE country_code='{country}' AND operation='MERCHANT_PAYMENT'
                    );
                """)
                seed_market(admin, clients[country], country, currency, branch if country == "TZ" else None)
    except (FileNotFoundError, TestFailure, KeyError) as failure:
        parser.exit(1, f"Demo seed stopped: {failure}\n")

    print("Demo merchant emails: owner.tz@example.test, owner.ae@example.test, developer@example.test,")
    print("finance@example.test, support@example.test, cashier@example.test")
    print("Shared demo password: " + PASSWORD)


if __name__ == "__main__":
    main()
