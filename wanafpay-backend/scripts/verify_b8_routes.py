#!/usr/bin/env python3
"""Run four low-value wallet routes against a fresh loopback simulator database."""

import argparse
from getpass import getpass
from uuid import uuid4

from verify_b3_concurrency import Simulator, TestFailure, check_journal, require

PARTNERS = {"TZ": ("SELCOM", "TZS"), "AE": ("UAE_PARTNER", "AED")}
# All values are minor units. Caps apply to total debit and recipient credit.
CAP = {"TZ": 10_000, "AE": 50}
DOMESTIC = {"TZ": 1_000, "AE": 10}
CROSS_BORDER = {"TZ": 7_000, "AE": 10}


def reference():
    return "b81-" + uuid4().hex


def root(customer):
    return f"/v1/admin/customers/{customer}"


def balance(api, customer, posted, held=0):
    api.check_balance(customer, posted, 0, held, posted - held)


def journal(api, journal_id, amount):
    require(journal_id, "missing posted journal")
    check_journal(api.expect("GET", f"/v1/admin/ledger/journals/{journal_id}", 200), amount)


def confirm(api, path, pending, country, amount):
    partner, currency = PARTNERS[country]
    require((pending["status"], pending["partner"], pending["currencyCode"], pending["amountMinor"])
            == ("PENDING", partner, currency, amount), "unexpected pending operation")
    partner_path = f"/v1/admin/partners/simulator/operations/{partner}/{pending['partnerReference']}"
    outcome = api.expect("POST", partner_path + "/outcome", 200, {"status": "CONFIRMED"})
    require(outcome["status"] == "CONFIRMED", "simulator operation did not confirm")
    complete = api.expect("POST", path + "/reconcile", 200)
    require(complete["status"] == "CONFIRMED" and complete["id"] == pending["id"]
            and complete["partnerReference"] == pending["partnerReference"], "operation did not reconcile")
    journal(api, complete["journalId"], amount)
    return complete


def fund(api, sender, country, amount):
    require(0 < amount <= CAP[country], "funding amount exceeds test cap")
    path = root(sender) + "/funding"
    pending = api.expect("POST", path, 200,
                         {"operation": "TOP_UP", "requestReference": reference(), "amountMinor": amount})
    balance(api, sender, 0)
    confirm(api, f"{path}/{pending['id']}", pending, country, amount)
    balance(api, sender, amount)


def domestic(api, country):
    sender, recipient = api.customer(country), api.customer(country)
    amount = DOMESTIC[country]
    fund(api, sender, country, amount)
    path = root(sender) + "/transfers/domestic"
    pending = api.expect("POST", path, 200, {"recipientCustomerId": recipient,
                         "requestReference": reference(), "amountMinor": amount})
    balance(api, sender, amount, amount)
    balance(api, recipient, 0)
    path += f"/{pending['id']}"
    complete = confirm(api, path, pending, country, amount)
    require(api.expect("GET", path, 200)["journalId"] == complete["journalId"], "journal reference changed")
    balance(api, sender, 0)
    balance(api, recipient, amount)
    return f"transfer={pending['id']} simulator_reference={complete['partnerReference']} journal={complete['journalId']}"


def cross_border(api, source, destination):
    sender, recipient = api.customer(source), api.customer(destination)
    path = root(sender) + "/transfers/cross-border"
    amount = CROSS_BORDER[source]
    quote = api.expect("POST", path + "/quotes", 200,
                       {"recipientCustomerId": recipient, "requestReference": reference(), "sendAmountMinor": amount})
    require((quote["sourcePartner"], quote["sourceCurrency"]) == PARTNERS[source]
            and (quote["destinationPartner"], quote["destinationCurrency"]) == PARTNERS[destination],
            "quote routed to the wrong partners or currencies")
    debit, credit = quote["totalDebitMinor"], quote["receiveAmountMinor"]
    require(quote["sendAmountMinor"] == amount and quote["feeMinor"] >= 0
            and debit == amount + quote["feeMinor"] and debit <= CAP[source]
            and 0 < credit <= CAP[destination], "quote falls outside low-value test limits")
    fund(api, sender, source, debit)
    view = api.expect("POST", path, 200, {"quoteId": quote["id"], "requestReference": reference(),
                      "purposeCode": "PERSONAL_TRANSFER", "acceptedQuote": True})
    transfer_id = view["transfer"]["id"]
    path += f"/{transfer_id}"
    pending = api.expect("GET", path, 200)
    require(pending["transfer"]["status"] == "PENDING" and len(pending["attempts"]) == 1
            and pending["attempts"][0]["route"] == "DIRECT", "expected a single pending direct attempt")
    balance(api, sender, debit, debit)
    balance(api, recipient, 0)
    attempt = pending["attempts"][0]["id"]
    sending, receiving = reference(), reference()
    accepted = api.expect("POST", f"{path}/attempts/{attempt}/outcome", 200,
                          {"status": "ACCEPTED", "sendingPartnerReference": sending})
    require(accepted["transfer"]["status"] == "ACCEPTED", "acceptance was not recorded")
    balance(api, sender, debit, debit)
    balance(api, recipient, 0)
    api.expect("POST", path + "/settlements", 200, {
        "attemptId": attempt, "type": "DELIVERED", "sendingPartnerReference": sending,
        "receivingPartnerReference": receiving, "sourceCurrency": quote["sourceCurrency"],
        "destinationCurrency": quote["destinationCurrency"],
        "sourceAmountMinor": debit, "destinationAmountMinor": credit,
    })
    delivered = api.expect("GET", path, 200)
    require(delivered["transfer"]["status"] == "DELIVERED" and len(delivered["settlements"]) == 1,
            "expected exactly one delivery")
    settlement = delivered["settlements"][0]
    require((settlement["sendingPartnerReference"], settlement["receivingPartnerReference"])
            == (sending, receiving), "settlement references do not match")
    journal(api, settlement["sourceJournalId"], debit)
    journal(api, settlement["destinationJournalId"], credit)
    balance(api, sender, 0)
    balance(api, recipient, credit)
    return (f"transfer={transfer_id} sending_reference={sending} receiving_reference={receiving} "
            f"debit={debit} {quote['sourceCurrency']} credit={credit} {quote['destinationCurrency']} (minor units)")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--test-db", required=True, action="store_true",
                        help="confirm the loopback server uses a disposable database")
    parser.parse_args()
    api = Simulator("http://127.0.0.1:8081", getpass("Local WanafPay admin password: "))
    try:
        health = api.expect("GET", "/actuator/health", 200)
        require(health["status"] == "UP", "backend health is not UP")
        for source, destination in (("TZ", "TZ"), ("AE", "AE"), ("TZ", "AE"), ("AE", "TZ")):
            route = f"{source} -> {destination}"
            print(f"RUN SIMULATOR {route}", flush=True)
            result = (domestic(api, source) if source == destination
                      else cross_border(api, source, destination))
            print(f"PASS SIMULATOR {route} {result}", flush=True)
    except (TestFailure, KeyError) as failure:
        parser.exit(1, f"FAIL {failure}\n")


if __name__ == "__main__":
    main()
