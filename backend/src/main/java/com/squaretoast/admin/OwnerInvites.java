package com.squaretoast.admin;

import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Slice B1c: one-time setup links. There is no public sign-up: the first owner of a merchant comes from an OWNER
 * invite (made by the bootstrap command), and a user whose MFA an owner reset gets an ENROLL invite. The link
 * carries the token in the URL fragment, so it never reaches Referer headers or proxy logs; only its hash is
 * stored. It works once, for 24 hours, and 5 wrong codes kill it. Password and MFA are set in one transaction.
 */
@Service
class OwnerInvites {

    static final int MAX_TRIES = 5;
    static final int MIN_PASSWORD = 12;
    private static final int MAX_PASSWORD = 1024;
    private static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9_-]{43}");
    private static final Pattern EMAIL = Pattern.compile("^[^@\\s]+@[^@\\s]+$");

    record Invite(String token, String link) {}

    record Started(String email, String kind, String secret, String otpauthUri) {}

    sealed interface Finish {}

    record Finished(List<String> recoveryCodes) implements Finish {}

    /** Unknown, used, expired or worn-out link: all look the same. */
    record Gone() implements Finish {}

    record BadInput() implements Finish {}

    record WrongProof() implements Finish {}

    record Conflict() implements Finish {}

    @SuppressWarnings("ArrayRecordComponent") // private row holder, never compared or hashed
    private record Row(byte[] tokenHash, String kind, UUID merchantId, String email, @Nullable UUID userId,
                       byte @Nullable [] secretEnc, @Nullable String keyId) {}

    private final JdbcClient db;
    private final MfaCrypto crypto;
    private final AuditLog audit;
    private final String baseUrl;

    OwnerInvites(JdbcClient db, MfaCrypto crypto, AuditLog audit, @Value("${squaretoast.admin.base-url:}") String baseUrl) {
        this.db = db;
        this.crypto = crypto;
        this.audit = audit;
        this.baseUrl = baseUrl;
    }

    /** The first owner of a merchant. Refuses an email already in use or a merchant that has an owner. */
    @Transactional
    Invite inviteOwner(UUID merchantId, String email) {
        String e = email.strip();
        if (e.length() > 254 || !EMAIL.matcher(e).matches()) {
            throw new IllegalArgumentException("not an email address");
        }
        if (db.sql("select id from merchant where id = ? for update").params(merchantId).query(UUID.class).optional().isEmpty()) {
            throw new IllegalArgumentException("no such merchant");
        }
        if (emailTaken(e)) {
            throw new IllegalArgumentException("email already has an account");
        }
        if (hasOwner(merchantId)) {
            throw new IllegalArgumentException("merchant already has an owner");
        }
        // A new owner link replaces any earlier unused one for this merchant.
        db.sql("""
                update admin_invite set expires_at = now()
                where merchant_id = ? and kind = 'OWNER' and used_at is null and expires_at > now()""")
                .params(merchantId).update();
        Invite i = insert("OWNER", merchantId, e, null, null);
        audit.record(new AuditLog.Entry(merchantId, null, null, null, "OWNER_INVITED", "merchant", merchantId, null,
                Map.of("email", e)));
        return i;
    }

    /** After an MFA reset; earlier unused links for the same user stop working. */
    Invite inviteEnroll(UUID merchantId, UUID userId, String email, UUID by) {
        db.sql("update admin_invite set expires_at = now() where user_id = ? and used_at is null and expires_at > now()")
                .params(userId).update();
        return insert("ENROLL", merchantId, email, userId, by);
    }

    /** Opens a link: makes the secret to scan. Calling it again (a page reload) makes a new one. */
    @Transactional
    Optional<Started> start(@Nullable String token) {
        if (!crypto.available()) {
            throw new MfaCrypto.Unavailable();
        }
        Optional<Row> live = live(token);
        if (live.isEmpty()) {
            return Optional.empty();
        }
        Row r = live.get();
        byte[] secret = Totp.newSecret();
        db.sql("update admin_invite set secret_enc = ?, key_id = ? where token_hash = ?")
                .params(crypto.seal(secret, MfaCrypto.forInvite(r.tokenHash())), crypto.keyId(), r.tokenHash()).update();
        return Optional.of(new Started(r.email(), r.kind(), Totp.base32(secret), Totp.uri(r.email(), secret)));
    }

    @Transactional
    Finish finish(@Nullable String token, @Nullable String password, @Nullable String displayName, @Nullable String code) {
        Optional<Row> live = live(token);
        if (live.isEmpty()) {
            return new Gone();
        }
        Row r = live.get();
        byte[] secretEnc = r.secretEnc();
        if (secretEnc == null) {
            return new Conflict(); // start first
        }
        if (password == null || password.length() > MAX_PASSWORD) {
            return new BadInput();
        }
        boolean owner = r.kind().equals("OWNER");
        String name = displayName == null || displayName.isBlank() ? r.email().substring(0, r.email().indexOf('@')) : displayName.strip();
        if (owner && (password.length() < MIN_PASSWORD || name.length() > 100)) {
            return new BadInput();
        }
        UUID enrollUser = r.userId();
        if (!owner && (enrollUser == null || !passwordMatches(enrollUser, password))) {
            return wrong(r);
        }
        if (!crypto.available() || !crypto.keyId().equals(r.keyId())) {
            throw new MfaCrypto.Unavailable();
        }
        byte[] secret = crypto.open(secretEnc, MfaCrypto.forInvite(r.tokenHash()));
        OptionalLong step = code == null ? OptionalLong.empty() : Totp.matchingStep(secret, code, Instant.now().getEpochSecond());
        if (step.isEmpty()) {
            return wrong(r);
        }

        UUID userId;
        if (owner) {
            // Serialise with any other live OWNER link for this merchant, so two cannot both make an owner.
            db.sql("select id from merchant where id = ? for update").params(r.merchantId()).query(UUID.class).single();
            if (emailTaken(r.email()) || hasOwner(r.merchantId())) {
                return new Conflict();
            }
            userId = UUID.randomUUID();
            db.sql("""
                    insert into app_user(id, merchant_id, email, display_name, password_hash, mfa_secret_enc, mfa_key_id,
                                         mfa_enabled_at, mfa_last_step)
                    values (?, ?, ?, ?, ?, ?, ?, now(), ?)""")
                    .params(userId, r.merchantId(), r.email(), name, Passwords.hash(password),
                            crypto.seal(secret, MfaCrypto.forUser(userId)), crypto.keyId(), step.getAsLong()).update();
            int granted = db.sql("""
                    insert into role_grant(id, user_id, role_id, scope_kind, scope_id)
                    select ?, ?, r.id, 'MERCHANT', ? from role r where r.system_key = 'OWNER' and r.merchant_id is null""")
                    .params(UUID.randomUUID(), userId, r.merchantId()).update();
            if (granted != 1) {
                throw new IllegalStateException("system OWNER role missing"); // rolls back: no owner without the grant
            }
            audit.record(new AuditLog.Entry(r.merchantId(), null, AuditLog.Actor.user(userId), null, "OWNER_CREATED", "app_user",
                    userId, null, Map.of("email", r.email())));
        } else {
            userId = java.util.Objects.requireNonNull(enrollUser);
            db.sql("""
                    update app_user set mfa_secret_enc = ?, mfa_key_id = ?, mfa_enabled_at = now(), mfa_pending_enc = null,
                           mfa_last_step = ? where id = ?""")
                    .params(crypto.seal(secret, MfaCrypto.forUser(userId)), crypto.keyId(), step.getAsLong(), userId).update();
            db.sql("update admin_session set revoked_at = now() where user_id = ? and revoked_at is null").params(userId).update();
            audit.record(new AuditLog.Entry(r.merchantId(), null, AuditLog.Actor.user(userId), null, "MFA_ENABLED", "app_user",
                    userId, null, null));
        }
        List<String> codes = RecoveryCodes.replace(db, userId);
        db.sql("update admin_invite set used_at = now() where token_hash = ?").params(r.tokenHash()).update();
        return new Finished(codes);
    }

    private Finish wrong(Row r) {
        db.sql("update admin_invite set failures = failures + 1 where token_hash = ?").params(r.tokenHash()).update();
        return new WrongProof();
    }

    private boolean passwordMatches(UUID userId, String password) {
        Optional<String> hash = db.sql("select password_hash from app_user where id = ? and disabled_at is null")
                .params(userId).query(String.class).optional();
        if (hash.isEmpty()) {
            Passwords.dummyCheck(password);
            return false;
        }
        return Passwords.matches(password, hash.get());
    }

    private Invite insert(String kind, UUID merchantId, String email, @Nullable UUID userId, @Nullable UUID by) {
        String token = Secrets.newToken();
        db.sql("""
                insert into admin_invite(token_hash, kind, merchant_id, email, user_id, created_by, expires_at)
                values (?, ?, ?, ?, ?, ?, now() + interval '24 hours')""")
                .params(Arrays.asList(Secrets.sha256(token), kind, merchantId, email, userId, by)).update();
        return new Invite(token, baseUrl + "/admin/setup#t=" + token);
    }

    private Optional<Row> live(@Nullable String token) {
        if (token == null || !TOKEN.matcher(token).matches()) {
            return Optional.empty();
        }
        return db.sql("""
                select token_hash, kind, merchant_id, email, user_id, secret_enc, key_id from admin_invite
                where token_hash = ? and used_at is null and expires_at > now() and failures < ? for update""")
                .params(Secrets.sha256(token), MAX_TRIES)
                .query((rs, n) -> new Row(rs.getBytes("token_hash"), rs.getString("kind"), rs.getObject("merchant_id", UUID.class),
                        rs.getString("email"), rs.getObject("user_id", UUID.class), rs.getBytes("secret_enc"), rs.getString("key_id")))
                .optional();
    }

    private boolean emailTaken(String email) {
        return db.sql("select count(*) from app_user where lower(email) = lower(?)").params(email).query(Long.class).single() > 0;
    }

    private boolean hasOwner(UUID merchantId) {
        return db.sql("""
                select count(*) from role_grant g join role r on r.id = g.role_id
                where r.system_key = 'OWNER' and g.scope_kind = 'MERCHANT' and g.scope_id = ?""")
                .params(merchantId).query(Long.class).single() > 0;
    }
}
