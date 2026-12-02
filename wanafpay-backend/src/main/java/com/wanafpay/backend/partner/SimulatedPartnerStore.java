package com.wanafpay.backend.partner;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import com.wanafpay.backend.partner.PartnerAdapter.Command;
import com.wanafpay.backend.partner.PartnerAdapter.Operation;
import com.wanafpay.backend.partner.PartnerAdapter.OperationResult;
import com.wanafpay.backend.partner.PartnerAdapter.Route;
import com.wanafpay.backend.partner.PartnerAdapter.Status;

@Repository
public class SimulatedPartnerStore {

    private static final String FIELDS = """
            id, partner_code, currency_code, request_reference, operation,
            wallet_reference, recipient_wallet_reference, amount_minor, status, created_at, resolved_at
            """;

    private final JdbcClient jdbc;

    public SimulatedPartnerStore(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public OperationResult submit(Route route, Command command) {
        var added = jdbc.sql("""
                INSERT INTO partner_simulator_operations
                    (id, partner_code, currency_code, request_reference, operation,
                    wallet_reference, recipient_wallet_reference, amount_minor)
                VALUES (:id, :partner, :currency, :reference, :operation,
                    :wallet, :recipient, :amount)
                ON CONFLICT (partner_code, request_reference) DO NOTHING
                RETURNING
                """ + FIELDS)
                .param("id", UUID.randomUUID()).param("partner", route.name())
                .param("currency", route.currencyCode()).param("reference", command.requestReference())
                .param("operation", command.operation().name())
                .param("wallet", UUID.fromString(command.walletReference()))
                .param("recipient", command.recipientWalletReference() == null ? null
                        : UUID.fromString(command.recipientWalletReference()), java.sql.Types.OTHER)
                .param("amount", command.amountMinor())
                .query(SimulatedPartnerStore::result).optional();
        if (added.isPresent()) {
            return added.get();
        }

        OperationResult existing = jdbc.sql("SELECT " + FIELDS + """
                FROM partner_simulator_operations
                WHERE partner_code = :partner AND request_reference = :reference
                """).param("partner", route.name()).param("reference", command.requestReference())
                .query(SimulatedPartnerStore::result).single();
        if (!existing.command().equals(command)) {
            throw PartnerSimulationService.problem(HttpStatus.CONFLICT, "PARTNER_REQUEST_CONFLICT",
                    "This partner request reference is already in use for a different operation.");
        }
        return existing;
    }

    public OperationResult inquire(Route route, UUID reference) {
        return jdbc.sql("SELECT " + FIELDS + """
                FROM partner_simulator_operations WHERE partner_code = :partner AND id = :id
                """).param("partner", route.name()).param("id", reference)
                .query(SimulatedPartnerStore::result).optional().orElseThrow(() ->
                        PartnerSimulationService.problem(HttpStatus.NOT_FOUND, "PARTNER_OPERATION_NOT_FOUND",
                                "No simulator operation exists at this partner for that reference."));
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public OperationResult resolve(Route route, UUID reference, Status outcome) {
        var resolved = jdbc.sql("""
                UPDATE partner_simulator_operations
                SET status = :status, resolved_at = clock_timestamp()
                WHERE id = :id AND partner_code = :partner AND status = 'PENDING'
                RETURNING
                """ + FIELDS).param("status", outcome.name()).param("id", reference)
                .param("partner", route.name()).query(SimulatedPartnerStore::result).optional();
        if (resolved.isPresent()) {
            return resolved.get();
        }
        OperationResult current = inquire(route, reference);
        if (current.status() != outcome) {
            throw PartnerSimulationService.problem(HttpStatus.CONFLICT, "PARTNER_OUTCOME_FINAL",
                    "This simulator operation already has a different terminal outcome.");
        }
        return current;
    }

    private static OperationResult result(ResultSet rs, int row) throws SQLException {
        Command command = new Command(rs.getString("request_reference"),
                Operation.valueOf(rs.getString("operation")), rs.getString("wallet_reference"),
                rs.getString("recipient_wallet_reference"), rs.getLong("amount_minor"));
        return new OperationResult(rs.getString("id"), Route.valueOf(rs.getString("partner_code")),
                rs.getString("currency_code"), command, Status.valueOf(rs.getString("status")),
                rs.getObject("created_at", OffsetDateTime.class), rs.getObject("resolved_at", OffsetDateTime.class));
    }
}
