package com.squaretoast.admin;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.OptionalLong;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** Slice B1b: TOTP (RFC 6238: HMAC-SHA1, 30 s, 6 digits) over HOTP (RFC 4226), with 160-bit secrets. */
final class Totp {

    static final int PERIOD_SECONDS = 30;
    static final int DIGITS = 6;
    private static final String BASE32 = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final int[] POW10 = {1, 10, 100, 1_000, 10_000, 100_000, 1_000_000, 10_000_000, 100_000_000};

    private Totp() {}

    static byte[] newSecret() {
        byte[] s = new byte[20];
        RANDOM.nextBytes(s);
        return s;
    }

    static long step(long epochSeconds) {
        return Math.floorDiv(epochSeconds, PERIOD_SECONDS);
    }

    static String hotp(byte[] secret, long counter, int digits) {
        try {
            Mac mac = Mac.getInstance("HmacSHA1");
            mac.init(new SecretKeySpec(secret, "HmacSHA1"));
            byte[] h = mac.doFinal(java.nio.ByteBuffer.allocate(8).putLong(counter).array());
            int off = h[h.length - 1] & 0x0f;
            int bin = ((h[off] & 0x7f) << 24) | ((h[off + 1] & 0xff) << 16) | ((h[off + 2] & 0xff) << 8) | (h[off + 3] & 0xff);
            String s = Integer.toString(bin % POW10[digits]);
            return "0".repeat(digits - s.length()) + s;
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    static String code(byte[] secret, long step) {
        return hotp(secret, step, DIGITS);
    }

    /** The step a presented code belongs to: the current one or one back (clock drift), never a future one. */
    static OptionalLong matchingStep(byte[] secret, String presented, long epochSeconds) {
        if (presented.length() != DIGITS || !presented.chars().allMatch(c -> c >= '0' && c <= '9')) {
            return OptionalLong.empty();
        }
        long now = step(epochSeconds);
        byte[] p = presented.getBytes(StandardCharsets.US_ASCII);
        // Check both steps every time, in constant time, so timing does not hint which one was near.
        boolean current = MessageDigest.isEqual(p, code(secret, now).getBytes(StandardCharsets.US_ASCII));
        boolean previous = MessageDigest.isEqual(p, code(secret, now - 1).getBytes(StandardCharsets.US_ASCII));
        return current ? OptionalLong.of(now) : previous ? OptionalLong.of(now - 1) : OptionalLong.empty();
    }

    /** RFC 4648 Base32, unpadded, as authenticator apps expect. */
    static String base32(byte[] data) {
        StringBuilder out = new StringBuilder();
        int buffer = 0;
        int bits = 0;
        for (byte b : data) {
            buffer = (buffer << 8) | (b & 0xff);
            bits += 8;
            while (bits >= 5) {
                out.append(BASE32.charAt((buffer >> (bits - 5)) & 31));
                bits -= 5;
            }
        }
        if (bits > 0) {
            out.append(BASE32.charAt((buffer << (5 - bits)) & 31));
        }
        return out.toString();
    }

    static String uri(String email, byte[] secret) {
        String label = URLEncoder.encode(email, StandardCharsets.UTF_8).replace("+", "%20");
        return "otpauth://totp/SquareToast:" + label + "?secret=" + base32(secret)
                + "&issuer=SquareToast&algorithm=SHA1&digits=" + DIGITS + "&period=" + PERIOD_SECONDS;
    }
}
