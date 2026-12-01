#!/usr/bin/env bash
set -euo pipefail

base=src/main/java/com/wanafpay/backend
security="$base/security"
migration=src/main/resources/db/migration/V2__create_access_audit_events.sql

if [[ ! -f pom.xml || ! -f "$base/WanafPayApplication.java" || \
      ! -f "$base/api/ApiExceptionHandler.java" ]]; then
  echo 'Run this from wanafpay-backend after applying B1 Task 2.' >&2
  exit 1
fi

for file in "$security/SecurityConfiguration.java" \
            "$security/StaffController.java" "$migration"; do
  if [[ -e "$file" || -L "$file" ]]; then
    echo "File already exists: $file" >&2
    exit 1
  fi
done

python3 - <<'PY'
from pathlib import Path
import xml.etree.ElementTree as ET

pom = Path("pom.xml")
source = pom.read_text()
root = ET.fromstring(source)
ns = {"m": "http://maven.apache.org/POM/4.0.0"}
dependencies = root.findall("m:dependencies/m:dependency/m:artifactId", ns)

if not any(node.text == "spring-boot-starter-security" for node in dependencies):
    marker = "    </dependencies>"
    if source.count(marker) != 1:
        raise SystemExit("Could not locate the project's dependencies in pom.xml.")
    dependency = """        <dependency>
            <groupId>org.springframework.boot</groupId>
            <artifactId>spring-boot-starter-security</artifactId>
        </dependency>
"""
    updated = source.replace(marker, dependency + marker, 1)
    ET.fromstring(updated)
    pom.write_text(updated)
PY

mkdir -p "$security"
set -o noclobber

cat > "$migration" <<'EOF'
CREATE TABLE access_audit_events (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    occurred_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    actor VARCHAR(100),
    action VARCHAR(40) NOT NULL,
    http_status SMALLINT NOT NULL CHECK (http_status BETWEEN 100 AND 599)
);
EOF

cat > "$security/SecurityConfiguration.java" <<'EOF'
package com.wanafpay.backend.security;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.www.BasicAuthenticationFilter;
import org.springframework.web.filter.OncePerRequestFilter;

@Configuration(proxyBeanMethods = false)
public class SecurityConfiguration {

    @Bean
    BCryptPasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    InMemoryUserDetailsManager staffUsers(Environment env, BCryptPasswordEncoder encoder) {
        var users = new InMemoryUserDetailsManager();
        if (env.acceptsProfiles(Profiles.of("local-auth"))) {
            addLocalUser(users, env, encoder, "admin", "ADMIN", "WANAFPAY_ADMIN_PASSWORD");
            addLocalUser(users, env, encoder, "operator", "OPERATOR", "WANAFPAY_OPERATOR_PASSWORD");
        }
        return users;
    }

    private void addLocalUser(InMemoryUserDetailsManager users, Environment env,
            BCryptPasswordEncoder encoder, String username, String role, String variable) {
        String password = env.getRequiredProperty(variable);
        if (password.length() < 16 || password.getBytes(StandardCharsets.UTF_8).length > 72) {
            throw new IllegalStateException(variable + " must have at least 16 characters and at most 72 bytes.");
        }
        users.createUser(User.withUsername(username)
                .password(encoder.encode(password))
                .roles(role)
                .build());
    }

    @Bean
    SecurityFilterChain securityFilterChain(HttpSecurity http, ObjectMapper json, JdbcClient jdbc)
            throws Exception {
        var unauthorized = (org.springframework.security.web.AuthenticationEntryPoint)
                (request, response, exception) -> {
                    response.setHeader(HttpHeaders.WWW_AUTHENTICATE, "Basic realm=\"WanafPay\"");
                    writeProblem(response, json, HttpStatus.UNAUTHORIZED,
                            "AUTHENTICATION_REQUIRED", "Valid staff credentials are required.");
                };

        return http
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .requestCache(cache -> cache.disable())
                .httpBasic(basic -> basic.authenticationEntryPoint(unauthorized))
                .exceptionHandling(errors -> errors
                        .authenticationEntryPoint(unauthorized)
                        .accessDeniedHandler((request, response, exception) ->
                                writeProblem(response, json, HttpStatus.FORBIDDEN,
                                        "ACCESS_DENIED", "Your account does not have access.")))
                .authorizeHttpRequests(auth -> auth
                        .dispatcherTypeMatchers(DispatcherType.ERROR).permitAll()
                        .requestMatchers(HttpMethod.GET, "/actuator/health",
                                "/openapi/wanafpay-v1.yaml", "/v1/markets",
                                "/v1/markets/{countryCode}").permitAll()
                        .requestMatchers(HttpMethod.GET, "/v1/auth/me").authenticated()
                        .requestMatchers(HttpMethod.GET, "/v1/admin/audit-events").hasRole("ADMIN")
                        .anyRequest().denyAll())
                .addFilterBefore(new AccessAuditFilter(jdbc), BasicAuthenticationFilter.class)
                .build();
    }

    private static void writeProblem(HttpServletResponse response, ObjectMapper json,
            HttpStatus status, String code, String detail) throws IOException {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(status, detail);
        problem.setProperty("code", code);
        response.setStatus(status.value());
        response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        json.writeValue(response.getOutputStream(), problem);
    }

    private static final class AccessAuditFilter extends OncePerRequestFilter {

        private static final Logger log = LoggerFactory.getLogger(AccessAuditFilter.class);
        private final JdbcClient jdbc;

        private AccessAuditFilter(JdbcClient jdbc) {
            this.jdbc = jdbc;
        }

        @Override
        protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                FilterChain chain) throws ServletException, IOException {
            String path = request.getServletPath();
            String action = switch (path) {
                case "/v1/auth/me" -> "STAFF_IDENTITY_READ";
                case "/v1/admin/audit-events" -> "ADMIN_AUDIT_READ";
                default -> null;
            };
            chain.doFilter(request, response);
            if (action == null) {
                return;
            }

            Authentication auth = SecurityContextHolder.getContext().getAuthentication();
            String actor = auth == null || auth instanceof AnonymousAuthenticationToken
                    ? null : auth.getName();

            try {
                jdbc.sql("""
                        INSERT INTO access_audit_events (actor, action, http_status)
                        VALUES (:actor, :action, :status)
                        """)
                        .param("actor", actor, java.sql.Types.VARCHAR)
                        .param("action", action)
                        .param("status", response.getStatus())
                        .update();
            } catch (DataAccessException exception) {
                log.error("Could not persist access audit event for action {}", action, exception);
            }
        }
    }
}
EOF

cat > "$security/StaffController.java" <<'EOF'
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
EOF

echo 'B1 Task 3 files created.'