package com.wanafpay.backend.crossborder;

import java.math.BigDecimal;
import java.util.List;

import org.springframework.stereotype.Component;

/**
 * Read-only view of the exchange rates the FX desk uses, for showing to merchants.
 * Quotes and transfers still go through {@link FxQuoteService}; this class never books anything.
 */
@Component
public class FxRateBoard {

    private static final List<String> SOURCES = List.of("TZS", "AED");

    private final SimulatedFxDesk desk;

    public FxRateBoard(SimulatedFxDesk desk) {
        this.desk = desk;
    }

    public List<Rate> rates() {
        return SOURCES.stream().map(source -> {
            SimulatedFxDesk.Terms terms = desk.terms(source);
            String target = "TZS".equals(source) ? "AED" : "TZS";
            return new Rate(source, target, terms.rate(), terms.feeBps());
        }).toList();
    }

    /** rate: units of targetCurrency for one unit of sourceCurrency. feeBps: fee in basis points (100 = 1%). */
    public record Rate(String sourceCurrency, String targetCurrency, BigDecimal rate, int feeBps) {}
}
