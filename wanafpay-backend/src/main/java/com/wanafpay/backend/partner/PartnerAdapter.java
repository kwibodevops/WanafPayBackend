package com.wanafpay.backend.partner;

import java.time.OffsetDateTime;

public interface PartnerAdapter {

    Route route();

    OperationResult submit(Command command);

    OperationResult inquire(String partnerReference);

    enum Route {
        SELCOM("TZ", "TZS"), UAE_PARTNER("AE", "AED");

        private final String countryCode;
        private final String currencyCode;

        Route(String countryCode, String currencyCode) {
            this.countryCode = countryCode;
            this.currencyCode = currencyCode;
        }

        public String countryCode() { return countryCode; }

        public String currencyCode() { return currencyCode; }
    }

    enum Operation { TOP_UP, CASH_OUT, DOMESTIC_TRANSFER }

    enum Status { PENDING, CONFIRMED, FAILED }

    record Command(String requestReference, Operation operation, String walletReference,
            String recipientWalletReference, long amountMinor) {}

    record OperationResult(String partnerReference, Route partner, String currencyCode,
            Command command, Status status, OffsetDateTime createdAt, OffsetDateTime resolvedAt) {}
}
