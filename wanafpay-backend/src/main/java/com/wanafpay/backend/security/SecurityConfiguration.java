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
import org.springframework.security.authentication.dao.DaoAuthenticationProvider;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.www.BasicAuthenticationFilter;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.util.matcher.RequestMatcher;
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
            if (env.containsProperty("WANAFPAY_MERCHANT_STAFF_PASSWORD")) {
                addLocalUser(users, env, encoder, "merchant-staff", "MERCHANT_USER", "WANAFPAY_MERCHANT_STAFF_PASSWORD");
            }
        }
        return users;
    }

    @Bean
    UserDetailsService merchantAndStaffUsers(InMemoryUserDetailsManager staff, JdbcClient jdbc) {
        return username -> {
            if (!username.contains("@")) {
                return staff.loadUserByUsername(username);
            }
            String email = username.toLowerCase(java.util.Locale.ROOT);
            return jdbc.sql("SELECT password_hash FROM merchant_accounts WHERE email=:email")
                    .param("email", email).query(String.class).optional()
                    .map(hash -> User.withUsername(email).password(hash).roles("MERCHANT_USER").build())
                    .orElseThrow(() -> new UsernameNotFoundException("Account unavailable"));
        };
    }

    private static final String TEAM_PATH = "/v1/merchants/{merchantId}/team";
    private static final RequestMatcher[] TEAM_POSTS = {
        PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, TEAM_PATH + "/invite"),
        PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, TEAM_PATH + "/role"),
        PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, TEAM_PATH + "/revoke")
    };
    private static final RequestMatcher[] MERCHANT_SIGNUP_POSTS = {
        PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, "/v1/merchant-auth/challenges"),
        PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, "/v1/merchant-auth/verify"),
        PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, "/v1/merchant-auth/registration"),
        PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, "/v1/merchant-auth/registration/resume"),
        PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, "/v1/merchant-auth/registration/resend"),
        PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, "/v1/merchant-auth/registration/verify"),
        PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, "/v1/merchant-auth/password-reset"),
        PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, "/v1/merchant-auth/password-reset/verify")
    };

    private void addLocalUser(InMemoryUserDetailsManager users, Environment env,
            BCryptPasswordEncoder encoder, String username, String role, String variable) {
        String password = env.getRequiredProperty(variable);
        if (password.length() < 12 || password.getBytes(StandardCharsets.UTF_8).length > 72) {
            throw new IllegalStateException(variable + " must have at least 12 characters and at most 72 bytes.");
        }
        users.createUser(User.withUsername(username)
                .password(encoder.encode(password))
                .roles(role)
                .build());
    }

    private static final RequestMatcher[] CUSTOMER_AUTH_POSTS = {
        PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, "/v1/customers/auth/register"),
        PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, "/v1/customers/auth/register/verify"),
        PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, "/v1/customers/auth/recovery"),
        PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, "/v1/customers/auth/recovery/verify")
    };

    private static final String ONBOARDING_PATH = "/v1/admin/customers/{customerId}/onboarding";
    private static final RequestMatcher[] ONBOARDING_POSTS = {
        PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, ONBOARDING_PATH),
        PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, ONBOARDING_PATH + "/simulate")
    };

    private static final String CUSTOMER_RISK_PATH = "/v1/admin/customers/{customerId}/risk";
    private static final RequestMatcher[] RISK_REVIEWER_POSTS = {
        PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, CUSTOMER_RISK_PATH + "/assessment"),
        PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, CUSTOMER_RISK_PATH + "/reviews")
    };
    private static final RequestMatcher[] RISK_ADMIN_POSTS = {
        PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, "/v1/admin/risk/limits/{countryCode}"),
        PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST,
                CUSTOMER_RISK_PATH + "/reviews/{reviewId}/decision")
    };

    private static final RequestMatcher LEDGER_SIMULATION_POST =
            PathPatternRequestMatcher.withDefaults().matcher(
                    HttpMethod.POST, "/v1/admin/ledger/simulate/confirmed-events");

    private static final String WALLET_PATH = "/v1/admin/customers/{customerId}/wallet";
    private static final RequestMatcher[] WALLET_SIMULATION_POSTS = {
        PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, WALLET_PATH + "/pockets"),
        PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, WALLET_PATH + "/pockets/{pocketId}/moves"),
        PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, WALLET_PATH + "/holds"),
        PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, WALLET_PATH + "/holds/{holdId}/release")
    };

    private static final String PARTNER_SIMULATION_PATH = "/v1/admin/partners/simulator/operations";
    private static final RequestMatcher[] PARTNER_SIMULATION_POSTS = {
        PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, PARTNER_SIMULATION_PATH),
        PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST,
                PARTNER_SIMULATION_PATH + "/{partner}/{reference}/outcome")
    };

    private static final String FUNDING_PATH = "/v1/admin/customers/{customerId}/funding";
    private static final String DOMESTIC_PATH = "/v1/admin/customers/{customerId}/transfers/domestic";
    private static final RequestMatcher[] FUNDING_POSTS = {
        PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, FUNDING_PATH),
        PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, FUNDING_PATH + "/{fundingId}/reconcile"),
        PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, DOMESTIC_PATH),
        PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, DOMESTIC_PATH + "/{transferId}/reconcile")
    };

    private static final String FX_QUOTE_PATH = "/v1/admin/customers/{customerId}/transfers/cross-border/quotes";
    private static final RequestMatcher FX_QUOTE_POST =
            PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, FX_QUOTE_PATH);

    private static final String CROSS_BORDER_PATH = "/v1/admin/customers/{customerId}/transfers/cross-border";
    private static final RequestMatcher[] CROSS_BORDER_POSTS = {
        PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, CROSS_BORDER_PATH),
        PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, CROSS_BORDER_PATH + "/{transferId}/fallback"),
        PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, CROSS_BORDER_PATH + "/{transferId}/close-failed"),
        PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST,
                CROSS_BORDER_PATH + "/{transferId}/attempts/{attemptId}/outcome"),
        PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, CROSS_BORDER_PATH + "/{transferId}/settlements")
    };

    private static final String MERCHANT_PATH = "/v1/merchants/{merchantId}";
    private static final RequestMatcher[] MERCHANT_ADMIN_POSTS = {
        PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, "/v1/merchants"),
        PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, MERCHANT_PATH + "/kyb/decision"),
        PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST,
                MERCHANT_PATH + "/payout/changes/{changeId}/decision")
    };
    private static final RequestMatcher[] MERCHANT_OWNER_POSTS = {
        PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, MERCHANT_PATH + "/branches"),
        PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, MERCHANT_PATH + "/staff"),
        PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, MERCHANT_PATH + "/staff/{username}/revoke"),
        PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, MERCHANT_PATH + "/payout/changes")
    };

    private static final RequestMatcher CHECKOUT_CONFIRM_POST =
            PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, "/v1/admin/pay/{token}/confirm");
    private static final RequestMatcher[] CHECKOUT_MERCHANT_POSTS = {
        PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, MERCHANT_PATH + "/payment-requests"),
        PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, MERCHANT_PATH + "/payment-requests/{token}/revoke"),
        PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, MERCHANT_PATH + "/payments/{paymentId}/refunds")
    };

    private static final String SANDBOX_REQUESTS = "/v1/sandbox/payment-requests";
    private static final RequestMatcher SANDBOX_POST =
            PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, SANDBOX_REQUESTS);
    private static final RequestMatcher[] MERCHANT_INTEGRATION_POSTS = {
        PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, MERCHANT_PATH + "/settlements"),
        PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, MERCHANT_PATH + "/developer/credentials"),
        PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, MERCHANT_PATH + "/developer/live-access"),
        PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST,
                MERCHANT_PATH + "/developer/credentials/{credentialId}/revoke"),
        PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST,
                MERCHANT_PATH + "/webhooks/events/{eventId}/deliver")
    };
    private static final RequestMatcher[] MERCHANT_DASHBOARD_POSTS = {
        PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST,
                MERCHANT_PATH + "/notifications/{notificationId}/read"),
        PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, MERCHANT_PATH + "/notifications/read-all"),
        PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, MERCHANT_PATH + "/support/tickets"),
        PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST,
                MERCHANT_PATH + "/support/tickets/{ticketId}/messages")
    };
    private static final RequestMatcher[] MERCHANT_INTEGRATION_ADMIN_POSTS = {
        PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST,
                "/v1/admin/merchants/{merchantId}/settlements/{settlementId}/outcome"),
        PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST,
                "/v1/admin/merchants/{merchantId}/developer/live-access/decision")
    };

    private static final String RECONCILIATION_RUNS = "/v1/admin/reconciliation/runs";
    private static final RequestMatcher RECONCILIATION_POST =
            PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, RECONCILIATION_RUNS);

    private static final String SUPPORT_ROOT = "/v1/admin/support";
    private static final RequestMatcher[] SUPPORT_POSTS = {
        PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, SUPPORT_ROOT + "/cases"),
        PathPatternRequestMatcher.withDefaults().matcher(HttpMethod.POST, SUPPORT_ROOT + "/cases/{caseId}/actions")
    };

    private static final String OPERATIONS_ROOT = "/v1/admin/operations";
    private static final RequestMatcher ADJUSTMENT_PROPOSE = PathPatternRequestMatcher.withDefaults()
            .matcher(HttpMethod.POST, OPERATIONS_ROOT + "/adjustments");
    private static final RequestMatcher ADJUSTMENT_DECIDE = PathPatternRequestMatcher.withDefaults()
            .matcher(HttpMethod.POST, OPERATIONS_ROOT + "/adjustments/{adjustmentId}/decision");
    private static final RequestMatcher NOTIFICATION_READ = PathPatternRequestMatcher.withDefaults()
            .matcher(HttpMethod.POST, OPERATIONS_ROOT + "/customers/{customerId}/notifications/{notificationId}/read");

    @Bean
    SecurityFilterChain securityFilterChain(HttpSecurity http, ObjectMapper json, JdbcClient jdbc,
            @Qualifier("merchantAndStaffUsers") UserDetailsService users, BCryptPasswordEncoder encoder)
            throws Exception {
        var unauthorized = (org.springframework.security.web.AuthenticationEntryPoint)
                (request, response, exception) -> {
                    response.setHeader(HttpHeaders.WWW_AUTHENTICATE, "Basic realm=\"WanafPay\"");
                    writeProblem(response, json, HttpStatus.UNAUTHORIZED,
                            "AUTHENTICATION_REQUIRED", "Valid staff credentials are required.");
                };

        var provider = new DaoAuthenticationProvider(users);
        provider.setPasswordEncoder(encoder);
        return http.authenticationProvider(provider)
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .requestCache(cache -> cache.disable())
                .csrf(csrf -> csrf.ignoringRequestMatchers(CUSTOMER_AUTH_POSTS)
                        .ignoringRequestMatchers(MERCHANT_SIGNUP_POSTS)
                        .ignoringRequestMatchers(TEAM_POSTS)
                        .ignoringRequestMatchers(ONBOARDING_POSTS)
                        .ignoringRequestMatchers(RISK_REVIEWER_POSTS)
                        .ignoringRequestMatchers(RISK_ADMIN_POSTS)
                        .ignoringRequestMatchers(LEDGER_SIMULATION_POST)
                        .ignoringRequestMatchers(WALLET_SIMULATION_POSTS)
                        .ignoringRequestMatchers(PARTNER_SIMULATION_POSTS)
                        .ignoringRequestMatchers(FUNDING_POSTS)
                        .ignoringRequestMatchers(FX_QUOTE_POST)
                        .ignoringRequestMatchers(CROSS_BORDER_POSTS)
                        .ignoringRequestMatchers(MERCHANT_ADMIN_POSTS)
                        .ignoringRequestMatchers(MERCHANT_OWNER_POSTS)
                        .ignoringRequestMatchers(CHECKOUT_CONFIRM_POST)
                        .ignoringRequestMatchers(CHECKOUT_MERCHANT_POSTS)
                        .ignoringRequestMatchers(SANDBOX_POST)
                        .ignoringRequestMatchers(MERCHANT_INTEGRATION_POSTS)
                        .ignoringRequestMatchers(MERCHANT_INTEGRATION_ADMIN_POSTS)
                        .ignoringRequestMatchers(MERCHANT_DASHBOARD_POSTS)
                        .ignoringRequestMatchers(RECONCILIATION_POST)
                        .ignoringRequestMatchers(SUPPORT_POSTS)
                        .ignoringRequestMatchers(ADJUSTMENT_PROPOSE, ADJUSTMENT_DECIDE, NOTIFICATION_READ))
                .httpBasic(basic -> basic.authenticationEntryPoint(unauthorized))
                .exceptionHandling(errors -> errors
                        .authenticationEntryPoint(unauthorized)
                        .accessDeniedHandler((request, response, exception) ->
                                writeProblem(response, json, HttpStatus.FORBIDDEN,
                                        "ACCESS_DENIED", "Your account does not have access.")))
                .authorizeHttpRequests(auth -> auth
                        .dispatcherTypeMatchers(DispatcherType.ERROR).permitAll()
                        .requestMatchers(CUSTOMER_AUTH_POSTS).permitAll()
                        .requestMatchers(MERCHANT_SIGNUP_POSTS).permitAll()
                        .requestMatchers(TEAM_POSTS).hasAnyRole("MERCHANT_USER", "OPERATOR")
                        .requestMatchers(HttpMethod.GET, TEAM_PATH, "/v1/merchant-auth/workspaces",
                                MERCHANT_PATH + "/developer/sandbox-payments")
                                .hasAnyRole("MERCHANT_USER", "OPERATOR")
                        .requestMatchers(ONBOARDING_POSTS).hasRole("ADMIN")
                        .requestMatchers(RISK_ADMIN_POSTS).hasRole("ADMIN")
                        .requestMatchers(LEDGER_SIMULATION_POST).hasRole("ADMIN")
                        .requestMatchers(WALLET_SIMULATION_POSTS).hasRole("ADMIN")
                        .requestMatchers(PARTNER_SIMULATION_POSTS).hasRole("ADMIN")
                        .requestMatchers(FUNDING_POSTS).hasRole("ADMIN")
                        .requestMatchers(FX_QUOTE_POST).hasRole("ADMIN")
                        .requestMatchers(CROSS_BORDER_POSTS).hasRole("ADMIN")
                        .requestMatchers(MERCHANT_ADMIN_POSTS).hasRole("ADMIN")
                        .requestMatchers(CHECKOUT_CONFIRM_POST).hasRole("ADMIN")
                        .requestMatchers(MERCHANT_INTEGRATION_ADMIN_POSTS).hasRole("ADMIN")
                        .requestMatchers(RECONCILIATION_POST).hasRole("ADMIN")
                        .requestMatchers(SUPPORT_POSTS).hasAnyRole("ADMIN", "OPERATOR")
                        .requestMatchers(ADJUSTMENT_PROPOSE).hasRole("OPERATOR")
                        .requestMatchers(ADJUSTMENT_DECIDE, NOTIFICATION_READ).hasRole("ADMIN")
                        .requestMatchers(HttpMethod.GET, OPERATIONS_ROOT + "/adjustments",
                                OPERATIONS_ROOT + "/adjustments/{adjustmentId}", OPERATIONS_ROOT + "/receipts/{journalId}",
                                OPERATIONS_ROOT + "/customers/{customerId}/notifications")
                                .hasAnyRole("ADMIN", "OPERATOR")
                        .requestMatchers(HttpMethod.GET, SUPPORT_ROOT + "/cases", SUPPORT_ROOT + "/cases/{caseId}",
                                SUPPORT_ROOT + "/cases/{caseId}/events", SUPPORT_ROOT + "/traces")
                                .hasAnyRole("ADMIN", "OPERATOR")
                        .requestMatchers(HttpMethod.GET, RECONCILIATION_RUNS, RECONCILIATION_RUNS + "/{runId}",
                                RECONCILIATION_RUNS + "/{runId}/items").hasRole("ADMIN")
                        .requestMatchers(MERCHANT_INTEGRATION_POSTS).hasAnyRole("OPERATOR", "MERCHANT_USER")
                        .requestMatchers(HttpMethod.GET, MERCHANT_PATH + "/settlements",
                                MERCHANT_PATH + "/developer/credentials", MERCHANT_PATH + "/webhooks/events",
                                MERCHANT_PATH + "/webhooks/signing-secret").hasAnyRole("OPERATOR", "MERCHANT_USER")
                        .requestMatchers(HttpMethod.GET, MERCHANT_PATH + "/developer/live-access")
                                .hasAnyRole("ADMIN", "OPERATOR", "MERCHANT_USER")
                        .requestMatchers(SANDBOX_POST).permitAll()
                        .requestMatchers(HttpMethod.GET, SANDBOX_REQUESTS + "/{token}").permitAll()
                        .requestMatchers(CHECKOUT_MERCHANT_POSTS).hasAnyRole("OPERATOR", "MERCHANT_USER")
                        .requestMatchers(HttpMethod.GET, MERCHANT_PATH + "/payments", MERCHANT_PATH + "/payments/{paymentId}")
                                .hasAnyRole("OPERATOR", "MERCHANT_USER")
                        .requestMatchers(MERCHANT_DASHBOARD_POSTS).hasAnyRole("OPERATOR", "MERCHANT_USER")
                        .requestMatchers(HttpMethod.GET, MERCHANT_PATH + "/overview", MERCHANT_PATH + "/fx-rates",
                                MERCHANT_PATH + "/notifications", MERCHANT_PATH + "/support/tickets",
                                MERCHANT_PATH + "/support/tickets/{ticketId}").hasAnyRole("OPERATOR", "MERCHANT_USER")
                        .requestMatchers(HttpMethod.GET, "/v1/pay/{token}").permitAll()
                        .requestMatchers(MERCHANT_OWNER_POSTS).hasAnyRole("OPERATOR", "MERCHANT_USER")
                        .requestMatchers(HttpMethod.GET, MERCHANT_PATH + "/kyb/evidence",
                                MERCHANT_PATH + "/payout/changes/{changeId}/evidence").hasRole("ADMIN")
                        .requestMatchers(HttpMethod.GET, MERCHANT_PATH, MERCHANT_PATH + "/branches",
                                MERCHANT_PATH + "/staff", MERCHANT_PATH + "/payout",
                                MERCHANT_PATH + "/payout/history").hasAnyRole("ADMIN", "OPERATOR", "MERCHANT_USER")
                        .requestMatchers(HttpMethod.GET, CROSS_BORDER_PATH + "/{transferId}").hasRole("ADMIN")
                        .requestMatchers(HttpMethod.GET, FX_QUOTE_PATH + "/{quoteId}",
                                FX_QUOTE_PATH + "/{quoteId}/validate").hasRole("ADMIN")
                        .requestMatchers(HttpMethod.GET, FUNDING_PATH + "/{fundingId}", DOMESTIC_PATH + "/{transferId}")
                                .hasRole("ADMIN")
                        .requestMatchers(HttpMethod.GET, PARTNER_SIMULATION_PATH + "/{partner}/{reference}")
                                .hasRole("ADMIN")
                        .requestMatchers(HttpMethod.GET, WALLET_PATH + "/balance", WALLET_PATH + "/pockets",
                                WALLET_PATH + "/history").hasRole("ADMIN")
                        .requestMatchers(HttpMethod.GET, "/v1/admin/ledger/journals/{journalId}").hasRole("ADMIN")
                        .requestMatchers(RISK_REVIEWER_POSTS).hasAnyRole("ADMIN", "OPERATOR")
                        .requestMatchers(HttpMethod.GET, CUSTOMER_RISK_PATH + "/reviews")
                                .hasAnyRole("ADMIN", "OPERATOR")
                        .requestMatchers(HttpMethod.GET, ONBOARDING_PATH).hasRole("ADMIN")
                        .requestMatchers(HttpMethod.GET, "/actuator/health",
                                "/openapi/wanafpay-v1.yaml", "/v1/markets",
                                "/v1/markets/{countryCode}").permitAll()
                        .requestMatchers(HttpMethod.GET, "/v1/auth/me").authenticated()
                        .requestMatchers(HttpMethod.GET, "/v1/admin/audit-events").hasRole("ADMIN")
                        .requestMatchers(HttpMethod.GET, "/swagger-ui.html", "/swagger-ui/**",
                                "/v3/api-docs/swagger-config").hasRole("ADMIN")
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
