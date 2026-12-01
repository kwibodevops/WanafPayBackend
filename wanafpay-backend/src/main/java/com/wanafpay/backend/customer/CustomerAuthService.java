package com.wanafpay.backend.customer;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.Locale;
import java.util.UUID;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.springframework.core.env.Environment;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.ErrorResponseException;

import com.wanafpay.backend.customer.CustomerAuthController.ChallengeResponse;

@Service
public class CustomerAuthService {

    public enum Purpose { REGISTRATION, RECOVERY }

    private static final int OTP_TTL_SECONDS = 300;
    private static final int MAX_ATTEMPTS = 5;
    private static final SecureRandom RANDOM = new SecureRandom();

    private final JdbcClient jdbc;
    private final TransactionTemplate transactions;
    private final BCryptPasswordEncoder encoder;
    private final Environment environment;
    private final CustomerOtpDelivery delivery;

    public CustomerAuthService(JdbcClient jdbc, PlatformTransactionManager transactionManager,
            BCryptPasswordEncoder encoder, Environment environment, CustomerOtpDelivery delivery) {
        this.jdbc = jdbc;
        this.transactions = new TransactionTemplate(transactionManager);
        this.encoder = encoder;
        this.environment = environment;
        this.delivery = delivery;
    }

    public ChallengeResponse register(String phone, String rawCountryCode) {
        validatePhone(phone);
        String countryCode = rawCountryCode == null ? "" : rawCountryCode.toUpperCase(Locale.ROOT);
        if (!countryCode.matches("[A-Z]{2}") || !jdbc.sql("""
                SELECT EXISTS (SELECT 1 FROM markets WHERE country_code = :country)
                """).param("country", countryCode).query(Boolean.class).single()) {
            throw problem(HttpStatus.BAD_REQUEST, "UNSUPPORTED_COUNTRY",
                    "Choose a supported country of residence.");
        }

        byte[] secret = otpSecret();
        DeliveryChallenge challenge = transactions.execute(status -> {
            jdbc.sql("""
                    INSERT INTO customers (id, phone, country_code)
                    VALUES (:id, :phone, :country)
                    ON CONFLICT (phone) DO NOTHING
                    """).param("id", UUID.randomUUID()).param("phone", phone)
                    .param("country", countryCode).update();

            Customer customer = lockCustomer(phone);
            if (customer.verifiedAt() != null) {
                return null;
            }
            DeliveryChallenge issued = issue(customer.id(), Purpose.REGISTRATION, secret);
            if (issued != null && !customer.countryCode().equals(countryCode)) {
                jdbc.sql("UPDATE customers SET country_code = :country WHERE id = :id")
                        .param("country", countryCode).param("id", customer.id()).update();
            }
            return issued;
        });
        return deliver(phone, Purpose.REGISTRATION, challenge);
    }

    public ChallengeResponse recover(String phone) {
        validatePhone(phone);
        byte[] secret = otpSecret();
        DeliveryChallenge challenge = transactions.execute(status -> {
            Customer customer = lockCustomer(phone);
            return customer == null || customer.verifiedAt() == null
                    ? null : issue(customer.id(), Purpose.RECOVERY, secret);
        });
        return deliver(phone, Purpose.RECOVERY, challenge);
    }

    public UUID complete(UUID challengeId, String otp, String pin, Purpose purpose) {
        if (challengeId == null || otp == null || !otp.matches("[0-9]{6}")) {
            throw problem(HttpStatus.BAD_REQUEST, "INVALID_VERIFICATION_INPUT",
                    "Provide the challenge ID and a six-digit code.");
        }
        if (pin == null || !pin.matches("[0-9]{6}")) {
            throw problem(HttpStatus.BAD_REQUEST, "INVALID_PIN", "Choose a six-digit PIN.");
        }
        byte[] secret = otpSecret();

        UUID customerId = transactions.execute(status -> {
            var owner = jdbc.sql("""
                    SELECT customer_id FROM customer_otp_challenges
                    WHERE id = :id AND purpose = :purpose
                    """).param("id", challengeId).param("purpose", purpose.name())
                    .query(UUID.class).optional();
            if (owner.isEmpty()) {
                return null;
            }

            Customer customer = jdbc.sql("""
                    SELECT id, country_code, phone_verified_at FROM customers
                    WHERE id = :id FOR UPDATE
                    """).param("id", owner.get()).query(CustomerAuthService::customer).single();
            if ((customer.verifiedAt() == null) != (purpose == Purpose.REGISTRATION)) {
                return null;
            }

            var active = jdbc.sql("""
                    SELECT code_mac FROM customer_otp_challenges
                    WHERE id = :id AND closed_at IS NULL
                      AND failed_attempts < :max AND expires_at > clock_timestamp()
                    """).param("id", challengeId).param("max", MAX_ATTEMPTS)
                    .query((rs, row) -> rs.getBytes("code_mac")).optional();
            if (active.isEmpty()) {
                return null;
            }

            if (!MessageDigest.isEqual(active.get(), mac(secret, "otp:" + challengeId + ":" + otp))) {
                jdbc.sql("""
                        UPDATE customer_otp_challenges
                        SET failed_attempts = failed_attempts + 1,
                            closed_at = CASE WHEN failed_attempts + 1 >= :max
                                             THEN clock_timestamp() ELSE closed_at END
                        WHERE id = :id
                        """).param("max", MAX_ATTEMPTS).param("id", challengeId).update();
                return null;
            }

            String pinInput = Base64.getEncoder().encodeToString(
                    mac(secret, "pin:" + customer.id() + ":" + pin));
            jdbc.sql("""
                    UPDATE customers
                    SET pin_hash = :pinHash,
                        phone_verified_at = COALESCE(phone_verified_at, clock_timestamp()),
                        pin_changed_at = clock_timestamp()
                    WHERE id = :id
                    """).param("id", customer.id()).param("pinHash", encoder.encode(pinInput)).update();
            jdbc.sql("""
                    UPDATE customer_otp_challenges SET closed_at = clock_timestamp()
                    WHERE id = :id
                    """).param("id", challengeId).update();
            return customer.id();
        });

        if (customerId == null) {
            throw problem(HttpStatus.BAD_REQUEST, "INVALID_OR_EXPIRED_OTP",
                    "The verification code is invalid or unavailable. Request a new code if needed.");
        }
        return customerId;
    }

    private Customer lockCustomer(String phone) {
        return jdbc.sql("""
                SELECT id, country_code, phone_verified_at FROM customers
                WHERE phone = :phone FOR UPDATE
                """).param("phone", phone).query(CustomerAuthService::customer).optional().orElse(null);
    }

    private DeliveryChallenge issue(UUID customerId, Purpose purpose, byte[] secret) {
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        int recent = jdbc.sql("""
                SELECT count(*) FROM customer_otp_challenges
                WHERE customer_id = :customerId AND issued_at > :since
                """).param("customerId", customerId).param("since", now.minusMinutes(1))
                .query(Integer.class).single();
        int daily = jdbc.sql("""
                SELECT count(*) FROM customer_otp_challenges
                WHERE customer_id = :customerId AND issued_at > :since
                """).param("customerId", customerId).param("since", now.minusDays(1))
                .query(Integer.class).single();
        if (recent > 0 || daily >= 10) {
            return null;
        }

        var id = UUID.randomUUID();
        String otp = String.format(Locale.ROOT, "%06d", RANDOM.nextInt(1_000_000));
        jdbc.sql("""
                UPDATE customer_otp_challenges SET closed_at = :now
                WHERE customer_id = :customerId AND purpose = :purpose AND closed_at IS NULL
                """).param("customerId", customerId).param("purpose", purpose.name())
                .param("now", now).update();
        jdbc.sql("""
                INSERT INTO customer_otp_challenges
                    (id, customer_id, purpose, code_mac, issued_at, expires_at)
                VALUES (:id, :customerId, :purpose, :codeMac, :now, :expiresAt)
                """).param("id", id).param("customerId", customerId).param("purpose", purpose.name())
                .param("codeMac", mac(secret, "otp:" + id + ":" + otp))
                .param("now", now).param("expiresAt", now.plusSeconds(OTP_TTL_SECONDS)).update();
        return new DeliveryChallenge(id, otp);
    }

    private ChallengeResponse deliver(String phone, Purpose purpose, DeliveryChallenge challenge) {
        if (challenge == null) {
            return new ChallengeResponse(UUID.randomUUID(), OTP_TTL_SECONDS, null);
        }
        String testOtp = delivery.send(phone, purpose, challenge.id(), challenge.otp());
        return new ChallengeResponse(challenge.id(), OTP_TTL_SECONDS, testOtp);
    }

    private byte[] otpSecret() {
        delivery.requireConfigured();
        String value = environment.getProperty("WANAFPAY_CUSTOMER_AUTH_SECRET", "");
        try {
            byte[] key = Base64.getDecoder().decode(value);
            if (key.length >= 32) {
                return key;
            }
        } catch (IllegalArgumentException ignored) {
            // Use the same public response for missing or malformed configuration.
        }
        throw problem(HttpStatus.SERVICE_UNAVAILABLE, "CUSTOMER_AUTH_UNAVAILABLE",
                "Customer verification is temporarily unavailable.");
    }

    private static byte[] mac(byte[] key, String value) {
        try {
            var hmac = Mac.getInstance("HmacSHA256");
            hmac.init(new SecretKeySpec(key, "HmacSHA256"));
            return hmac.doFinal(value.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException exception) {
            throw new IllegalStateException("Could not initialise customer authentication", exception);
        }
    }

    private static void validatePhone(String phone) {
        if (phone == null || !phone.matches("[+][1-9][0-9]{7,14}")) {
            throw problem(HttpStatus.BAD_REQUEST, "INVALID_PHONE",
                    "Enter the phone number in international format, including the plus sign.");
        }
    }

    static ErrorResponseException problem(HttpStatus status, String code, String detail) {
        var body = ProblemDetail.forStatusAndDetail(status, detail);
        body.setProperty("code", code);
        return new ErrorResponseException(status, body, null);
    }

    private static Customer customer(java.sql.ResultSet rs, int row) throws java.sql.SQLException {
        return new Customer(rs.getObject("id", UUID.class), rs.getString("country_code"),
                rs.getObject("phone_verified_at", OffsetDateTime.class));
    }

    private record Customer(UUID id, String countryCode, OffsetDateTime verifiedAt) {}
    private record DeliveryChallenge(UUID id, String otp) {}
}
