package com.wanafpay.backend.crossborder;

import java.math.BigDecimal;
import java.math.RoundingMode;

import org.springframework.core.env.Environment;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

@Component
class SimulatedFxDesk {

    private final Environment environment;

    SimulatedFxDesk(Environment environment) {
        this.environment = environment;
    }

    Terms terms(String sourceCurrency) {
        String direction = switch (sourceCurrency) {
            case "TZS" -> "TZS_AED";
            case "AED" -> "AED_TZS";
            default -> throw new IllegalArgumentException("Unsupported simulator source currency");
        };
        try {
            String defaultRate = "TZS_AED".equals(direction) ? "0.001428571429" : "700";
            String configured = environment.getProperty("WANAFPAY_FX_" + direction + "_RATE", defaultRate);
            if (!configured.matches("[0-9]{1,12}(\\.[0-9]{1,12})?")) {
                throw new IllegalArgumentException("Invalid simulator rate");
            }
            BigDecimal rate = new BigDecimal(configured).setScale(12, RoundingMode.UNNECESSARY);
            int feeBps = Integer.parseInt(environment.getProperty("WANAFPAY_FX_" + direction + "_FEE_BPS", "100"));
            int ttl = Integer.parseInt(environment.getProperty("WANAFPAY_FX_QUOTE_TTL_SECONDS", "120"));
            if (rate.signum() <= 0 || feeBps < 0 || feeBps > 10000 || ttl < 1 || ttl > 3600) {
                throw new IllegalArgumentException("Invalid simulator FX terms");
            }
            return new Terms(rate, feeBps, ttl);
        } catch (IllegalArgumentException exception) {
            throw FxQuoteService.problem(HttpStatus.SERVICE_UNAVAILABLE, "FX_QUOTE_TERMS_UNAVAILABLE",
                    "The simulator exchange rate, fee, or expiry configuration is invalid.");
        }
    }

    record Terms(BigDecimal rate, int feeBps, int ttlSeconds) {}
}
