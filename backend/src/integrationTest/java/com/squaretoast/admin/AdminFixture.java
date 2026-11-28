package com.squaretoast.admin;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.json.JsonMapper;

/** Seeds merchants and back-office users and speaks the admin API the way a browser would (cookie + CSRF header). */
final class AdminFixture {

    static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Pattern COOKIE = Pattern.compile("st_admin=([^;]*)");

    /** The same test key as {@code src/integrationTest/resources/application.properties}. */
    static final MfaCrypto CRYPTO = new MfaCrypto("AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8=", "it1", false);

    /** {@code mfaSecret} is null for a user who never enrolled. */
    record User(UUID id, UUID merchant, String email, String password, byte @Nullable [] mfaSecret) {}

    record Session(String token, String csrf) {}

    final JdbcClient db;
    private final String baseUrl;
    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();

    AdminFixture(DataSource ds, int port) {
        this.db = JdbcClient.create(ds);
        this.baseUrl = "http://localhost:" + port + "/api/v1";
    }

    UUID merchant() {
        UUID id = UUID.randomUUID();
        db.sql("insert into merchant(id, legal_name) values (?, 'Group Co')").params(id).update();
        return id;
    }

    UUID location(UUID merchant) {
        UUID id = UUID.randomUUID();
        db.sql("insert into location(id, merchant_id, name, state_code, timezone) values (?, ?, 'Main', 'US', 'America/New_York')")
                .params(id, merchant).update();
        return id;
    }

    /** A back-office user with TOTP enrolled, as every user must be (B1b). */
    User user(UUID merchant) {
        User u = userWithoutMfa(merchant);
        byte[] secret = Totp.newSecret();
        db.sql("update app_user set mfa_secret_enc = ?, mfa_key_id = ?, mfa_enabled_at = now() where id = ?")
                .params(CRYPTO.seal(secret, MfaCrypto.forUser(u.id())), CRYPTO.keyId(), u.id()).update();
        return new User(u.id(), merchant, u.email(), u.password(), secret);
    }

    User userWithoutMfa(UUID merchant) {
        UUID id = UUID.randomUUID();
        String email = "u" + id.toString().substring(0, 8) + "@Example.com";
        String password = "correct horse " + id;
        db.sql("insert into app_user(id, merchant_id, email, display_name, password_hash) values (?, ?, ?, 'Pat', ?)")
                .params(id, merchant, email, Passwords.hash(password)).update();
        return new User(id, merchant, email, password, null);
    }

    /** The user's code for the current 30 s step. */
    static String code(byte[] secret) {
        return Totp.code(secret, Totp.step(java.time.Instant.now().getEpochSecond()));
    }

    static String code(User u) {
        return code(java.util.Objects.requireNonNull(u.mfaSecret()));
    }

    /** A 6-digit code that is neither the current nor the previous step's. */
    static String wrongCode(User u) {
        byte[] s = java.util.Objects.requireNonNull(u.mfaSecret());
        long step = Totp.step(java.time.Instant.now().getEpochSecond());
        for (int i = 0; ; i++) {
            String c = "%06d".formatted(i);
            if (!c.equals(Totp.code(s, step)) && !c.equals(Totp.code(s, step - 1)) && !c.equals(Totp.code(s, step + 1))) {
                return c;
            }
        }
    }

    /**
     * Test shortcut: forget which step this user last used, so the same 30 s step can log in again. Production
     * never does this; reuse blocking itself is tested in MfaIT.
     */
    String freshCode(User u) {
        db.sql("update app_user set mfa_last_step = null where id = ?").params(u.id()).update();
        return code(u);
    }

    static byte[] fromBase32(String s) {
        String alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        int buffer = 0;
        int bits = 0;
        for (char ch : s.toCharArray()) {
            buffer = (buffer << 5) | alphabet.indexOf(ch);
            bits += 5;
            if (bits >= 8) {
                out.write((buffer >> (bits - 8)) & 0xff);
                bits -= 8;
            }
        }
        return out.toByteArray();
    }

    /** Grants a system role (OWNER, GROUP_ADMIN, GM, SHIFT_LEAD, STAFF) at a scope, as an operator would. */
    UUID grant(User u, String systemRole, String scopeKind, UUID scopeId) {
        UUID id = UUID.randomUUID();
        db.sql("""
                insert into role_grant(id, user_id, role_id, scope_kind, scope_id)
                select ?, ?, r.id, ?, ? from role r where r.system_key = ? and r.merchant_id is null""")
                .params(id, u.id(), scopeKind, scopeId, systemRole).update();
        return id;
    }

    UUID roleId(String systemRole) {
        return db.sql("select id from role where system_key = ? and merchant_id is null").params(systemRole)
                .query(UUID.class).single();
    }

    UUID group(UUID merchant, UUID... locations) {
        UUID id = UUID.randomUUID();
        // Live names are unique per merchant (V14), so each seeded group gets its own.
        db.sql("insert into location_group(id, merchant_id, name) values (?, ?, ?)").params(id, merchant, "Group " + id).update();
        for (UUID l : locations) {
            db.sql("insert into location_group_member(group_id, location_id) values (?, ?)").params(id, l).update();
        }
        return id;
    }

    static String grantBody(UUID user, UUID role, String scopeKind, UUID scopeId) {
        return JSON.createObjectNode().put("userId", user.toString()).put("roleId", role.toString())
                .put("scopeKind", scopeKind).put("scopeId", scopeId.toString()).toString();
    }

    void disable(User u) {
        db.sql("update app_user set disabled_at = now() where id = ?").params(u.id()).update();
    }

    HttpResponse<String> login(String email, String password) {
        String body = JSON.createObjectNode().put("email", email).put("password", password).toString();
        return send("POST", "/admin/session", body, null, null, null);
    }

    /** Password step only: a pending session that reaches nothing but the MFA routes. */
    Session pending(User u) {
        HttpResponse<String> r = login(u.email(), u.password());
        if (r.statusCode() != 200) {
            throw new IllegalStateException("login failed: " + r.statusCode());
        }
        return toSession(r);
    }

    HttpResponse<String> verify(Session pending, String code) {
        return call("POST", "/admin/session/mfa", JSON.createObjectNode().put("code", code).toString(), pending);
    }

    HttpResponse<String> verifyRecovery(Session pending, String recoveryCode) {
        return call("POST", "/admin/session/mfa", JSON.createObjectNode().put("recoveryCode", recoveryCode).toString(), pending);
    }

    /** Password and code: a full session. */
    Session session(User u) {
        Session p = pending(u);
        HttpResponse<String> r = verify(p, freshCode(u));
        if (r.statusCode() != 200) {
            throw new IllegalStateException("mfa failed: " + r.statusCode());
        }
        return toSession(r);
    }

    static Session toSession(HttpResponse<String> r) {
        return new Session(cookieToken(r), JSON.readTree(r.body()).get("csrfToken").asString());
    }

    static String cookieToken(HttpResponse<String> r) {
        String set = r.headers().firstValue("Set-Cookie").orElseThrow();
        Matcher m = COOKIE.matcher(set);
        if (!m.find()) {
            throw new IllegalStateException("no st_admin cookie: " + set);
        }
        return m.group(1);
    }

    /** A browser call: the session cookie, plus the CSRF header on anything but GET. */
    HttpResponse<String> call(String method, String path, @Nullable String body, @Nullable Session s) {
        return send(method, path, body, s == null ? null : s.token(),
                s == null || method.equals("GET") ? null : s.csrf(), null);
    }

    /** A browser call with an {@code If-Match} header (null sends none). */
    HttpResponse<String> callIfMatch(String method, String path, @Nullable String body, Session s, @Nullable String ifMatch) {
        return send(method, path, body, s.token(), method.equals("GET") ? null : s.csrf(), null,
                ifMatch == null ? java.util.Map.of() : java.util.Map.of("If-Match", ifMatch));
    }

    HttpResponse<String> send(String method, String path, @Nullable String body, @Nullable String cookie,
                              @Nullable String csrf, @Nullable String bearer) {
        return send(method, path, body, cookie, csrf, bearer, java.util.Map.of());
    }

    HttpResponse<String> send(String method, String path, @Nullable String body, @Nullable String cookie,
                              @Nullable String csrf, @Nullable String bearer, java.util.Map<String, String> headers) {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(baseUrl + path)).timeout(java.time.Duration.ofSeconds(15))
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        if (body != null) {
            b.header("Content-Type", "application/json");
        }
        if (cookie != null) {
            b.header("Cookie", "st_admin=" + cookie);
        }
        if (csrf != null) {
            b.header("X-CSRF-Token", csrf);
        }
        if (bearer != null) {
            b.header("Authorization", "Bearer " + bearer);
        }
        headers.forEach(b::header);
        try {
            return http.send(b.build(), HttpResponse.BodyHandlers.ofString());
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    long count(String sql, Object... params) {
        return db.sql(sql).params(params).query(Long.class).single();
    }

    static byte[] sha256(String s) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
