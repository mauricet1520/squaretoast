package com.squaretoast.admin;

import static com.squaretoast.admin.StaffApi.json;
import static org.assertj.core.api.Assertions.assertThat;

import com.squaretoast.admin.AdminFixture.Session;
import com.squaretoast.admin.AdminFixture.User;
import com.squaretoast.testsupport.DeviceFixture;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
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

/**
 * Slice B10: punches the POS queued while offline arrive later, on the device token alone (the staff token may have
 * expired). They count only for someone who had a staff session on that device at the time. They are never refused
 * for timing, so the outbox never jams: a punch that does not fit is kept for a manager to resolve.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
class OfflinePunchIT {

    @Container @ServiceConnection
    static final PostgreSQLContainer PG = new PostgreSQLContainer("postgres:17-alpine");

    @Autowired DataSource dataSource;
    @LocalServerPort int port;

    AdminFixture a;
    StaffApi s;
    TimeApi t;
    DeviceFixture d;
    UUID east;
    Session owner;
    UUID pat;
    String patPin;
    DeviceFixture.Device dev;
    Instant twoHoursAgo;

    @BeforeEach
    void seed() {
        a = new AdminFixture(dataSource, port);
        s = new StaffApi(a);
        t = new TimeApi(a);
        d = new DeviceFixture(dataSource, port);
        UUID merchant = a.merchant();
        east = a.location(merchant);
        User o = a.user(merchant);
        a.grant(o, "OWNER", "MERCHANT", merchant);
        owner = a.session(o);
        pat = s.employee(owner, "Pat", s.job(owner, "Server", 900), east, null);
        patPin = s.pin(owner, pat);
        dev = d.enrolledDevice(east);
        String token = s.staffToken(dev.token(), patPin);
        // the session ran from three hours ago and expired an hour ago, while the POS was offline
        a.db.sql("update staff_session set created_at = now() - interval '3 hours', expires_at = now() - interval '1 hour'"
                + " where token_hash = ?").params(AdminFixture.sha256(token)).update();
        twoHoursAgo = Instant.now().minus(Duration.ofHours(2));
    }

    private JsonNode ok(HttpResponse<String> r) {
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        return json(r);
    }

    @Test
    void replayAfterStaffTokenExpiryAccepted() {
        JsonNode in = ok(t.offline(dev.token(), UUID.randomUUID(), pat, "IN", null, twoHoursAgo, twoHoursAgo));
        assertThat(in.get("applied").asBoolean()).isTrue();
        assertThat(in.get("needsReview").asBoolean()).isFalse();
        UUID entry = UUID.fromString(in.get("timeEntryId").asString());
        Instant out = twoHoursAgo.plus(Duration.ofMinutes(50));
        assertThat(ok(t.offline(dev.token(), UUID.randomUUID(), pat, "OUT", null, out, out)).get("applied").asBoolean()).isTrue();
        assertThat(a.count("""
                select count(*) from time_entry where id = ? and source = 'OFFLINE' and clock_out - clock_in = interval '50 minutes'
                and device_id = ?""", entry, dev.id())).as("device times kept").isEqualTo(1);
    }

    @Test
    void noSessionInWindowRefused() {
        Instant longAgo = Instant.now().minus(Duration.ofDays(2));
        assertThat(t.offline(dev.token(), UUID.randomUUID(), pat, "IN", null, longAgo, longAgo).statusCode()).isEqualTo(409);
        UUID sam = s.employee(owner, "Sam", s.job(owner, "Host", 900), east, null);
        assertThat(t.offline(dev.token(), UUID.randomUUID(), sam, "IN", null, twoHoursAgo, twoHoursAgo).statusCode())
                .as("never signed in on this device").isEqualTo(409);
        String other = d.enrolledDevice(east).token();
        assertThat(t.offline(other, UUID.randomUUID(), pat, "IN", null, twoHoursAgo, twoHoursAgo).statusCode())
                .as("signed in on another device").isEqualTo(409);
        assertThat(t.entries(pat)).isZero();
    }

    @Test
    void punchesThatDoNotFitAreKeptForReview() {
        JsonNode out = ok(t.offline(dev.token(), UUID.randomUUID(), pat, "OUT", null, twoHoursAgo, twoHoursAgo));
        assertThat(out.get("applied").asBoolean()).as("no open entry to close").isFalse();
        assertThat(out.get("needsReview").asBoolean()).isTrue();

        ok(t.offline(dev.token(), UUID.randomUUID(), pat, "IN", null, twoHoursAgo, twoHoursAgo));
        Instant later = twoHoursAgo.plus(Duration.ofMinutes(30));
        JsonNode overlap = ok(t.offline(dev.token(), UUID.randomUUID(), pat, "IN", null, later, later));
        assertThat(overlap.get("applied").asBoolean()).as("already clocked in").isFalse();
        assertThat(overlap.get("needsReview").asBoolean()).isTrue();

        Instant end = twoHoursAgo.plus(Duration.ofMinutes(60));
        JsonNode backdated = ok(t.offline(dev.token(), UUID.randomUUID(), pat, "OUT", null, end, end.plus(Duration.ofMinutes(20))));
        assertThat(backdated.get("applied").asBoolean()).isTrue();
        assertThat(backdated.get("needsReview").asBoolean()).as("queued long after the punch time").isTrue();

        assertThat(a.count("select count(*) from punch where employee_id = ? and needs_review", pat)).isEqualTo(3);
        assertThat(t.entries(pat)).isEqualTo(1);
    }

    @Test
    void futurePunchIsKeptNotApplied() {
        Instant future = Instant.now().plus(Duration.ofMinutes(30));
        a.db.sql("update staff_session set expires_at = now() + interval '1 hour' where employee_id = ?").params(pat).update();
        JsonNode r = ok(t.offline(dev.token(), UUID.randomUUID(), pat, "IN", null, future, future));
        assertThat(r.get("applied").asBoolean()).isFalse();
        assertThat(r.get("needsReview").asBoolean()).isTrue();
        assertThat(t.entries(pat)).isZero();
    }

    @Test
    void replayReturnsStoredResult() {
        UUID client = UUID.randomUUID();
        JsonNode first = ok(t.offline(dev.token(), client, pat, "IN", null, twoHoursAgo, twoHoursAgo));
        JsonNode again = ok(t.offline(dev.token(), client, pat, "IN", null, twoHoursAgo, twoHoursAgo));
        assertThat(again).isEqualTo(first);
        assertThat(a.count("select count(*) from punch where client_id = ?", client)).isEqualTo(1);
        assertThat(t.offline(dev.token(), client, pat, "OUT", null, twoHoursAgo, twoHoursAgo).statusCode())
                .as("same id, other body").isEqualTo(409);
    }

    @Test
    void lockedPeriodPunchIsKeptNotApplied() {
        String today = java.time.LocalDate.now(java.time.ZoneId.of("America/New_York")).toString();
        assertThat(t.lockThrough(owner, today).statusCode()).isEqualTo(200);
        JsonNode r = ok(t.offline(dev.token(), UUID.randomUUID(), pat, "IN", null, twoHoursAgo, twoHoursAgo));
        assertThat(r.get("applied").asBoolean()).as("the pay period is closed, even to offline replays").isFalse();
        assertThat(r.get("needsReview").asBoolean()).isTrue();
        assertThat(t.entries(pat)).isZero();
    }

    @Test
    void oldOfflinePunchIsFlagged() {
        a.db.sql("update staff_session set created_at = now() - interval '20 hours' where employee_id = ?").params(pat).update();
        Instant old = Instant.now().minus(Duration.ofHours(13));
        JsonNode r = ok(t.offline(dev.token(), UUID.randomUUID(), pat, "IN", null, old, old));
        assertThat(r.get("applied").asBoolean()).isTrue();
        assertThat(r.get("needsReview").asBoolean()).as("held offline longer than a shift").isTrue();
    }

    @Test
    void backdatedInSpanningAnotherEntryIsKept() {
        ok(t.offline(dev.token(), UUID.randomUUID(), pat, "IN", null, twoHoursAgo, twoHoursAgo));
        Instant out = twoHoursAgo.plus(Duration.ofMinutes(10));
        ok(t.offline(dev.token(), UUID.randomUUID(), pat, "OUT", null, out, out));
        Instant before = twoHoursAgo.minus(Duration.ofMinutes(10));
        JsonNode r = ok(t.offline(dev.token(), UUID.randomUUID(), pat, "IN", null, before, before));
        assertThat(r.get("applied").asBoolean()).as("it would run across the closed entry").isFalse();
        assertThat(r.get("needsReview").asBoolean()).isTrue();
        assertThat(t.entries(pat)).isEqualTo(1);
    }
}
