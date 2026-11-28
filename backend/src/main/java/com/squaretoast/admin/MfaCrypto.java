package com.squaretoast.admin;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.UUID;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Slice B1b: seals TOTP secrets with AES-256-GCM (random 96-bit nonce, stored as nonce || ciphertext+tag). The
 * associated data names the owner, so a sealed secret copied onto another user or invite fails to open.
 */
@Component
class MfaCrypto {

    /** No key configured: MFA routes answer 503. */
    static final class Unavailable extends RuntimeException {
        Unavailable() {
            super("squaretoast.mfa.key is not set");
        }
    }

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final int NONCE = 12;

    private final @Nullable SecretKeySpec key;
    private final String keyId;

    MfaCrypto(@Value("${squaretoast.mfa.key:}") String base64Key, @Value("${squaretoast.mfa.key-id:k1}") String keyId,
              @Value("${squaretoast.mfa.require-key:false}") boolean requireKey) {
        this.keyId = keyId;
        if (base64Key.isBlank()) {
            if (requireKey) {
                throw new IllegalStateException("squaretoast.mfa.key is required");
            }
            this.key = null;
            return;
        }
        byte[] raw = Base64.getDecoder().decode(base64Key.strip());
        if (raw.length != 32) {
            throw new IllegalStateException("squaretoast.mfa.key must be 32 bytes (AES-256)");
        }
        this.key = new SecretKeySpec(raw, "AES");
    }

    static byte[] forUser(UUID userId) {
        return ("user:" + userId).getBytes(StandardCharsets.UTF_8);
    }

    static byte[] forInvite(byte[] tokenHash) {
        return ByteBuffer.allocate(7 + tokenHash.length).put("invite:".getBytes(StandardCharsets.US_ASCII)).put(tokenHash).array();
    }

    boolean available() {
        return key != null;
    }

    String keyId() {
        return keyId;
    }

    byte[] seal(byte[] plain, byte[] aad) {
        try {
            byte[] nonce = new byte[NONCE];
            RANDOM.nextBytes(nonce);
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, requireKey(), new GCMParameterSpec(128, nonce));
            c.updateAAD(aad);
            byte[] ct = c.doFinal(plain);
            return ByteBuffer.allocate(NONCE + ct.length).put(nonce).put(ct).array();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    byte[] open(byte[] sealed, byte[] aad) {
        if (sealed.length <= NONCE) {
            throw new IllegalStateException("sealed secret too short");
        }
        try {
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE, requireKey(), new GCMParameterSpec(128, Arrays.copyOf(sealed, NONCE)));
            c.updateAAD(aad);
            return c.doFinal(sealed, NONCE, sealed.length - NONCE);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("sealed secret does not open", e);
        }
    }

    private SecretKeySpec requireKey() {
        SecretKeySpec k = key;
        if (k == null) {
            throw new Unavailable();
        }
        return k;
    }
}
