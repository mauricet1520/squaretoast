package com.squaretoast.admin;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Slice B9: POS PINs. The server makes them (6 random digits) and stores only
 * {@code HMAC-SHA256(merchantKey, pin)}, where the merchant key is derived with HKDF-SHA256 from a 32-byte server
 * secret and the merchant id. A million possible PINs fall to any offline guess, so the secret key is the wall; the
 * HMAC also lets the database index PINs for uniqueness and lookup. PINs are never kept, so rotating the key means
 * issuing every PIN again ({@code pin_key_id} records which key made a row).
 */
@Component
public class Pins {

    /** No PIN key configured: PIN routes answer 503. */
    static final class Unavailable extends RuntimeException {
        private static final long serialVersionUID = 1L;

        Unavailable() {
            super("squaretoast.pin.key is not set");
        }
    }

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final String HMAC = "HmacSHA256";

    private final byte @Nullable [] key;
    private final String keyId;

    Pins(@Value("${squaretoast.pin.key:}") String base64Key, @Value("${squaretoast.pin.key-id:k1}") String keyId,
         @Value("${squaretoast.pin.require-key:false}") boolean requireKey) {
        this.keyId = keyId;
        if (base64Key.isBlank()) {
            if (requireKey) {
                throw new IllegalStateException("squaretoast.pin.key is required");
            }
            this.key = null;
            return;
        }
        byte[] raw = Base64.getDecoder().decode(base64Key.strip());
        if (raw.length != 32) {
            throw new IllegalStateException("squaretoast.pin.key must be 32 bytes");
        }
        this.key = raw;
    }

    boolean available() {
        return key != null;
    }

    String keyId() {
        return keyId;
    }

    /** The stored form of {@code pin} in {@code merchant}'s business. */
    byte[] hmac(UUID merchant, String pin) {
        byte[] k = key;
        if (k == null) {
            throw new Unavailable();
        }
        byte[] merchantKey = hkdf(k, ("squaretoast pin v1 merchant:" + merchant).getBytes(StandardCharsets.UTF_8));
        return mac(merchantKey, pin.getBytes(StandardCharsets.US_ASCII));
    }

    /** A fresh PIN: 6 digits from a CSPRNG. */
    static String generate() {
        return "%06d".formatted(RANDOM.nextInt(1_000_000));
    }

    /** RFC 5869 with an all-zero salt and one 32-byte output block. */
    private static byte[] hkdf(byte[] ikm, byte[] info) {
        byte[] prk = mac(new byte[32], ikm);
        byte[] in = new byte[info.length + 1];
        System.arraycopy(info, 0, in, 0, info.length);
        in[info.length] = 1;
        return mac(prk, in);
    }

    private static byte[] mac(byte[] key, byte[] data) {
        try {
            Mac m = Mac.getInstance(HMAC);
            m.init(new SecretKeySpec(key, HMAC));
            return m.doFinal(data);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
