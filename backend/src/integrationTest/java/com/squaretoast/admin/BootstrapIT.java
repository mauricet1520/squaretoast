package com.squaretoast.admin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.squaretoast.admin.AdminFixture.Session;
import com.squaretoast.admin.AdminFixture.User;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/** Slice B1c: the first owner comes from a one-time link, and sets a password and MFA together. No public sign-up. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@ExtendWith(OutputCaptureExtension.class)
class BootstrapIT {

    @Container @ServiceConnection
    static final PostgreSQLContainer PG = new PostgreSQLContainer("postgres:17-alpine");

    @Autowired DataSource dataSource;
    @Autowired OwnerInvites invites;
    @Autowired OwnerBootstrap bootstrap;
    @LocalServerPort int port;

    AdminFixture a;
    UUID merchant;
    String email;

    @BeforeEach
    void seed() {
        a = new AdminFixture(dataSource, port);
        merchant = a.merchant();
        email = "owner" + UUID.randomUUID().toString().substring(0, 8) + "@Example.com";
    }

    private static JsonNode json(HttpResponse<String> r) {
        return AdminFixture.JSON.readTree(r.body());
    }

    private HttpResponse<String> start(String token) {
        return a.send("POST", "/admin/setup/start", AdminFixture.JSON.createObjectNode().put("token", token).toString(),
                null, null, null);
    }

    private HttpResponse<String> finish(String token, String password, String code) {
        ObjectNode b = AdminFixture.JSON.createObjectNode().put("token", token).put("password", password)
                .put("displayName", "Robin").put("code", code);
        return a.send("POST", "/admin/setup/finish", b.toString(), null, null, null);
    }

    private static String token(String link) {
        return link.substring(link.indexOf("#t=") + 3);
    }

    private String codeFrom(HttpResponse<String> started) {
        return AdminFixture.code(AdminFixture.fromBase32(json(started).get("secret").asString()));
    }

    @Test
    void inviteWorksOnceAndExpires() {
        OwnerInvites.Invite inv = invites.inviteOwner(merchant, email);
        assertThat(inv.link()).contains("/admin/setup#t=").doesNotContain("?");
        assertThat(a.count("select count(*) from admin_invite where token_hash = ?", (Object) AdminFixture.sha256(inv.token())))
                .as("only the hash is stored").isEqualTo(1);

        HttpResponse<String> started = start(inv.token());
        assertThat(started.statusCode()).isEqualTo(200);
        assertThat(json(started).get("email").asString()).isEqualTo(email);
        assertThat(json(started).get("kind").asString()).isEqualTo("OWNER");
        assertThat(finish(inv.token(), "a long owner password", codeFrom(started)).statusCode()).isEqualTo(200);

        assertThat(start(inv.token()).statusCode()).as("used once").isEqualTo(404);
        assertThat(finish(inv.token(), "a long owner password", "000000").statusCode()).isEqualTo(404);

        UUID other = a.merchant();
        OwnerInvites.Invite late = invites.inviteOwner(other, "late" + email);
        a.db.sql("update admin_invite set expires_at = now() - interval '1 second' where token_hash = ?")
                .params((Object) AdminFixture.sha256(late.token())).update();
        assertThat(start(late.token()).statusCode()).as("24 h limit").isEqualTo(404);
        assertThat(start("x".repeat(43)).statusCode()).isEqualTo(404);
    }

    @Test
    void refusesExistingEmail() {
        User taken = a.user(a.merchant());
        assertThatThrownBy(() -> invites.inviteOwner(merchant, taken.email().toUpperCase(java.util.Locale.ROOT)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void refusesWhenMerchantHasAnOwner() {
        User owner = a.user(merchant);
        a.grant(owner, "OWNER", "MERCHANT", merchant);
        assertThatThrownBy(() -> invites.inviteOwner(merchant, email)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> invites.inviteOwner(UUID.randomUUID(), email)).as("no such merchant")
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void ownerGetsPasswordAndMfaTogether() {
        OwnerInvites.Invite inv = invites.inviteOwner(merchant, email);
        HttpResponse<String> started = start(inv.token());

        assertThat(finish(inv.token(), "a long owner password", "000000").statusCode()).isIn(401);
        assertThat(finish(inv.token(), "short", codeFrom(started)).statusCode()).as("12 chars at least").isEqualTo(400);
        assertThat(a.count("select count(*) from app_user where lower(email) = lower(?)", email))
                .as("nothing is written until both pass").isZero();

        HttpResponse<String> done = finish(inv.token(), "a long owner password", codeFrom(started));
        assertThat(done.statusCode()).isEqualTo(200);
        assertThat(json(done).get("recoveryCodes").size()).isEqualTo(10);
        assertThat(a.count("""
                select count(*) from app_user u join role_grant g on g.user_id = u.id join role r on r.id = g.role_id
                where lower(u.email) = lower(?) and u.password_hash like '$argon2id$%' and u.mfa_enabled_at is not null
                  and r.system_key = 'OWNER' and g.scope_kind = 'MERCHANT' and g.scope_id = ?""", email, merchant))
                .isEqualTo(1);
        assertThat(a.count("select count(*) from audit_event where merchant_id = ? and action = 'OWNER_CREATED'", merchant))
                .isEqualTo(1);

        HttpResponse<String> login = a.login(email, "a long owner password");
        assertThat(json(login).get("mfaEnrolled").asBoolean()).isTrue();
        Session p = AdminFixture.toSession(login);
        UUID userId = a.db.sql("select id from app_user where lower(email) = lower(?)").params(email).query(UUID.class).single();
        a.db.sql("update app_user set mfa_last_step = null where id = ?").params(userId).update();
        HttpResponse<String> in = a.verify(p, codeFrom(started));
        assertThat(in.statusCode()).isEqualTo(200);
        assertThat(a.call("GET", "/admin/users", null, AdminFixture.toSession(in)).statusCode()).isEqualTo(200);
    }

    @Test
    void wrongCodesKillTheInviteAfterFive() {
        OwnerInvites.Invite inv = invites.inviteOwner(merchant, email);
        HttpResponse<String> started = start(inv.token());
        for (int i = 0; i < 5; i++) {
            assertThat(finish(inv.token(), "a long owner password", "000000").statusCode()).isEqualTo(401);
        }
        assertThat(finish(inv.token(), "a long owner password", codeFrom(started)).statusCode()).isEqualTo(404);
    }

    @Test
    void resetLinkLetsAUserEnrollAgainWithTheirPassword() {
        User owner = a.user(merchant);
        a.grant(owner, "OWNER", "MERCHANT", merchant);
        User staff = a.user(merchant);
        HttpResponse<String> reset = a.call("POST", "/admin/users/" + staff.id() + "/mfa-reset", "{}", a.session(owner));
        String t = token(json(reset).get("setupLink").asString());

        HttpResponse<String> started = start(t);
        assertThat(json(started).get("kind").asString()).isEqualTo("ENROLL");
        assertThat(json(started).get("email").asString()).isEqualTo(staff.email());
        assertThat(finish(t, "not their password", codeFrom(started)).statusCode()).isEqualTo(401);
        assertThat(finish(t, staff.password(), codeFrom(started)).statusCode()).isEqualTo(200);
        assertThat(a.count("select count(*) from audit_event where merchant_id = ? and action = 'MFA_ENABLED'", merchant))
                .isEqualTo(1);

        Session p = a.pending(staff);
        a.db.sql("update app_user set mfa_last_step = null where id = ?").params(staff.id()).update();
        assertThat(a.verify(p, codeFrom(started)).statusCode()).isEqualTo(200);
    }

    @Test
    void linkNeverInLogs(CapturedOutput output) {
        ByteArrayOutputStream printed = new ByteArrayOutputStream();
        bootstrap.run(merchant, email, new PrintStream(printed, true, StandardCharsets.UTF_8));
        String line = printed.toString(StandardCharsets.UTF_8).strip();

        assertThat(line.lines().count()).as("printed once").isEqualTo(1);
        assertThat(line).contains("/admin/setup#t=");
        String t = token(line);
        HttpResponse<String> started = start(t);
        finish(t, "a long owner password", codeFrom(started));

        assertThat(output.getAll()).doesNotContain(t);
        assertThat(a.count("select count(*) from audit_event where merchant_id = ? and action = 'OWNER_INVITED'", merchant))
                .isEqualTo(1);
        assertThat(a.count("""
                select count(*) from audit_event where coalesce(before::text, '') || coalesce(after::text, '') like '%' || ? || '%'""",
                t)).isZero();
    }
}
