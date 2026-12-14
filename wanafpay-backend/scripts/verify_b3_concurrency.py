#!/usr/bin/env python3
"""Run ledger concurrency checks against a loopback WanafPay simulator."""

import argparse
import base64
from concurrent.futures import ThreadPoolExecutor
from getpass import getpass
import json
import secrets
from threading import Barrier
from urllib.error import HTTPError, URLError
from urllib.parse import urlsplit
from urllib.request import (
    HTTPRedirectHandler, ProxyHandler, Request, build_opener,
)
from uuid import uuid4


JOURNAL_EVENTS = "/v1/admin/ledger/simulate/confirmed-events"


class TestFailure(Exception):
    pass


class NoRedirect(HTTPRedirectHandler):
    def redirect_request(self, request, response, code, message, headers, new_url):
        return None


class Simulator:
    def __init__(self, url, password):
        self.url = url
        self.authorization = "Basic " + base64.b64encode(f"admin:{password}".encode()).decode()

    def call(self, method, path, body=None):
        headers = {"Accept": "application/json", "X-WanafPay-Simulator": "true"}
        if path.startswith("/v1/admin/"):
            headers["Authorization"] = self.authorization
        data = None
        if body is not None:
            headers["Content-Type"] = "application/json"
            data = json.dumps(body).encode()
        request = Request(self.url + path, data=data, headers=headers, method=method)
        opener = build_opener(ProxyHandler({}), NoRedirect())
        try:
            with opener.open(request, timeout=20) as response:
                status, raw = response.status, response.read()
        except HTTPError as failure:
            with failure:
                status, raw = failure.code, failure.read()
        except (URLError, TimeoutError) as failure:
            raise TestFailure(f"{method} {path} could not complete: {failure}") from failure
        try:
            return status, json.loads(raw) if raw else {}
        except ValueError as failure:
            raise TestFailure(f"{method} {path} returned non-JSON HTTP {status}") from failure

    def expect(self, method, path, status, body=None):
        actual, result = self.call(method, path, body)
        require(actual == status, f"{method} {path}: expected HTTP {status}, got {actual} {error_code(result)}")
        return result

    def customer(self, country):
        # Use test-only phone values and retry if a generated one already exists.
        for _ in range(4):
            prefix = "+2557" if country == "TZ" else "+9715"
            phone = prefix + f"{secrets.randbelow(10**8):08}"
            registration = self.expect("POST", "/v1/customers/auth/register", 202,
                                       {"phone": phone, "countryCode": country})
            if "testOtp" in registration:
                break
        else:
            raise TestFailure("No testOtp returned. Start with local-otp and a configured customer auth secret.")
        customer = self.expect("POST", "/v1/customers/auth/register/verify", 201, {
            "challengeId": registration["challengeId"], "otp": registration["testOtp"],
            "pin": f"{secrets.randbelow(10**6):06}",
        })["customerId"]
        onboarding = f"/v1/admin/customers/{customer}/onboarding"
        self.expect("POST", onboarding, 200, {"mode": "SIMULATED"})
        for event in ("KYC_APPROVED", "WALLET_CONFIRMED"):
            self.expect("POST", onboarding + "/simulate", 200, {"event": event})
        return customer

    def check_balance(self, customer, posted, allocated, held, available):
        values = self.expect("GET", wallet_path(customer) + "/balance", 200)
        actual = tuple(values[key] for key in ("postedMinor", "allocatedMinor", "heldMinor", "availableMinor"))
        expected = (posted, allocated, held, available)
        require(actual == expected, f"balance expected {expected}, got {actual}")

    def history(self, customer):
        return self.expect("GET", wallet_path(customer) + "/history?limit=100", 200)


def require(condition, detail):
    if not condition:
        raise TestFailure(detail)


def error_code(body):
    return body.get("code", "") if isinstance(body, dict) else ""


def wallet_path(customer):
    return f"/v1/admin/customers/{customer}/wallet"


def ref():
    return "b33-" + uuid4().hex


def event(customer, amount, movement="TOP_UP", hold=None, recipient=None):
    payload = {"customerId": customer, "amountMinor": amount, "movement": movement,
               "partnerEventReference": ref()}
    if hold is not None:
        payload["holdId"] = hold
    if recipient is not None:
        payload["recipientCustomerId"] = recipient
    return payload


def reservation(amount):
    return {"requestReference": ref(), "amountMinor": amount}


def race(calls):
    barrier = Barrier(len(calls))

    def run(call):
        barrier.wait(timeout=10)
        return call()

    with ThreadPoolExecutor(max_workers=len(calls)) as workers:
        futures = [workers.submit(run, call) for call in calls]
        return [future.result() for future in futures]


def check_journal(payload, amount):
    legs = sorted((item["side"], item["amountMinor"]) for item in payload["entries"])
    require(legs == [("CREDIT", amount), ("DEBIT", amount)], "journal legs must balance")
    return payload["journal"]["id"]


def check_duplicate_confirmation(api, customer):
    deposit = event(customer, 100_000)
    calls = [lambda: api.call("POST", JOURNAL_EVENTS, deposit)] * 8
    results = race(calls)
    require(all(status == 200 for status, _ in results), f"duplicate delivery statuses: {[s for s, _ in results]}")
    journals = {check_journal(result, 100_000) for _, result in results}
    require(len(journals) == 1, "duplicate deliveries returned different journal IDs")
    check_journal(api.expect("GET", f"/v1/admin/ledger/journals/{next(iter(journals))}", 200), 100_000)
    conflict = api.expect("POST", JOURNAL_EVENTS, 409, {**deposit, "amountMinor": 1})
    require(error_code(conflict) == "PARTNER_EVENT_CONFLICT", "changed confirmation payload must conflict")
    api.check_balance(customer, 100_000, 0, 0, 100_000)


def check_duplicate_hold(api, customer):
    holds = wallet_path(customer) + "/holds"
    request = reservation(10_000)
    results = race([lambda: api.call("POST", holds, request)] * 6)
    require(all(status == 200 for status, _ in results), "hold retry failed")
    ids = {result["id"] for _, result in results}
    require(len(ids) == 1, "duplicate requests placed multiple holds")
    api.check_balance(customer, 100_000, 0, 10_000, 90_000)
    conflict = api.expect("POST", holds, 409, {**request, "amountMinor": 1})
    require(error_code(conflict) == "WALLET_REQUEST_CONFLICT", "changed hold payload must conflict")
    api.expect("POST", f"{holds}/{next(iter(ids))}/release", 200)


def check_competing_reservations(api, customer):
    root = wallet_path(customer)
    pocket = api.expect("POST", root + "/pockets", 200, {"name": "Concurrency test"})
    path = f"{root}/pockets/{pocket['id']}/moves"
    move = {**reservation(70_000), "direction": "TO_POCKET"}
    results = race([lambda: api.call("POST", path, move),
                    lambda: api.call("POST", root + "/holds", reservation(70_000))])
    require(sorted(status for status, _ in results) == [200, 409], "only one competing reservation may succeed")
    rejected = next(body for status, body in results if status == 409)
    require(error_code(rejected) == "INSUFFICIENT_AVAILABLE_FUNDS", "competing reservation must fail for funds")
    if results[0][0] == 200:
        api.check_balance(customer, 100_000, 70_000, 0, 30_000)
        replay = api.expect("POST", path, 200, move)
        require(replay["id"] == results[0][1]["id"], "pocket retry created another move")
        api.expect("POST", path, 200, {**reservation(70_000), "direction": "TO_WALLET"})
    else:
        api.check_balance(customer, 100_000, 0, 70_000, 30_000)
        hold_id = results[1][1]["id"]
        api.expect("POST", f"{root}/holds/{hold_id}/release", 200)
    api.check_balance(customer, 100_000, 0, 0, 100_000)


def check_release_vs_capture(api, customer):
    holds = wallet_path(customer) + "/holds"
    hold = api.expect("POST", holds, 200, reservation(20_000))
    debit = event(customer, 20_000, "CASH_OUT", hold["id"])
    release, capture = race([lambda: api.call("POST", f"{holds}/{hold['id']}/release"),
                             lambda: api.call("POST", JOURNAL_EVENTS, debit)])
    require(sorted([release[0], capture[0]]) == [200, 409], "hold was released and captured or neither succeeded")
    if capture[0] == 200:
        journal = check_journal(capture[1], 20_000)
        replay = api.expect("POST", JOURNAL_EVENTS, 200, debit)
        require(check_journal(replay, 20_000) == journal, "captured debit replay changed the journal")
        require(error_code(release[1]) == "HOLD_NOT_RELEASABLE", "captured hold should reject release")
        api.check_balance(customer, 80_000, 0, 0, 80_000)
    else:
        require(error_code(capture[1]) == "HOLD_CONFIRMATION_MISMATCH", "released hold should reject posting")
        require(not any(item["type"] == "CASH_OUT" for item in api.history(customer)),
                "failed capture left a posted debit")
        api.check_balance(customer, 100_000, 0, 0, 100_000)
    return 80_000 if capture[0] == 200 else 100_000


def check_opposite_transfers(api, first, second, first_balance):
    api.expect("POST", JOURNAL_EVENTS, 200, event(second, 100_000))
    first_hold = api.expect("POST", wallet_path(first) + "/holds", 200, reservation(10_000))
    second_hold = api.expect("POST", wallet_path(second) + "/holds", 200, reservation(15_000))
    outgoing = event(first, 10_000, "DOMESTIC_TRANSFER", first_hold["id"], second)
    incoming = event(second, 15_000, "DOMESTIC_TRANSFER", second_hold["id"], first)
    results = race([lambda: api.call("POST", JOURNAL_EVENTS, outgoing),
                    lambda: api.call("POST", JOURNAL_EVENTS, incoming)])
    require(all(status == 200 for status, _ in results), "opposite transfers failed or deadlocked")
    check_journal(results[0][1], 10_000)
    check_journal(results[1][1], 15_000)
    api.check_balance(first, first_balance + 5_000, 0, 0, first_balance + 5_000)
    api.check_balance(second, 95_000, 0, 0, 95_000)


def check_distinct_debits_for_one_hold(api, customer, posted):
    hold = api.expect("POST", wallet_path(customer) + "/holds", 200, reservation(5_000))
    first = event(customer, 5_000, "CASH_OUT", hold["id"])
    second = event(customer, 5_000, "CASH_OUT", hold["id"])
    results = race([lambda: api.call("POST", JOURNAL_EVENTS, first),
                    lambda: api.call("POST", JOURNAL_EVENTS, second)])
    require(sorted(status for status, _ in results) == [200, 409],
            "distinct partner references consumed the same hold twice or neither succeeded")
    winner = next(body for status, body in results if status == 200)
    rejected = next(body for status, body in results if status == 409)
    require(error_code(rejected) == "HOLD_CONFIRMATION_MISMATCH", "second capture must reject the closed hold")
    journal_id = check_journal(winner, 5_000)
    matches = [item for item in api.history(customer)
               if item["type"] == "CASH_OUT" and item["amountMinor"] == 5_000]
    require(len(matches) == 1 and matches[0]["id"] == journal_id, "failed capture left an extra journal")
    api.check_balance(customer, posted - 5_000, 0, 0, posted - 5_000)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--url", default="http://127.0.0.1:8081", help="loopback simulator URL")
    args = parser.parse_args()
    url = urlsplit(args.url)
    if (url.scheme != "http" or url.hostname not in {"127.0.0.1", "::1"}
            or url.username is not None or url.path not in {"", "/"} or url.query or url.fragment):
        parser.error("use a loopback URL such as http://127.0.0.1:8081")
    api = Simulator(args.url.rstrip("/"), getpass("Local WanafPay admin password: "))
    try:
        api.expect("GET", "/actuator/health", 200)
        for market in ("TZ", "AE"):
            first, second = api.customer(market), api.customer(market)
            check_duplicate_confirmation(api, first)
            check_duplicate_hold(api, first)
            check_competing_reservations(api, first)
            remaining = check_release_vs_capture(api, first)
            check_opposite_transfers(api, first, second, remaining)
            check_distinct_debits_for_one_hold(api, second, 95_000)
            print(f"PASS {market}: duplicate postings, competing reservations, hold races and opposite transfers")
    except (TestFailure, KeyError) as failure:
        parser.exit(1, f"FAIL {failure}\n")


if __name__ == "__main__":
    main()
