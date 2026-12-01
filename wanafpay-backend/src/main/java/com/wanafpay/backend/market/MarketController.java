package com.wanafpay.backend.market;

import java.util.List;
import java.util.Locale;

import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.ErrorResponseException;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/v1/markets")
public class MarketController {

    private final JdbcClient jdbc;

    public MarketController(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @GetMapping
    public List<Market> listMarkets() {
        return jdbc.sql("""
                SELECT country_code, currency_code, display_name
                FROM markets
                ORDER BY country_code
                """)
                .query(Market.class)
                .list();
    }

    @GetMapping("/{countryCode}")
    public Market getMarket(@PathVariable("countryCode") String countryCode) {
        if (!countryCode.matches("[A-Za-z]{2}")) {
            throw problem(HttpStatus.BAD_REQUEST, "INVALID_COUNTRY_CODE",
                    "Enter a two-letter country code, such as TZ or AE.");
        }

        return jdbc.sql("""
                SELECT country_code, currency_code, display_name
                FROM markets
                WHERE country_code = :countryCode
                """)
                .param("countryCode", countryCode.toUpperCase(Locale.ROOT))
                .query(Market.class)
                .optional()
                .orElseThrow(() -> problem(HttpStatus.NOT_FOUND, "MARKET_NOT_FOUND",
                        "WanafPay does not support the requested market."));
    }

    private ErrorResponseException problem(HttpStatus status, String code, String detail) {
        ProblemDetail body = ProblemDetail.forStatusAndDetail(status, detail);
        body.setProperty("code", code);
        return new ErrorResponseException(status, body, null);
    }
}
