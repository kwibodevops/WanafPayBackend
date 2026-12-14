#!/usr/bin/env python3
"""Create funded TZ and UAE customer fixtures on a local simulator test database."""

import argparse
from getpass import getpass
from urllib.parse import urlsplit

from verify_b3_concurrency import (
    JOURNAL_EVENTS, Simulator, TestFailure, event, reservation, wallet_path,
)


def seed_wallet(api, country, currency, deposits, pockets):
    customer = api.customer(country)
    print(f"{country} customer created: {customer}", flush=True)
    wallet = wallet_path(customer)
    for amount in deposits:
        api.expect("POST", JOURNAL_EVENTS, 200, event(customer, amount))
    for name, amount in pockets:
        pocket = api.expect("POST", wallet + "/pockets", 200, {"name": name})
        api.expect("POST", f"{wallet}/pockets/{pocket['id']}/moves", 200, {
            **reservation(amount), "direction": "TO_POCKET",
        })
    amount = 5_000 if country == "TZ" else 500
    hold = api.expect("POST", wallet + "/holds", 200, reservation(amount))
    api.expect("POST", JOURNAL_EVENTS, 200, event(customer, amount, "CASH_OUT", hold["id"]))
    posted = sum(deposits) - amount
    allocated = sum(amount for _, amount in pockets)
    api.check_balance(customer, posted, allocated, 0, posted - allocated)
    print(f"{country} ({currency}) available: {posted - allocated} minor units")
    print("  Admin API:", wallet + "/history")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--test-db", action="store_true", help="confirm the backend uses a local test database")
    parser.add_argument("--url", default="http://127.0.0.1:8081")
    args = parser.parse_args()
    address = urlsplit(args.url)
    if not args.test_db:
        parser.error("pass --test-db after confirming your backend uses a local test database")
    if (address.scheme != "http" or address.hostname not in {"127.0.0.1", "::1"}
            or address.username is not None or address.path not in {"", "/"} or address.query or address.fragment):
        parser.error("use a loopback HTTP backend URL, for example http://127.0.0.1:8081")
    api = Simulator(args.url.rstrip("/"), getpass("Local WanafPay admin password: "))
    try:
        api.expect("GET", "/actuator/health", 200)
        api.expect("GET", "/v1/admin/audit-events", 200)
        seed_wallet(api, "TZ", "TZS", (200_000, 100_000), (("Emergency", 45_000), ("Savings", 35_000)))
        seed_wallet(api, "AE", "AED", (30_000, 10_000), (("Emergency", 7_000), ("Savings", 3_000)))
    except (TestFailure, KeyError) as failure:
        parser.exit(1, f"Seed stopped: {failure}. Earlier successful writes may still exist.\n")


if __name__ == "__main__":
    main()
