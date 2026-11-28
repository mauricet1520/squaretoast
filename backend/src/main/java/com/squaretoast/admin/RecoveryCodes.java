package com.squaretoast.admin;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Slice B1b: 10 one-time codes of 80 random bits ({@code XXXX-XXXX-XXXX-XXXX}, Base32), shown once. Stored as
 * SHA-256 of the canonical form: with 80 bits a fast hash is enough, and a guess costs us one hash, not Argon2.
 */
final class RecoveryCodes {

    static final int COUNT = 10;
    private static final SecureRandom RANDOM = new SecureRandom();

    private RecoveryCodes() {}

    /** Replaces the user's whole set and returns the new codes. */
    static List<String> replace(JdbcClient db, UUID userId) {
        db.sql("delete from mfa_recovery_code where user_id = ?").params(userId).update();
        List<String> codes = new ArrayList<>();
        while (codes.size() < COUNT) {
            byte[] b = new byte[10];
            RANDOM.nextBytes(b);
            String c = canonical(Totp.base32(b));
            if (c != null && !codes.contains(c)) {
                codes.add(c);
                db.sql("insert into mfa_recovery_code(user_id, code_hash) values (?, ?)").params(userId, Secrets.sha256(c)).update();
            }
        }
        return codes;
    }

    /** Spends one code; true only for an unused code of this user. Atomic, so a code works once. */
    static boolean use(JdbcClient db, UUID userId, String presented) {
        String c = canonical(presented);
        if (c == null) {
            return false;
        }
        return db.sql("update mfa_recovery_code set used_at = now() where user_id = ? and code_hash = ? and used_at is null")
                .params(userId, Secrets.sha256(c)).update() == 1;
    }

    /** Upper case, dashes and spaces ignored, then re-dashed in fours; null if it cannot be a code. */
    static @Nullable String canonical(String presented) {
        if (presented.length() > 64) {
            return null;
        }
        String s = presented.toUpperCase(Locale.ROOT).replaceAll("[\\s-]", "");
        if (!s.matches("[A-Z2-7]{16}")) {
            return null;
        }
        return s.substring(0, 4) + "-" + s.substring(4, 8) + "-" + s.substring(8, 12) + "-" + s.substring(12);
    }
}
