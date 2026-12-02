package com.wanafpay.backend.reconciliation;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

final class ReconciliationMatcher {

    private ReconciliationMatcher() {}

    static <K extends Comparable<K>> List<Result<K>> match(Map<K, BigInteger> ledger, Map<K, BigInteger> partner) {
        var keys = new TreeSet<>(ledger.keySet());
        keys.addAll(partner.keySet());
        var results = new ArrayList<Result<K>>(keys.size());
        for (K key : keys) {
            BigInteger expected = ledger.get(key);
            BigInteger reported = partner.get(key);
            Outcome outcome;
            if (expected == null) {
                outcome = Outcome.MISSING_LEDGER;
            } else if (reported == null) {
                outcome = Outcome.MISSING_PARTNER;
            } else if (expected.equals(reported)) {
                outcome = Outcome.MATCHED;
            } else {
                outcome = Outcome.AMOUNT_MISMATCH;
            }
            results.add(new Result<>(key, expected, reported, outcome));
        }
        return results;
    }

    enum Outcome { MATCHED, MISSING_PARTNER, MISSING_LEDGER, AMOUNT_MISMATCH }

    record Result<K>(K key, BigInteger expected, BigInteger reported, Outcome outcome) {}
}
