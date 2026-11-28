package com.squaretoast.admin;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Slice B1b: the code step of login, re-enrolling, recovery codes and an owner's MFA reset. Every code check takes
 * the same per-email lock and failure count as the password ({@link LoginGuard}), and a code's 30 s step is spent
 * atomically, so one code works once.
 */
@Service
class MfaService {

    /** Code tries per pending session. */
    static final int MAX_TRIES = 5;

    sealed interface Result {}

    record Ok(UUID userId, UUID merchantId, String token, String csrf) implements Result {}

    record Codes(List<String> recoveryCodes) implements Result {}

    record Enrolling(String secret, String otpauthUri) implements Result {}

    record Refused() implements Result {}

    record Limited(int retryAfterSeconds) implements Result {}

    record NotPending() implements Result {}

    record NothingToConfirm() implements Result {}

    @SuppressWarnings("ArrayRecordComponent") // private row holder, never compared or hashed
    private record UserMfa(UUID id, UUID merchantId, String email, byte @Nullable [] secretEnc, @Nullable String keyId,
                           byte @Nullable [] pendingEnc) {}

    private final JdbcClient db;
    private final MfaCrypto crypto;
    private final LoginGuard guard;
    private final AdminSessions sessions;
    private final AuditLog audit;
    private final AdminAccess access;
    private final OwnerInvites invites;

    MfaService(JdbcClient db, MfaCrypto crypto, LoginGuard guard, AdminSessions sessions, AuditLog audit,
               AdminAccess access, OwnerInvites invites) {
        this.access = access;
        this.invites = invites;
        this.db = db;
        this.crypto = crypto;
        this.guard = guard;
        this.sessions = sessions;
        this.audit = audit;
    }

    /** The code step: a pending session plus a right code (or an unused recovery code) becomes a new full session. */
    @Transactional
    Result verify(AdminPrincipal p, @Nullable String code, @Nullable String recoveryCode, String ip) {
        if (!p.pending()) {
            return new NotPending();
        }
        UserMfa u = load(p.userId());
        String key = LoginGuard.key(u.email());
        Optional<Result> busy = busy(key, ip);
        if (busy.isPresent()) {
            return busy.get();
        }
        boolean live = db.sql("""
                select count(*) from admin_session where token_hash = decode(?, 'hex') and pending and revoked_at is null""")
                .params(p.sessionKey()).query(Long.class).single() == 1;
        if (!live) {
            return new Refused();
        }
        Optional<String> factor = prove(u, code, recoveryCode);
        if (factor.isEmpty()) {
            fail(u, key, ip);
            db.sql("""
                    update admin_session set mfa_failures = mfa_failures + 1,
                           revoked_at = case when mfa_failures + 1 >= ? then now() end
                    where token_hash = decode(?, 'hex')""")
                    .params(MAX_TRIES, p.sessionKey()).update();
            return new Refused();
        }
        db.sql("update admin_session set revoked_at = now() where token_hash = decode(?, 'hex')").params(p.sessionKey()).update();
        guard.succeeded(key, ip);
        AdminSessions.Issued s = sessions.issue(u.id(), false);
        audit.record(new AuditLog.Entry(u.merchantId(), null, AuditLog.Actor.user(u.id()), null, "ADMIN_LOGIN", "app_user",
                u.id(), null, Map.of("ip", ip, "factor", factor.get())));
        if (factor.get().equals("recovery")) {
            audit.record(new AuditLog.Entry(u.merchantId(), null, AuditLog.Actor.user(u.id()), null, "MFA_RECOVERY_USED",
                    "app_user", u.id(), null, null));
        }
        return new Ok(u.id(), u.merchantId(), s.token(), s.csrf());
    }

    /** Re-enroll, step 1: prove the current factor, get a new secret. Nothing changes until it is confirmed. */
    @Transactional
    Result startEnroll(AdminPrincipal p, @Nullable String code, @Nullable String recoveryCode, String ip) {
        UserMfa u = load(p.userId());
        String key = LoginGuard.key(u.email());
        Optional<Result> busy = busy(key, ip);
        if (busy.isPresent()) {
            return busy.get();
        }
        if (code == null && recoveryCode == null) {
            return new Refused();
        }
        if (prove(u, code, recoveryCode).isEmpty()) {
            fail(u, key, ip);
            return new Refused();
        }
        byte[] secret = Totp.newSecret();
        // prove() opened the current secret, so it is under the current key id: both secrets share mfa_key_id.
        db.sql("update app_user set mfa_pending_enc = ? where id = ? and mfa_key_id = ?")
                .params(crypto.seal(secret, MfaCrypto.forUser(u.id())), u.id(), crypto.keyId()).update();
        return new Enrolling(Totp.base32(secret), Totp.uri(u.email(), secret));
    }

    /** Re-enroll, step 2: a code from the new secret swaps it in, ends the user's other sessions, renews recovery codes. */
    @Transactional
    Result confirmEnroll(AdminPrincipal p, @Nullable String code, String ip) {
        UserMfa u = load(p.userId());
        String key = LoginGuard.key(u.email());
        Optional<Result> busy = busy(key, ip);
        if (busy.isPresent()) {
            return busy.get();
        }
        byte[] pendingEnc = u.pendingEnc();
        if (pendingEnc == null) {
            return new NothingToConfirm();
        }
        byte[] secret = open(pendingEnc, u.keyId(), u.id());
        OptionalLong step = code == null ? OptionalLong.empty() : Totp.matchingStep(secret, code, Instant.now().getEpochSecond());
        if (step.isEmpty() || !claimStep(u.id(), step.getAsLong())) {
            fail(u, key, ip);
            return new Refused();
        }
        db.sql("""
                update app_user set mfa_secret_enc = mfa_pending_enc, mfa_pending_enc = null, mfa_enabled_at = now()
                where id = ?""").params(u.id()).update();
        db.sql("update admin_session set revoked_at = now() where user_id = ? and token_hash <> decode(?, 'hex') and revoked_at is null")
                .params(u.id(), p.sessionKey()).update();
        List<String> codes = RecoveryCodes.replace(db, u.id());
        audit.record(new AuditLog.Entry(u.merchantId(), null, AuditLog.Actor.user(u.id()), null, "MFA_ENABLED", "app_user",
                u.id(), null, null));
        return new Codes(codes);
    }

    /** A new set of recovery codes replaces the old one; needs a current code or a recovery code. */
    @Transactional
    Result renewRecoveryCodes(AdminPrincipal p, @Nullable String code, @Nullable String recoveryCode, String ip) {
        UserMfa u = load(p.userId());
        String key = LoginGuard.key(u.email());
        Optional<Result> busy = busy(key, ip);
        if (busy.isPresent()) {
            return busy.get();
        }
        if (code == null && recoveryCode == null) {
            return new Refused();
        }
        if (prove(u, code, recoveryCode).isEmpty()) {
            fail(u, key, ip);
            return new Refused();
        }
        List<String> codes = RecoveryCodes.replace(db, u.id());
        // Every MFA change ends the user's other sessions (someone may have renewed because codes leaked).
        db.sql("update admin_session set revoked_at = now() where user_id = ? and token_hash <> decode(?, 'hex') and revoked_at is null")
                .params(u.id(), p.sessionKey()).update();
        audit.record(new AuditLog.Entry(u.merchantId(), null, AuditLog.Actor.user(u.id()), null, "MFA_RECOVERY_RENEWED",
                "app_user", u.id(), null, null));
        return new Codes(codes);
    }

    /** Lost phone: an owner clears another user's MFA and gets a one-time link for them to enroll again. */
    @Transactional
    String reset(AdminPrincipal owner, UUID targetId) {
        Optional<UserMfa> target = db.sql("""
                select id, merchant_id, email, mfa_secret_enc, mfa_key_id, mfa_pending_enc from app_user
                where id = ? and merchant_id = ? for update""")
                .params(targetId, owner.merchantId()).query(MfaService::row).optional();
        if (target.isEmpty()) {
            throw AdminDenied.notFound();
        }
        if (!access.isOwner(owner)) {
            throw AdminDenied.forbidden();
        }
        if (targetId.equals(owner.userId())) {
            throw AdminDenied.conflict(); // your own: re-enroll with a current code instead
        }
        db.sql("""
                update app_user set mfa_secret_enc = null, mfa_key_id = null, mfa_enabled_at = null, mfa_last_step = null,
                       mfa_pending_enc = null where id = ?""").params(targetId).update();
        db.sql("delete from mfa_recovery_code where user_id = ?").params(targetId).update();
        db.sql("update admin_session set revoked_at = now() where user_id = ? and revoked_at is null").params(targetId).update();
        OwnerInvites.Invite invite = invites.inviteEnroll(owner.merchantId(), targetId, target.get().email(), owner.userId());
        audit.record(new AuditLog.Entry(owner.merchantId(), null, AuditLog.Actor.user(owner.userId()), null, "MFA_RESET",
                "app_user", targetId, null, Map.of("userId", targetId)));
        return invite.link();
    }

    private Optional<Result> busy(String key, String ip) {
        if (!guard.tryLock(key)) {
            return Optional.of(new Limited(1));
        }
        int wait = guard.retryAfter(key, ip);
        return wait > 0 ? Optional.of(new Limited(wait)) : Optional.empty();
    }

    private void fail(UserMfa u, String key, String ip) {
        guard.codeFailed(key, ip);
        audit.record(new AuditLog.Entry(u.merchantId(), null, AuditLog.Actor.user(u.id()), null, "MFA_FAILED", "app_user",
                u.id(), null, Map.of("ip", ip)));
    }

    /** "totp" or "recovery" when a factor checks out (and is spent), else empty. A code wins over a recovery code. */
    private Optional<String> prove(UserMfa u, @Nullable String code, @Nullable String recoveryCode) {
        byte[] enc = u.secretEnc();
        if (enc == null) {
            return Optional.empty(); // not enrolled: only a setup link can fix that
        }
        if (code != null) {
            OptionalLong step = Totp.matchingStep(open(enc, u.keyId(), u.id()), code, Instant.now().getEpochSecond());
            return step.isPresent() && claimStep(u.id(), step.getAsLong()) ? Optional.of("totp") : Optional.empty();
        }
        if (recoveryCode != null && RecoveryCodes.use(db, u.id(), recoveryCode)) {
            return Optional.of("recovery");
        }
        return Optional.empty();
    }

    /** Spends a step: 0 rows means this step (or a later one) was already used. */
    private boolean claimStep(UUID userId, long step) {
        return db.sql("update app_user set mfa_last_step = ? where id = ? and coalesce(mfa_last_step, -1) < ?")
                .params(step, userId, step).update() == 1;
    }

    private byte[] open(byte[] sealed, @Nullable String keyId, UUID userId) {
        if (!crypto.available() || !crypto.keyId().equals(keyId)) {
            throw new MfaCrypto.Unavailable();
        }
        return crypto.open(sealed, MfaCrypto.forUser(userId));
    }

    private UserMfa load(UUID userId) {
        return db.sql("select id, merchant_id, email, mfa_secret_enc, mfa_key_id, mfa_pending_enc from app_user where id = ?")
                .params(userId).query(MfaService::row).single();
    }

    private static UserMfa row(java.sql.ResultSet rs, int n) throws java.sql.SQLException {
        return new UserMfa(rs.getObject("id", UUID.class), rs.getObject("merchant_id", UUID.class), rs.getString("email"),
                rs.getBytes("mfa_secret_enc"), rs.getString("mfa_key_id"), rs.getBytes("mfa_pending_enc"));
    }
}
