package com.wanafpay.backend.partner;

import java.util.Arrays;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.web.ErrorResponseException;

import com.wanafpay.backend.partner.PartnerAdapter.Command;
import com.wanafpay.backend.partner.PartnerAdapter.Operation;
import com.wanafpay.backend.partner.PartnerAdapter.OperationResult;
import com.wanafpay.backend.partner.PartnerAdapter.Route;
import com.wanafpay.backend.partner.PartnerAdapter.Status;

@Service
public class PartnerSimulationService {

    private final Map<Route, PartnerAdapter> adapters;
    private final SimulatedPartnerStore store;
    private final JdbcClient jdbc;

    public PartnerSimulationService(SimulatedPartnerStore store, JdbcClient jdbc) {
        this.store = store;
        this.jdbc = jdbc;
        this.adapters = Arrays.stream(Route.values()).collect(Collectors.toUnmodifiableMap(
                Function.identity(), route -> new SimulatorAdapter(route, store)));
    }

    public OperationResult submit(UUID customerId, UUID recipientCustomerId, Operation operation,
            String requestReference, Long amountMinor) {
        if (customerId == null || operation == null || amountMinor == null || amountMinor <= 0
                || requestReference == null || !requestReference.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,99}$")
                || ((recipientCustomerId != null) != (operation == Operation.DOMESTIC_TRANSFER))
                || customerId.equals(recipientCustomerId)) {
            throw problem(HttpStatus.BAD_REQUEST, "INVALID_PARTNER_REQUEST",
                    "Provide a customer, operation, reference, and positive amount. A domestic transfer needs a different recipient.");
        }

        Wallet sender = wallet(customerId);
        Wallet recipient = recipientCustomerId == null ? null : wallet(recipientCustomerId);
        if (recipient != null && recipient.route() != sender.route()) {
            throw problem(HttpStatus.CONFLICT, "PARTNER_ROUTE_MISMATCH",
                    "A domestic transfer requires both wallets to use the same partner.");
        }

        return adapters.get(sender.route()).submit(new Command(requestReference, operation,
                sender.reference(), recipient == null ? null : recipient.reference(), amountMinor));
    }

    public OperationResult inquire(Route route, UUID reference) {
        return adapters.get(route).inquire(reference.toString());
    }

    public OperationResult resolve(Route route, UUID reference, Status outcome) {
        if (outcome != Status.CONFIRMED && outcome != Status.FAILED) {
            throw problem(HttpStatus.BAD_REQUEST, "INVALID_PARTNER_OUTCOME", "Choose CONFIRMED or FAILED.");
        }
        return store.resolve(route, reference, outcome);
    }

    private Wallet wallet(UUID customerId) {
        return jdbc.sql("""
                SELECT wallet_reference, partner_code, country_code, currency_code
                FROM customer_onboarding
                WHERE customer_id = :customer AND mode = 'SIMULATED' AND status = 'WALLET_ACTIVE'
                """).param("customer", customerId).query((rs, row) -> {
                    Route route = Route.valueOf(rs.getString("partner_code"));
                    if (!route.countryCode().equals(rs.getString("country_code"))
                            || !route.currencyCode().equals(rs.getString("currency_code"))) {
                        throw problem(HttpStatus.CONFLICT, "PARTNER_ROUTE_MISMATCH",
                                "The wallet country or currency does not match its configured partner.");
                    }
                    return new Wallet(rs.getString("wallet_reference"), route);
                }).optional().orElseThrow(() -> problem(HttpStatus.CONFLICT, "ACTIVE_SIMULATED_WALLET_REQUIRED",
                        "The customer must have an active simulated wallet."));
    }

    static ErrorResponseException problem(HttpStatus status, String code, String detail) {
        ProblemDetail body = ProblemDetail.forStatusAndDetail(status, detail);
        body.setProperty("code", code);
        return new ErrorResponseException(status, body, null);
    }

    private record Wallet(String reference, Route route) {}

    private record SimulatorAdapter(Route route, SimulatedPartnerStore store) implements PartnerAdapter {

        @Override
        public OperationResult submit(Command command) {
            return store.submit(route, command);
        }

        @Override
        public OperationResult inquire(String partnerReference) {
            return store.inquire(route, UUID.fromString(partnerReference));
        }
    }
}
