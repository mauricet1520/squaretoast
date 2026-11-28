package com.squaretoast.admin;

import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Slice B1: password login, rate limits and session lifecycle. Every failure looks the same to the caller. Since
 * B1b a right password gives only a pending session; the code step ({@link MfaService}) makes it a full one.
 */
@Service
class AdminSessions {

    private static final int MAX_EMAIL = 254;
    private static final int MAX_PASSWORD = 1024; // Argon2 on megabyte inputs is a cheap way to burn our CPU

    sealed interface Result {}

    record Ok(UUID userId, UUID merchantId, String token, String csrf, boolean mfaEnrolled) implements Result {}

    record Invalid() implements Result {}

    record Limited(int retryAfterSeconds) implements Result {}

    private record UserRow(UUID id, UUID merchantId, String hash, boolean disabled, boolean mfaEnrolled) {}

    /** A new session's secrets: only their hashes are stored. */
    record Issued(String token, String csrf) {}

    private final JdbcClient db;
    private final AuditLog audit;
    private final LoginGuard guard;

    AdminSessions(JdbcClient db, AuditLog audit, LoginGuard guard) {
        this.db = db;
        this.audit = audit;
        this.guard = guard;
    }

    @Transactional
    Result login(@Nullable String email, @Nullable String password, String ip) {
        if (email == null || password == null || email.length() > MAX_EMAIL || password.length() > MAX_PASSWORD) {
            return new Invalid();
        }
        String key = LoginGuard.key(email);
        if (!guard.tryLock(key)) {
            return new Limited(1);
        }
        int wait = guard.retryAfter(key, ip);
        if (wait > 0) {
            return new Limited(wait);
        }

        Optional<UserRow> user = db.sql("""
                select id, merchant_id, password_hash, disabled_at is not null as disabled,
                       mfa_enabled_at is not null as mfa_enrolled
                from app_user where lower(email) = ?""")
                .params(key)
                .query((rs, n) -> new UserRow(rs.getObject("id", UUID.class), rs.getObject("merchant_id", UUID.class),
                        rs.getString("password_hash"), rs.getBoolean("disabled"), rs.getBoolean("mfa_enrolled")))
                .optional();
        boolean ok;
        if (user.isEmpty()) {
            Passwords.dummyCheck(password);
            ok = false;
        } else {
            ok = Passwords.matches(password, user.get().hash()) && !user.get().disabled();
        }
        if (!ok) {
            guard.failed(key, ip);
            // An unknown email has no merchant to file the event under; admin_login_attempt still has it.
            user.ifPresent(u -> audit.record(new AuditLog.Entry(u.merchantId(), null, AuditLog.Actor.user(u.id()), null,
                    "ADMIN_LOGIN_FAILED", "app_user", u.id(), null, Map.of("ip", ip))));
            return new Invalid();
        }
        // The password alone is not a good login: nothing is written to admin_login_attempt until the code passes,
        // so knowing the password never clears earlier code failures.
        UserRow u = user.get();
        Issued s = issue(u.id(), true);
        return new Ok(u.id(), u.merchantId(), s.token(), s.csrf(), u.mfaEnrolled());
    }

    Issued issue(UUID userId, boolean pending) {
        String token = Secrets.newToken();
        String csrf = Secrets.newToken();
        db.sql("insert into admin_session(token_hash, user_id, csrf_hash, pending) values (?, ?, ?, ?)")
                .params(Secrets.sha256(token), userId, Secrets.sha256(csrf), pending).update();
        return new Issued(token, csrf);
    }

    @Transactional
    void logout(AdminPrincipal p) {
        db.sql("update admin_session set revoked_at = now() where token_hash = decode(?, 'hex') and revoked_at is null")
                .params(p.sessionKey()).update();
        audit.record(new AuditLog.Entry(p.merchantId(), null, AuditLog.Actor.user(p.userId()), null, "ADMIN_LOGOUT", "app_user",
                p.userId(), null, null));
    }

    record Me(UUID userId, UUID merchantId, String email, String displayName, boolean pending, boolean mfaEnrolled) {}

    Me me(AdminPrincipal p) {
        return db.sql("select email, display_name, mfa_enabled_at is not null as mfa_enrolled from app_user where id = ?")
                .params(p.userId())
                .query((rs, n) -> new Me(p.userId(), p.merchantId(), rs.getString("email"), rs.getString("display_name"),
                        p.pending(), rs.getBoolean("mfa_enrolled")))
                .single();
    }
}
