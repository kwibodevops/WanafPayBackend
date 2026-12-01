package com.wanafpay.backend.security;

import java.time.OffsetDateTime;
import java.util.List;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class StaffController {

    private final JdbcClient jdbc;

    public StaffController(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @GetMapping("/v1/auth/me")
    public StaffIdentity me(Authentication authentication) {
        return new StaffIdentity(authentication.getName(), authentication.getAuthorities().stream()
                .map(GrantedAuthority::getAuthority)
                .sorted()
                .toList());
    }

    @GetMapping("/v1/admin/audit-events")
    public List<AuditEvent> auditEvents() {
        return jdbc.sql("""
                SELECT id, occurred_at, actor, action, http_status
                FROM access_audit_events
                ORDER BY id DESC
                LIMIT 50
                """)
                .query(AuditEvent.class)
                .list();
    }

    public record StaffIdentity(String username, List<String> authorities) {}

    public record AuditEvent(long id, OffsetDateTime occurredAt, String actor,
            String action, int httpStatus) {}
}
