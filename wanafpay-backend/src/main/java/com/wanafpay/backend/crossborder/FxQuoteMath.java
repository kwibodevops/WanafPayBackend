package com.wanafpay.backend.crossborder;

import java.math.BigDecimal;
import java.math.RoundingMode;

final class FxQuoteMath {

    private FxQuoteMath() {}

    static Amounts calculate(long sendMinor, BigDecimal rate, int feeBps) {
        BigDecimal principal = BigDecimal.valueOf(sendMinor);
        long fee = principal.multiply(BigDecimal.valueOf(feeBps)).movePointLeft(4)
                .setScale(0, RoundingMode.CEILING).longValueExact();
        // Both supported currencies use two decimal places in the WanafPay ledger.
        long receive = principal.multiply(rate).setScale(0, RoundingMode.HALF_UP).longValueExact();
        return new Amounts(fee, Math.addExact(sendMinor, fee), receive);
    }

    record Amounts(long fee, long totalDebit, long receive) {}
}
