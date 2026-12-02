package com.wanafpay.backend.developer;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.HexFormat;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

final class WebhookSignatures {

    private WebhookSignatures() {}

    static String sign(byte[] secret, long unixSeconds, String rawPayload) {
        return HexFormat.of().formatHex(hmac(secret, unixSeconds + "." + rawPayload));
    }

    static byte[] hmac(byte[] secret, String value) {
        try {
            Mac algorithm = Mac.getInstance("HmacSHA256");
            algorithm.init(new SecretKeySpec(secret, "HmacSHA256"));
            return algorithm.doFinal(value.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException exception) {
            throw new IllegalStateException("HMAC-SHA256 unavailable", exception);
        }
    }
}
