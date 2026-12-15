package com.squaretoast.admin;

import static org.assertj.core.api.Assertions.assertThat;

import com.squaretoast.admin.AdminFixture.Session;
import com.squaretoast.admin.AdminFixture.User;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;

/** Slice B1b: every back-office user signs in with a password and then a TOTP code. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
class MfaIT {

    @Container @ServiceConnection
    static final PostgreSQLContainer PG = new PostgreSQLContainer("postgres:17-alpine");

    @Autowired DataSource dataSource;
    @LocalServerPort int port;

    AdminFixture a;
    UUID merchant;
    UUID loc;
    User pat;

    @BeforeEach
    void seed() {
        a = new AdminFixture(dataSource, port);
        merchant = a.merchant();
        loc = a.location(merchant);
        pat = a.user(merchant);
        a.grant(pat, "OWNER", "MERCHANT", merchant);
    }

    private long events(String action) {
        return a.count("select count(*) from audit_event where merchant_id = ? and action = ?", merchant, action);
    }

    private static JsonNode json(HttpResponse<String> r) {
        return AdminFixture.JSON.readTree(r.body());
    }

    private static String body(String field, String value) {
        return AdminFixture.JSON.createObjectNode().put(field, value).toString();
    }

    @Test
    void passwordAloneGivesAPendingSessionThatAsksForACode() {
        HttpResponse<String> r = a.login(pat.email(), pat.password());

        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(json(r).get("mfaRequired").asBoolean()).isTrue();
        assertThat(json(r).get("mfaEnrolled").asBoolean()).isTrue();
        assertThat(r.headers().firstValue("Set-Cookie").orElseThrow()).contains("Max-Age=300");
        assertThat(a.count("select count(*) from admin_login_attempt where email_lower = lower(?) and ok", pat.email()))
                .as("the password alone is not a good login").isZero();
    }

    @Test
    void pendingSessionReachesOnlyTheMfaRoutes() {
        Session p = a.pending(pat);

        HttpResponse<String> me = a.call("GET", "/admin/session", null, p);
        assertThat(me.statusCode()).isEqualTo(200);
        assertThat(json(me).get("pending").asBoolean()).isTrue();
        assertThat(a.call("GET", "/admin/locations", null, p).statusCode()).isEqualTo(401);
        assertThat(a.call("GET", "/admin/users", null, p).statusCode()).isEqualTo(401);
        assertThat(a.call("POST", "/admin/role-grants",
                AdminFixture.grantBody(pat.id(), a.roleId("STAFF"), "LOCATION", loc), p).statusCode()).isEqualTo(401);
        assertThat(a.call("POST", "/admin/me/mfa/enroll", body("code", a.freshCode(pat)), p).statusCode())
                .as("no enrollment from a password-only session").isEqualTo(401);

        assertThat(a.call("DELETE", "/admin/session", null, p).statusCode()).isEqualTo(204);
        assertThat(a.verify(p, a.freshCode(pat)).statusCode()).as("logged out").isEqualTo(401);
    }

    @Test
    void pendingSessionExpiresIn5Min() {
        Session p = a.pending(pat);
        a.db.sql("update admin_session set created_at = now() - interval '301 seconds' where token_hash = ?")
                .params((Object) AdminFixture.sha256(p.token())).update();

        assertThat(a.call("GET", "/admin/session", null, p).statusCode()).isEqualTo(401);
        assertThat(a.verify(p, a.freshCode(pat)).statusCode()).isEqualTo(401);
    }

    @Test
    void verifyRotatesCookieAndCsrf() {
        Session p = a.pending(pat);
        HttpResponse<String> r = a.verify(p, a.freshCode(pat));

        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(r.headers().firstValue("Set-Cookie").orElseThrow()).contains("HttpOnly").contains("Secure")
                .contains("SameSite=Strict").contains("Max-Age=43200");
        Session full = AdminFixture.toSession(r);
        assertThat(full.token()).isNotEqualTo(p.token());
        assertThat(full.csrf()).isNotEqualTo(p.csrf());
        assertThat(a.call("GET", "/admin/session", null, p).statusCode()).as("pending cookie is dead").isEqualTo(401);

        HttpResponse<String> me = a.call("GET", "/admin/session", null, full);
        assertThat(me.statusCode()).isEqualTo(200);
        assertThat(json(me).get("pending").asBoolean()).isFalse();
        assertThat(a.call("GET", "/admin/locations", null, full).statusCode()).isEqualTo(200);
        assertThat(a.verify(full, a.freshCode(pat)).statusCode()).as("only a pending session verifies").isEqualTo(409);
        assertThat(events("ADMIN_LOGIN")).isEqualTo(1);
        assertThat(a.count("select count(*) from admin_login_attempt where email_lower = lower(?) and ok", pat.email()))
                .isEqualTo(1);
    }

    @Test
    void wrongCodesAreGeneric401AndCappedPerPendingSession() {
        Session p = a.pending(pat);
        HttpResponse<String> wrong = a.verify(p, AdminFixture.wrongCode(pat));
        assertThat(wrong.statusCode()).isEqualTo(401);
        assertThat(wrong.body()).isEqualTo("{\"error\":\"invalid_code\"}");
        assertThat(events("MFA_FAILED")).isEqualTo(1);

        for (int i = 0; i < 4; i++) {
            a.verify(p, AdminFixture.wrongCode(pat));
        }
        assertThat(a.verify(p, a.freshCode(pat)).statusCode()).as("5 tries, then the pending session is gone")
                .isEqualTo(401);
    }

    @Test
    void passwordSuccessDoesNotResetMfaFailures() {
        for (int i = 0; i < 4; i++) {
            assertThat(a.verify(a.pending(pat), AdminFixture.wrongCode(pat)).statusCode()).isEqualTo(401);
        }
        Session p = a.pending(pat); // the right password again
        assertThat(a.verify(p, AdminFixture.wrongCode(pat)).statusCode()).isEqualTo(401);

        HttpResponse<String> locked = a.login(pat.email(), pat.password());
        assertThat(locked.statusCode()).as("5 code failures lock this address").isEqualTo(429);
        assertThat(locked.headers().firstValue("Retry-After")).isPresent();
    }

    @Test
    void sameCodeInParallelSucceedsOnce() {
        Session p1 = a.pending(pat);
        Session p2 = a.pending(pat);
        String code = a.freshCode(pat);

        CompletableFuture<HttpResponse<String>> f1 = CompletableFuture.supplyAsync(() -> a.verify(p1, code));
        CompletableFuture<HttpResponse<String>> f2 = CompletableFuture.supplyAsync(() -> a.verify(p2, code));
        List<Integer> codes = List.of(f1.join().statusCode(), f2.join().statusCode());

        assertThat(codes).containsOnlyOnce(200);
        assertThat(a.verify(a.pending(pat), code).statusCode()).as("a used step is spent").isEqualTo(401);
    }

    @Test
    void recoveryCodeWorksOnce() {
        Session s = a.session(pat);
        HttpResponse<String> made = a.call("POST", "/admin/me/mfa/recovery-codes", body("code", a.freshCode(pat)), s);
        assertThat(made.statusCode()).isEqualTo(200);
        List<String> codes = new ArrayList<>();
        json(made).get("recoveryCodes").forEach(n -> codes.add(n.asString()));
        assertThat(codes).hasSize(10).doesNotHaveDuplicates()
                .allSatisfy(c -> assertThat(c).matches("[A-Z2-7]{4}-[A-Z2-7]{4}-[A-Z2-7]{4}-[A-Z2-7]{4}"));
        assertThat(a.count("select count(*) from mfa_recovery_code where user_id = ?", pat.id())).isEqualTo(10);
        assertThat(a.count("select count(*) from mfa_recovery_code where code_hash = ?", (Object) AdminFixture.sha256(codes.get(0))))
                .as("only the hash is stored").isEqualTo(1);

        HttpResponse<String> in = a.verifyRecovery(a.pending(pat), codes.get(0).toLowerCase(java.util.Locale.ROOT));
        assertThat(in.statusCode()).as("case and dashes do not matter").isEqualTo(200);
        assertThat(events("MFA_RECOVERY_USED")).isEqualTo(1);
        assertThat(a.verifyRecovery(a.pending(pat), codes.get(0)).statusCode()).as("used once").isEqualTo(401);

        Session full = AdminFixture.toSession(in);
        HttpResponse<String> again = a.call("POST", "/admin/me/mfa/recovery-codes", body("code", a.freshCode(pat)), full);
        assertThat(again.statusCode()).isEqualTo(200);
        assertThat(a.verifyRecovery(a.pending(pat), codes.get(1)).statusCode()).as("a new set replaces the old").isEqualTo(401);
    }

    @Test
    void reEnrollNeedsACurrentCode() {
        Session s = a.session(pat);
        assertThat(a.call("POST", "/admin/me/mfa/enroll", body("code", AdminFixture.wrongCode(pat)), s).statusCode())
                .isEqualTo(403);
        assertThat(a.call("POST", "/admin/me/mfa/enroll", "{}", s).statusCode()).isEqualTo(403);

        HttpResponse<String> started = a.call("POST", "/admin/me/mfa/enroll", body("code", a.freshCode(pat)), s);
        assertThat(started.statusCode()).isEqualTo(200);
        String secret = json(started).get("secret").asString();
        assertThat(json(started).get("otpauthUri").asString()).startsWith("otpauth://totp/SquareToast:").contains(secret);
        byte[] fresh = AdminFixture.fromBase32(secret);

        assertThat(a.verify(a.pending(pat), a.freshCode(pat)).statusCode()).as("old secret works until confirmed").isEqualTo(200);

        assertThat(a.call("POST", "/admin/me/mfa/enroll/confirm", body("code", AdminFixture.wrongCode(pat)), s).statusCode())
                .isEqualTo(403);
        a.db.sql("update app_user set mfa_last_step = null where id = ?").params(pat.id()).update();
        HttpResponse<String> confirmed = a.call("POST", "/admin/me/mfa/enroll/confirm", body("code", AdminFixture.code(fresh)), s);
        assertThat(confirmed.statusCode()).isEqualTo(200);
        assertThat(json(confirmed).get("recoveryCodes").size()).isEqualTo(10);
        assertThat(events("MFA_ENABLED")).isEqualTo(1);

        assertThat(a.verify(a.pending(pat), a.freshCode(pat)).statusCode()).as("old secret is gone").isEqualTo(401);
        a.db.sql("update app_user set mfa_last_step = null where id = ?").params(pat.id()).update();
        assertThat(a.verify(a.pending(pat), AdminFixture.code(fresh)).statusCode()).isEqualTo(200);
    }

    @Test
    void enablingMfaRevokesOtherSessions() {
        Session mine = a.session(pat);
        Session other = a.session(pat);

        HttpResponse<String> started = a.call("POST", "/admin/me/mfa/enroll", body("code", a.freshCode(pat)), mine);
        byte[] fresh = AdminFixture.fromBase32(json(started).get("secret").asString());
        a.db.sql("update app_user set mfa_last_step = null where id = ?").params(pat.id()).update();
        assertThat(a.call("POST", "/admin/me/mfa/enroll/confirm", body("code", AdminFixture.code(fresh)), mine).statusCode())
                .isEqualTo(200);

        assertThat(a.call("GET", "/admin/session", null, other).statusCode()).isEqualTo(401);
        assertThat(a.call("GET", "/admin/session", null, mine).statusCode()).isEqualTo(200);
    }

    @Test
    void userWithoutMfaIsSentToSetup() {
        User legacy = a.userWithoutMfa(merchant);
        a.grant(legacy, "GM", "LOCATION", loc);

        HttpResponse<String> r = a.login(legacy.email(), legacy.password());
        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(json(r).get("mfaRequired").asBoolean()).isTrue();
        assertThat(json(r).get("mfaEnrolled").asBoolean()).as("needs an enrollment link").isFalse();
        Session p = AdminFixture.toSession(r);

        assertThat(a.call("GET", "/admin/locations", null, p).statusCode()).isEqualTo(401);
        assertThat(a.verify(p, "123456").statusCode()).isEqualTo(401);
        assertThat(a.call("POST", "/admin/me/mfa/enroll", "{}", p).statusCode()).isEqualTo(401);
    }

    @Test
    void everyBackOfficeUserNeedsMfa() {
        User staff = a.user(merchant); // no grants at all
        Session p = a.pending(staff);
        assertThat(a.call("GET", "/admin/roles", null, p).statusCode()).isEqualTo(401);

        Session owner = a.pending(pat);
        assertThat(a.call("GET", "/admin/users", null, owner).statusCode()).isEqualTo(401);
        HttpResponse<String> r = a.verify(owner, a.freshCode(pat));
        assertThat(a.call("GET", "/admin/users", null, AdminFixture.toSession(r)).statusCode()).isEqualTo(200);
    }

    @Test
    void ownerCanResetAnotherUsersMfa() {
        Session owner = a.session(pat);
        User staff = a.user(merchant);
        a.grant(staff, "GM", "LOCATION", loc);
        Session staffSession = a.session(staff);

        HttpResponse<String> gm = a.call("POST", "/admin/users/" + pat.id() + "/mfa-reset", "{}", staffSession);
        assertThat(gm.statusCode()).as("only an owner resets MFA").isEqualTo(403);

        HttpResponse<String> r = a.call("POST", "/admin/users/" + staff.id() + "/mfa-reset", "{}", owner);
        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(json(r).get("setupLink").asString()).contains("/admin/setup#t=").doesNotContain("?");
        assertThat(events("MFA_RESET")).isEqualTo(1);
        assertThat(a.call("GET", "/admin/session", null, staffSession).statusCode()).as("their sessions end").isEqualTo(401);
        assertThat(json(a.login(staff.email(), staff.password())).get("mfaEnrolled").asBoolean()).isFalse();

        assertThat(a.call("POST", "/admin/users/" + pat.id() + "/mfa-reset", "{}", owner).statusCode())
                .as("not yourself: use re-enroll").isEqualTo(409);
        UUID otherMerchant = a.merchant();
        User stranger = a.user(otherMerchant);
        HttpResponse<String> foreign = a.call("POST", "/admin/users/" + stranger.id() + "/mfa-reset", "{}", owner);
        assertThat(foreign.statusCode()).isEqualTo(404);
        assertThat(foreign.body()).isEmpty();
    }

    @Test
    void codeNeverInAuditPayload() {
        Session p = a.pending(pat);
        String wrong = AdminFixture.wrongCode(pat);
        a.verify(p, wrong);
        String right = a.freshCode(pat);
        Session s = AdminFixture.toSession(a.verify(p, right));
        String forCodes = a.freshCode(pat);
        HttpResponse<String> made = a.call("POST", "/admin/me/mfa/recovery-codes", body("code", forCodes), s);
        String recovery = json(made).get("recoveryCodes").get(0).asString();
        a.verifyRecovery(a.pending(pat), recovery);

        for (String secret : List.of(wrong, right, forCodes, recovery)) {
            assertThat(a.count("""
                    select count(*) from audit_event
                    where coalesce(before::text, '') || coalesce(after::text, '') like '%' || ? || '%'""", secret))
                    .as("no audit row holds %s", secret).isZero();
        }
        assertThat(events("MFA_FAILED")).isEqualTo(1);
    }
}
