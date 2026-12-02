#!/usr/bin/env python3
"""Check transfer resilience against the local WanafPay simulator."""

import argparse
import base64
from concurrent.futures import ThreadPoolExecutor
from getpass import getpass
from math import ceil, isfinite
from time import perf_counter

from verify_b3_concurrency import Simulator, TestFailure, error_code, race, require
from verify_b8_routes import CAP, CROSS_BORDER, balance, fund, journal, reference, root

URL = "http://127.0.0.1:8081"


def status(view, expected):
    actual = view["transfer"]["status"]
    require(actual == expected, f"expected transfer state {expected}, got {actual}")


def prepare(api, source, destination):
    sender, recipient = api.customer(source), api.customer(destination)
    path = root(sender) + "/transfers/cross-border"
    quote = api.expect("POST", path + "/quotes", 200, {
        "recipientCustomerId": recipient, "requestReference": reference(),
        "sendAmountMinor": CROSS_BORDER[source],
    })
    debit, credit = quote["totalDebitMinor"], quote["receiveAmountMinor"]
    require(0 < debit <= CAP[source] and 0 < credit <= CAP[destination], "quote exceeds test caps")
    fund(api, sender, source, debit)
    request = {"quoteId": quote["id"], "requestReference": reference(),
               "purposeCode": "PERSONAL_TRANSFER", "acceptedQuote": True}
    return sender, recipient, path, quote, request


def evidence(quote, attempt, kind, destination_amount, sending=None):
    return {"attemptId": attempt, "type": kind, "sendingPartnerReference": sending or reference(),
            "receivingPartnerReference": reference(), "sourceCurrency": quote["sourceCurrency"],
            "destinationCurrency": quote["destinationCurrency"],
            "sourceAmountMinor": quote["totalDebitMinor"], "destinationAmountMinor": destination_amount}


def replay_settlement(api, path, payload, expected, count):
    replies = race([lambda: api.expect("POST", path + "/settlements", 200, payload)] * 4)
    identifiers = set()
    for view in replies:
        status(view, expected)
        require(len(view["settlements"]) == count, "duplicate settlement record")
        event = next(item for item in view["settlements"] if item["type"] == expected)
        identifiers.add((event["id"], event["sourceJournalId"], event["destinationJournalId"]))
    require(len(identifiers) == 1, "replayed settlement changed evidence or journal IDs")
    _, source, destination = identifiers.pop()
    return source, destination


def require_denied(api, path, credentials, expected):
    client = Simulator(URL, "")
    client.authorization = credentials
    client.expect("GET", path, expected)


def latency(api, path, maximum):
    def sample(_):
        start = perf_counter()
        status(api.expect("GET", path, 200), "ACCEPTED")
        return (perf_counter() - start) * 1000

    sample(None)
    with ThreadPoolExecutor(max_workers=4) as pool:
        samples = sorted(pool.map(sample, range(40)))
    p95 = samples[ceil(0.95 * len(samples)) - 1]
    print(f"LOCAL STATUS LATENCY n=40 workers=4 p95={p95:.1f} ms max={samples[-1]:.1f} ms", flush=True)
    if maximum is not None:
        require(p95 <= maximum, f"status p95 exceeded {maximum:g} ms")


def check_route(api, source, destination, operator_password, restart=False, maximum=None,
                delivered_before_return=True):
    sender, recipient, path, quote, request = prepare(api, source, destination)
    debit, credit = quote["totalDebitMinor"], quote["receiveAmountMinor"]
    submissions = race([lambda: api.expect("POST", path, 200, request)] * 4)
    first = submissions[0]
    original = first["transfer"]
    attempt = first["attempts"][0]["id"]
    for view in submissions:
        status(view, "PENDING")
        require(view["transfer"]["id"] == original["id"]
                and view["transfer"]["holdId"] == original["holdId"]
                and [item["id"] for item in view["attempts"]] == [attempt],
                "duplicate submission changed transfer, hold or attempt")
    conflict = api.expect("POST", path, 409, {**request, "purposeCode": "FAMILY_SUPPORT"})
    require(error_code(conflict) == "CROSS_BORDER_REQUEST_CONFLICT", "wrong request conflict")
    transfer_path = f"{path}/{original['id']}"
    if delivered_before_return:
        require_denied(api, transfer_path, "Basic invalid", 401)
        operator = base64.b64encode(f"operator:{operator_password}".encode()).decode()
        require_denied(api, transfer_path, "Basic " + operator, 403)
        api.expect("GET", f"{root(recipient)}/transfers/cross-border/{original['id']}", 404)

    balance(api, sender, debit, debit)
    balance(api, recipient, 0)
    if restart:
        print(f"PENDING transfer {original['id']}. Restart the backend using the same test database and settings.",
              flush=True)
        input("After restarting the backend, press Enter here: ")
        require(api.expect("GET", "/actuator/health", 200)["status"] == "UP", "backend not ready")
        restored = api.expect("GET", transfer_path, 200)
        status(restored, "PENDING")
        require(restored["transfer"]["holdId"] == original["holdId"]
                and [item["id"] for item in restored["attempts"]] == [attempt]
                and restored["settlements"] == [], "pending transfer evidence changed after restart")
        balance(api, sender, debit, debit)
        balance(api, recipient, 0)
        print("PASS pending transfer and hold survived restart", flush=True)

    sending = reference()
    accepted = api.expect("POST", f"{transfer_path}/attempts/{attempt}/outcome", 200,
                          {"status": "ACCEPTED", "sendingPartnerReference": sending})
    status(accepted, "ACCEPTED")
    if delivered_before_return:
        latency(api, transfer_path, maximum)
        delivery = evidence(quote, attempt, "DELIVERED", credit, sending)
        premature = api.expect("POST", transfer_path + "/settlements", 409,
                               {**delivery, "destinationAmountMinor": credit + 1})
        require(error_code(premature) == "SETTLEMENT_AMOUNT_MISMATCH", "wrong amount conflict")
        balance(api, sender, debit, debit)
        balance(api, recipient, 0)
        debit_journal, credit_journal = replay_settlement(api, transfer_path, delivery, "DELIVERED", 1)
        journal(api, debit_journal, debit)
        journal(api, credit_journal, credit)
        balance(api, sender, 0)
        balance(api, recipient, credit)

    reversal = evidence(quote, attempt, "RETURNED", credit if delivered_before_return else 0)
    source_journal, destination_journal = replay_settlement(
        api, transfer_path, reversal, "RETURNED", 2 if delivered_before_return else 1)
    if delivered_before_return:
        journal(api, source_journal, debit)
        journal(api, destination_journal, credit)
        require((source_journal, destination_journal) != (debit_journal, credit_journal),
                "return must have its own journals")
    else:
        require(source_journal is None and destination_journal is None,
                "return before delivery should only release the hold")
    balance(api, sender, debit)
    balance(api, recipient, 0)
    print(f"PASS {source} -> {destination} {'post-delivery' if delivered_before_return else 'pre-delivery'} "
          f"return transfer={original['id']}", flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--test-db", action="store_true", required=True,
                        help="confirm the server uses the disposable B8 test database")
    parser.add_argument("--restart-check", action="store_true", help="pause to restart the local backend")
    parser.add_argument("--status-p95-ms", type=float, help="optional local status-latency threshold")
    args = parser.parse_args()
    if args.status_p95_ms is not None and (not isfinite(args.status_p95_ms) or args.status_p95_ms <= 0):
        parser.error("--status-p95-ms must be finite and positive")
    api = Simulator(URL, getpass("Local WanafPay admin password: "))
    operator_password = getpass("Local WanafPay operator password: ")
    try:
        require(api.expect("GET", "/actuator/health", 200)["status"] == "UP", "backend not ready")
        check_route(api, "TZ", "AE", operator_password, args.restart_check, args.status_p95_ms)
        check_route(api, "AE", "TZ", operator_password, delivered_before_return=False)
        print("PASS duplicate submission, settlement replay, return and access-control checks")
        if not args.restart_check:
            print("SKIP restart recovery (enable with --restart-check)")
    except (TestFailure, KeyError, EOFError) as failure:
        parser.exit(1, f"FAIL {failure}\n")


if __name__ == "__main__":
    main()
