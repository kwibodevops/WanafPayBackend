package com.wanafpay.backend.onboarding;

import java.time.OffsetDateTime;
import java.util.UUID;

import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.ErrorResponseException;

@Service
public class CustomerOnboardingService {

    private static final String SELECT_ONBOARDING = """
            SELECT customer_id, country_code, currency_code, partner_code, mode,
                   kyc_reference, status, wallet_reference, updated_at
            FROM customer_onboarding
            WHERE customer_id = :customerId
            """;

    private final JdbcClient jdbc;
    private final Environment environment;

    public CustomerOnboardingService(JdbcClient jdbc, Environment environment) {
        this.jdbc = jdbc;
        this.environment = environment;
    }

    public Onboarding status(UUID customerId) {
        return requireOnboarding(SELECT_ONBOARDING, customerId);
    }

    @Transactional
    public Onboarding start(UUID customerId, String actor) {
        requireSimulator();
        Customer customer = jdbc.sql("""
                SELECT country_code, phone_verified_at FROM customers
                WHERE id = :customerId FOR UPDATE
                """).param("customerId", customerId)
                .query((rs, row) -> new Customer(rs.getString("country_code"),
                        rs.getObject("phone_verified_at", OffsetDateTime.class)))
                .optional().orElseThrow(() -> problem(HttpStatus.NOT_FOUND, "CUSTOMER_NOT_FOUND",
                        "The customer does not exist."));

        if (customer.phoneVerifiedAt() == null) {
            throw problem(HttpStatus.CONFLICT, "PHONE_VERIFICATION_REQUIRED",
                    "The customer must verify their phone before KYC can begin.");
        }

        Route route = switch (customer.countryCode()) {
            case "TZ" -> new Route("SELCOM", "TZS");
            case "AE" -> new Route("UAE_PARTNER", "AED");
            default -> throw problem(HttpStatus.BAD_REQUEST, "ONBOARDING_ROUTE_UNAVAILABLE",
                    "Wallet onboarding is unavailable for this country of residence.");
        };

        int inserted = jdbc.sql("""
                INSERT INTO customer_onboarding
                    (customer_id, country_code, currency_code, partner_code, mode, kyc_reference)
                VALUES (:customerId, :country, :currency, :partner, 'SIMULATED', :kycReference)
                ON CONFLICT (customer_id) DO NOTHING
                """).param("customerId", customerId).param("country", customer.countryCode())
                .param("currency", route.currencyCode()).param("partner", route.partnerCode())
                .param("kycReference", UUID.randomUUID()).update();

        if (inserted == 1) {
            audit(actor, "KYC_SIMULATION_STARTED");
        }
        return status(customerId);
    }

    @Transactional
    public Onboarding simulate(UUID customerId, PartnerEvent event, String actor) {
        requireSimulator();
        if (event == null) {
            throw problem(HttpStatus.BAD_REQUEST, "PARTNER_EVENT_REQUIRED", "Select a simulator event.");
        }

        Onboarding current = requireOnboarding(SELECT_ONBOARDING + " FOR UPDATE", customerId);
        Status next = switch (event) {
            case KYC_APPROVED -> Status.WALLET_PENDING;
            case KYC_REJECTED -> Status.KYC_REJECTED;
            case WALLET_CONFIRMED -> Status.WALLET_ACTIVE;
        };

        if (current.status() == next
                || (event == PartnerEvent.KYC_APPROVED && current.status() == Status.WALLET_ACTIVE)) {
            return current;
        }

        Status expected = event == PartnerEvent.WALLET_CONFIRMED
                ? Status.WALLET_PENDING : Status.KYC_PENDING;
        if (current.status() != expected) {
            throw problem(HttpStatus.CONFLICT, "INVALID_ONBOARDING_TRANSITION",
                    "This event is unavailable in the current onboarding state.");
        }

        if (next == Status.WALLET_ACTIVE) {
            jdbc.sql("""
                    UPDATE customer_onboarding SET status = 'WALLET_ACTIVE',
                        wallet_reference = :reference, updated_at = clock_timestamp()
                    WHERE customer_id = :customerId
                    """).param("reference", UUID.randomUUID()).param("customerId", customerId).update();
        } else {
            jdbc.sql("""
                    UPDATE customer_onboarding SET status = :status, updated_at = clock_timestamp()
                    WHERE customer_id = :customerId
                    """).param("status", next.name()).param("customerId", customerId).update();
        }

        audit(actor, "SIM_" + event.name());
        return status(customerId);
    }

    private Onboarding requireOnboarding(String sql, UUID customerId) {
        return jdbc.sql(sql).param("customerId", customerId).query((rs, row) -> new Onboarding(
                rs.getObject("customer_id", UUID.class), rs.getString("country_code"),
                rs.getString("currency_code"), rs.getString("partner_code"), rs.getString("mode"),
                rs.getObject("kyc_reference", UUID.class), Status.valueOf(rs.getString("status")),
                rs.getObject("wallet_reference", UUID.class),
                rs.getObject("updated_at", OffsetDateTime.class)))
                .optional().orElseThrow(() -> problem(HttpStatus.NOT_FOUND, "ONBOARDING_NOT_FOUND",
                        "No onboarding case exists for this customer."));
    }

    private void audit(String actor, String action) {
        jdbc.sql("""
                INSERT INTO access_audit_events (actor, action, http_status)
                VALUES (:actor, :action, 200)
                """).param("actor", actor).param("action", action).update();
    }

    private void requireSimulator() {
        String address = environment.getProperty("server.address", "");
        if (!environment.acceptsProfiles(Profiles.of("local-onboarding"))
                || !("127.0.0.1".equals(address) || "::1".equals(address))) {
            throw problem(HttpStatus.SERVICE_UNAVAILABLE, "ONBOARDING_SIMULATOR_DISABLED",
                    "The onboarding simulator is unavailable in this environment.");
        }
    }

    static ErrorResponseException problem(HttpStatus status, String code, String detail) {
        ProblemDetail body = ProblemDetail.forStatusAndDetail(status, detail);
        body.setProperty("code", code);
        return new ErrorResponseException(status, body, null);
    }

    public enum PartnerEvent { KYC_APPROVED, KYC_REJECTED, WALLET_CONFIRMED }

    public enum Status { KYC_PENDING, KYC_REJECTED, WALLET_PENDING, WALLET_ACTIVE }

    public record Onboarding(UUID customerId, String countryCode, String currencyCode,
            String partnerCode, String mode, UUID kycReference, Status status, UUID walletReference,
            OffsetDateTime updatedAt) {}

    private record Customer(String countryCode, OffsetDateTime phoneVerifiedAt) {}

    private record Route(String partnerCode, String currencyCode) {}
}
