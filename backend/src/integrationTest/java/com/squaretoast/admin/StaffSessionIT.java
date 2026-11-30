package com.squaretoast.admin;

import static com.squaretoast.admin.StaffApi.json;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.squaretoast.admin.AdminFixture.Session;
import com.squaretoast.admin.AdminFixture.User;
import com.squaretoast.testsupport.DeviceFixture;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.dao.DataIntegrityViolationException;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;

/**
 * Slice B9: staff sign in on an enrolled POS with their PIN alone. The PIN works only at a store where they hold a
 * job. Five wrong PINs lock that device for 15 minutes; a burst across a store raises an alert but locks nobody out.
 * POS permissions come from the linked back-office user, per request, capped to a POS-safe list.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
class StaffSessionIT {

    @Container @ServiceConnection
    static final PostgreSQLContainer PG = new PostgreSQLContainer("postgres:17-alpine");

    @Autowired DataSource dataSource;
    @LocalServerPort int port;

    AdminFixture a;
    StaffApi s;
    DeviceFixture d;
    UUID merchant;
    UUID east;
    UUID west;
    Session owner;
    UUID server;
    UUID pat;
    String patPin;

    @BeforeEach
    void seed() {
        a = new AdminFixture(dataSource, port);
        s = new StaffApi(a);
        d = new DeviceFixture(dataSource, port);
        merchant = a.merchant();
        east = a.location(merchant);
        west = a.location(merchant);
        User o = a.user(merchant);
        a.grant(o, "OWNER", "MERCHANT", merchant);
        owner = a.session(o);
        server = s.job(owner, "Server", 900);
        pat = s.employee(owner, "Pat", server, east, null);
        patPin = s.pin(owner, pat);
    }

    private static List<String> permissions(HttpResponse<String> r) {
        List<String> out = new ArrayList<>();
        json(r).get("permissions").forEach(p -> out.add(p.asString()));
        return out;
    }

    @Test
    void signInNeedsJobAtDeviceStore() {
        String eastDevice = d.enrolledDevice(east).token();
        String westDevice = d.enrolledDevice(west).token();

        HttpResponse<String> ok = s.signIn(eastDevice, patPin);
        assertThat(ok.statusCode()).as(ok.body()).isEqualTo(200);
        JsonNode b = json(ok);
        assertThat(b.get("employeeId").asString()).isEqualTo(pat.toString());
        assertThat(b.get("displayName").asString()).isEqualTo("Pat");
        assertThat(b.get("jobs").get(0).get("name").asString()).isEqualTo("Server");
        Instant expires = Instant.parse(b.get("expiresAt").asString());
        assertThat(Duration.between(Instant.now(), expires)).isBetween(Duration.ofHours(11), Duration.ofHours(12));
        assertThat(ok.body()).as("no wage on the POS").doesNotContain("wage");

        HttpResponse<String> wrongStore = s.signIn(westDevice, patPin);
        HttpResponse<String> wrongPin = s.signIn(westDevice, s.unusedPin());
        assertThat(wrongStore.statusCode()).isEqualTo(401);
        assertThat(wrongStore.body()).as("a valid PIN at the wrong store looks like a wrong PIN").isEqualTo(wrongPin.body());

        String token = b.get("token").asString();
        assertThat(s.endAssignment(owner, pat, s.assignmentAt(pat, east)).statusCode()).isEqualTo(200);
        assertThat(s.whoAmI(eastDevice, token).statusCode()).as("no job here any more").isEqualTo(401);
        assertThat(s.signIn(eastDevice, patPin).statusCode()).isEqualTo(401);
    }

    @Test
    void validPinWrongStoreCountsAsFailure() {
        String westDevice = d.enrolledDevice(west).token();
        for (int i = 0; i < 5; i++) {
            assertThat(s.signIn(westDevice, patPin).statusCode()).isEqualTo(401);
        }
        assertThat(s.signIn(westDevice, patPin).statusCode()).isEqualTo(429);
    }

    @Test
    void pinAttemptsLockAfterFive() {
        DeviceFixture.Device dev = d.enrolledDevice(east);
        for (int i = 0; i < 5; i++) {
            assertThat(s.signIn(dev.token(), s.unusedPin()).statusCode()).isEqualTo(401);
        }
        HttpResponse<String> locked = s.signIn(dev.token(), patPin);
        assertThat(locked.statusCode()).as("locked, even for the right PIN").isEqualTo(429);
        long retry = Long.parseLong(locked.headers().firstValue("Retry-After").orElseThrow());
        assertThat(retry).isBetween(1L, 900L);
        assertThat(a.count("select count(*) from audit_event where action = 'STAFF_PIN_LOCKED' and entity_id = ?", dev.id()))
                .isEqualTo(1);
        assertThat(s.signIn(d.enrolledDevice(east).token(), patPin).statusCode()).as("other devices still work")
                .isEqualTo(200);
        assertThat(a.count("select count(*) from audit_event where action like 'STAFF_SIGN%'")).as("sign-ins are not audited")
                .isZero();
    }

    @Test
    void storeWideBurstAlertsButDoesNotLock() {
        for (int dev = 0; dev < 5; dev++) {
            String token = d.enrolledDevice(east).token();
            for (int i = 0; i < 4; i++) {
                assertThat(s.signIn(token, s.unusedPin()).statusCode()).isEqualTo(401);
            }
        }
        assertThat(a.count("select count(*) from audit_event where action = 'STAFF_PIN_ALERT' and location_id = ?", east))
                .isEqualTo(1);
        assertThat(s.signIn(d.enrolledDevice(east).token(), patPin).statusCode()).as("the store is not locked out")
                .isEqualTo(200);
    }

    @Test
    void tokenBoundToDevice() {
        String one = d.enrolledDevice(east).token();
        String two = d.enrolledDevice(east).token();
        String token = s.staffToken(one, patPin);
        assertThat(s.whoAmI(two, token).statusCode()).isEqualTo(401);
        assertThat(s.whoAmI(one, token).statusCode()).isEqualTo(200);
        assertThat(a.count("select count(*) from staff_session where token_hash = ?", AdminFixture.sha256(token)))
                .as("stored hashed").isEqualTo(1);
        assertThat(s.signOut(one, token).statusCode()).isEqualTo(204);
        assertThat(s.whoAmI(one, token).statusCode()).isEqualTo(401);
    }

    @Test
    void revokedDeviceKillsSessions() {
        DeviceFixture.Device dev = d.enrolledDevice(east);
        String token = s.staffToken(dev.token(), patPin);
        d.revoke(dev.id());
        assertThat(s.whoAmI(dev.token(), token).statusCode()).isEqualTo(401);
    }

    @Test
    void permissionsComeFromLinkedUserAtThisStore() {
        String eastDevice = d.enrolledDevice(east).token();
        assertThat(permissions(s.signIn(eastDevice, patPin))).as("no linked user, no rights").isEmpty();

        User lead = a.user(merchant);
        a.grant(lead, "SHIFT_LEAD", "LOCATION", west);
        s.linkUser(owner, pat, lead);
        s.assigned(owner, pat, server, west, null);
        String token = s.staffToken(eastDevice, patPin);
        assertThat(permissions(s.whoAmI(eastDevice, token))).as("the grant is for the other store").isEmpty();
        String westDevice = d.enrolledDevice(west).token();
        assertThat(permissions(s.whoAmI(westDevice, s.staffToken(westDevice, patPin))))
                .containsExactlyInAnyOrder("DISCOUNT_APPLY_MANAGER", "VOID", "TIME_EDIT");
    }

    @Test
    void permissionsCappedToPosSafeList() {
        User boss = a.user(merchant);
        a.grant(boss, "OWNER", "MERCHANT", merchant);
        s.linkUser(owner, pat, boss);
        String dev = d.enrolledDevice(east).token();
        assertThat(permissions(s.signIn(dev, patPin))).as("MFA-gated rights never come through a PIN")
                .containsExactlyInAnyOrder("DISCOUNT_APPLY_MANAGER", "VOID", "TIME_EDIT");
    }

    @Test
    void disabledUserLosesPermissions() {
        User gm = a.user(merchant);
        a.grant(gm, "GM", "LOCATION", east);
        s.linkUser(owner, pat, gm);
        String dev = d.enrolledDevice(east).token();
        String token = s.staffToken(dev, patPin);
        assertThat(permissions(s.whoAmI(dev, token))).contains("VOID");
        a.disable(gm);
        assertThat(permissions(s.whoAmI(dev, token))).as("worked out per request, not frozen at sign-in").isEmpty();
    }

    @Test
    void archivedPersonKeepsAuditRows() {
        String dev = d.enrolledDevice(east).token();
        String token = s.staffToken(dev, patPin);
        long before = a.count("select count(*) from audit_event where entity_id = ?", pat);
        assertThat(a.call("POST", "/admin/employees/" + pat + "/archive", null, owner).statusCode()).isEqualTo(200);
        assertThat(s.whoAmI(dev, token).statusCode()).isEqualTo(401);
        assertThat(s.signIn(dev, patPin).statusCode()).isEqualTo(401);
        assertThat(a.count("select count(*) from employee where id = ? and archived_at is not null and pin_hmac is null", pat))
                .as("archived, PIN cleared, never deleted").isEqualTo(1);
        assertThat(a.count("select count(*) from employee_job where employee_id = ? and ended_at is null", pat)).isZero();
        assertThat(a.count("select count(*) from audit_event where entity_id = ?", pat)).isEqualTo(before + 1);
        assertThat(a.call("GET", "/admin/employees", null, owner).body()).doesNotContain(pat.toString());
    }

    // --- B9 audit fixes ---

    @Test
    void parallelWrongPinsCannotBeatTheLock() throws Exception {
        String dev = d.enrolledDevice(east).token();
        String wrong = s.unusedPin();
        List<Integer> codes = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(12)) {
            List<Future<Integer>> calls = new ArrayList<>();
            for (int i = 0; i < 12; i++) {
                calls.add(pool.submit(() -> s.signIn(dev, wrong).statusCode()));
            }
            for (Future<Integer> f : calls) {
                codes.add(f.get());
            }
        }
        assertThat(codes.stream().filter(c -> c == 401).count()).as("only five wrong PINs are ever checked: " + codes)
                .isEqualTo(5);
        assertThat(codes.stream().filter(c -> c == 429).count()).isEqualTo(7);
    }

    @Test
    void signInEndsEarlierSessionOnThatDevice() {
        String dev = d.enrolledDevice(east).token();
        String other = d.enrolledDevice(east).token();
        String first = s.staffToken(dev, patPin);
        String elsewhere = s.staffToken(other, patPin);
        String second = s.staffToken(dev, patPin);
        assertThat(s.whoAmI(dev, first).statusCode()).as("one live session per person per device").isEqualTo(401);
        assertThat(s.whoAmI(dev, second).statusCode()).isEqualTo(200);
        assertThat(s.whoAmI(other, elsewhere).statusCode()).as("another device keeps its session").isEqualTo(200);
    }

    @Test
    void oldRowsArePurgedOnEveryAttempt() {
        DeviceFixture.Device dev = d.enrolledDevice(east);
        String old = s.staffToken(dev.token(), patPin);
        a.db.sql("update staff_session set created_at = now() - interval '40 days', expires_at = now() - interval '39 days'"
                + " where token_hash = ?").params(AdminFixture.sha256(old)).update();
        a.db.sql("insert into staff_pin_attempt(device_id, location_id, at, ok) values (?, ?, now() - interval '40 days', false)")
                .params(dev.id(), east).update();
        assertThat(s.signIn(dev.token(), s.unusedPin()).statusCode()).isEqualTo(401);
        assertThat(a.count("select count(*) from staff_pin_attempt where device_id = ? and at < now() - interval '30 days'",
                dev.id())).as("a wrong PIN purges too, not only a good one").isZero();
        assertThat(a.count("select count(*) from staff_session where device_id = ? and expires_at < now() - interval '30 days'",
                dev.id())).as("long-dead sessions are purged").isZero();
    }

    @Test
    void sessionAndAttemptRowsStayInsideOneBusiness() {
        DeviceFixture.Device dev = d.enrolledDevice(east);
        UUID otherMerchant = a.merchant();
        UUID otherStore = a.location(otherMerchant);
        User o2 = a.user(otherMerchant);
        a.grant(o2, "OWNER", "MERCHANT", otherMerchant);
        Session owner2 = a.session(o2);
        UUID stranger = s.employee(owner2, "Lou", s.job(owner2, "Server", 900), otherStore, null);

        assertThatThrownBy(() -> a.db.sql("""
                insert into staff_session(id, employee_id, device_id, location_id, token_hash, expires_at)
                values (?, ?, ?, ?, ?, now() + interval '1 hour')""")
                .params(UUID.randomUUID(), stranger, dev.id(), east, new byte[32]).update())
                .as("a person from another business").isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> a.db.sql("""
                insert into staff_session(id, employee_id, device_id, location_id, token_hash, expires_at)
                values (?, ?, ?, ?, ?, now() + interval '1 hour')""")
                .params(UUID.randomUUID(), pat, dev.id(), west, new byte[32]).update())
                .as("a device at another store").isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> a.db.sql("insert into staff_pin_attempt(device_id, location_id, ok) values (?, ?, false)")
                .params(dev.id(), otherStore).update())
                .as("an attempt filed under another store").isInstanceOf(DataIntegrityViolationException.class);
    }
}
