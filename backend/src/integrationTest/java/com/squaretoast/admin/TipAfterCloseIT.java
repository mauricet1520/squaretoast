package com.squaretoast.admin;

import static com.squaretoast.admin.StaffApi.json;
import static com.squaretoast.admin.StaffApi.obj;
import static com.squaretoast.admin.TimeApi.ny;
import static com.squaretoast.admin.TipApi.policy;
import static org.assertj.core.api.Assertions.assertThat;

import com.squaretoast.admin.AdminFixture.Session;
import com.squaretoast.admin.AdminFixture.User;
import com.squaretoast.testsupport.DeviceFixture;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.Map;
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
 * Slice B11: once a day's pool is closed, its hours are frozen. A tip that arrives later goes into an adjustment pool
 * for the same day, split by the first pool's frozen weights. A tip refunded after close is recorded, never taken back
 * from shares already paid. Time on a closed day cannot be edited, and offline punches landing in it are kept for review.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
class TipAfterCloseIT {

    @Container @ServiceConnection
    static final PostgreSQLContainer PG = new PostgreSQLContainer("postgres:17-alpine");

    static final String DAY = "2026-11-16";

    @Autowired DataSource dataSource;
    @LocalServerPort int port;

    AdminFixture a;
    StaffApi s;
    TimeApi t;
    TipApi tp;
    UUID merchant;
    UUID east;
    Session owner;
    UUID server;
    UUID pat;
    UUID sam;
    UUID policy;

    @BeforeEach
    void seed() {
        a = new AdminFixture(dataSource, port);
        s = new StaffApi(a);
        t = new TimeApi(a);
        tp = new TipApi(a);
        merchant = a.merchant();
        east = a.location(merchant);
        User o = a.user(merchant);
        a.grant(o, "OWNER", "MERCHANT", merchant);
        owner = a.session(o);
        server = s.job(owner, "Server", true, false, false, false, 900);
        pat = s.employee(owner, "Pat", server, east, null);
        sam = s.employee(owner, "Sam", server, east, null);
        a.db.sql("update employee_job set started_at = timestamptz '2026-01-01 00:00:00-05' where employee_id in (?, ?)")
                .params(pat, sam).update();
        policy = tp.policyId(owner, east, policy("HOURS", server, 1));
    }

    private JsonNode ok(HttpResponse<String> r, int status) {
        assertThat(r.statusCode()).as(r.body()).isEqualTo(status);
        return json(r);
    }

    private static Map<String, Long> shares(JsonNode pool) {
        Map<String, Long> out = new HashMap<>();
        pool.get("members").forEach(m -> out.put(m.get("employeeId").asString(), m.get("shareCents").asLong()));
        return out;
    }

    /** Pat works 6 hours and Sam 3 on the day, 900 cents of tips, closed: 600 and 300. Returns Pat's entry. */
    private UUID closedDay(String day) {
        UUID patEntry = t.added(owner, pat, server, east, day + "T10:00", day + "T16:00");
        t.added(owner, sam, server, east, day + "T16:00", day + "T19:00");
        tp.tip(east, day + "T12:00", 900);
        JsonNode first = ok(tp.close(owner, east, day, policy), 201);
        assertThat(shares(first)).containsExactlyInAnyOrderEntriesOf(Map.of(pat.toString(), 600L, sam.toString(), 300L));
        return patEntry;
    }

    @Test
    void lateTipGoesToAdjustmentPoolWithFrozenWeights() {
        closedDay(DAY);
        tp.tip(east, DAY + "T20:00", 301); // a tip adjust that synced after the close
        JsonNode preview = ok(tp.preview(owner, east, DAY), 200);
        assertThat(preview.get("tipsCents").asLong()).isEqualTo(301);
        assertThat(shares(preview)).containsExactlyInAnyOrderEntriesOf(Map.of(pat.toString(), 201L, sam.toString(), 100L));
        JsonNode second = ok(tp.close(owner, east, DAY, policy), 201);
        assertThat(second.get("seq").asInt()).isEqualTo(2);
        assertThat(shares(second)).isEqualTo(shares(preview));
        assertThat(a.count("select sum(m.share_cents) from tip_pool_member m join tip_pool p on p.id = m.pool_id"
                + " where p.location_id = ? and p.seq = 1", east)).as("first pool untouched").isEqualTo(900);
        assertThat(ok(tp.list(owner, east, DAY, DAY), 200).size()).isEqualTo(2);
        assertThat(tp.close(owner, east, DAY, policy).statusCode()).as("nothing new").isEqualTo(409);
    }

    @Test
    void refundAfterCloseRecordedNotClawedBack() {
        closedDay(DAY);
        a.db.sql("update payment set status = 'REFUNDED' where id = (select payment_id from tip_pool_payment p"
                + " join tip_pool t on t.id = p.pool_id where t.location_id = ?)").params(east).update();
        JsonNode preview = ok(tp.preview(owner, east, DAY), 200);
        assertThat(preview.get("refundedCents").asLong()).isEqualTo(900);
        assertThat(preview.get("tipsCents").asLong()).isZero();
        JsonNode second = ok(tp.close(owner, east, DAY, policy), 201);
        assertThat(second.get("refundedCents").asLong()).isEqualTo(900);
        assertThat(shares(second).values()).containsOnly(0L);
        assertThat(a.count("select count(*) from tip_pool_refund")).isEqualTo(1);
        assertThat(a.count("select sum(m.share_cents) from tip_pool_member m join tip_pool p on p.id = m.pool_id"
                + " where p.location_id = ? and p.seq = 1", east)).as("never clawed back").isEqualTo(900);
        assertThat(tp.close(owner, east, DAY, policy).statusCode()).as("refund recorded once").isEqualTo(409);
    }

    @Test
    void timeEditOnClosedDayRefused() {
        UUID patEntry = closedDay(DAY);
        assertThat(t.patch(owner, patEntry, obj().put("clockOut", ny(DAY + "T17:00").toString()).put("reason", "late"))
                .statusCode()).isEqualTo(409);
        assertThat(t.voidEntry(owner, patEntry, "mistake").statusCode()).isEqualTo(409);
        assertThat(t.add(owner, sam, server, east, ny(DAY + "T08:00"), ny(DAY + "T09:00"), "missed").statusCode()).isEqualTo(409);
        UUID next = t.added(owner, sam, server, east, "2026-11-17T10:00", "2026-11-17T12:00");
        assertThat(t.patch(owner, next, obj().put("clockIn", ny(DAY + "T23:00").toString()).put("reason", "earlier"))
                .statusCode()).as("moved into the closed day").isEqualTo(409);
        assertThat(t.patch(owner, next, obj().put("clockOut", ny("2026-11-17T13:00").toString()).put("reason", "later"))
                .statusCode()).isEqualTo(200);
    }

    @Test
    void tipRaisedAfterCloseGoesToAdjustment() {
        closedDay(DAY);
        a.db.sql("update payment set tip_cents = 1200, amount_cents = amount_cents + 300 where id = (select payment_id"
                + " from tip_pool_payment p join tip_pool t on t.id = p.pool_id where t.location_id = ?)").params(east).update();
        JsonNode second = ok(tp.close(owner, east, DAY, policy), 201);
        assertThat(second.get("tipsCents").asLong()).as("only the raise").isEqualTo(300);
        assertThat(shares(second)).containsExactlyInAnyOrderEntriesOf(Map.of(pat.toString(), 200L, sam.toString(), 100L));
        a.db.sql("update payment set tip_cents = 1000 where id = (select payment_id from tip_pool_payment p"
                + " join tip_pool t on t.id = p.pool_id where t.location_id = ? and t.seq = 1)").params(east).update();
        JsonNode third = ok(tp.close(owner, east, DAY, policy), 201);
        assertThat(third.get("refundedCents").asLong()).as("a cut is recorded like a refund").isEqualTo(200);
        assertThat(tp.close(owner, east, DAY, policy).statusCode()).isEqualTo(409);
    }

    @Test
    void memberBarredSinceCloseSkippedInAdjustment() {
        closedDay(DAY);
        a.db.sql("update employee set owner_equity_bps = 2500, owner_active_mgmt = true where id = ?").params(pat).update();
        tp.tip(east, DAY + "T20:00", 300);
        JsonNode second = ok(tp.close(owner, east, DAY, policy), 201);
        assertThat(shares(second)).containsExactlyInAnyOrderEntriesOf(Map.of(sam.toString(), 300L));
        assertThat(second.get("skipped").get(0).get("employeeId").asString()).isEqualTo(pat.toString());
    }

    @Test
    void shiftEndingAtMidnightBeforeClosedDayStillEditable() {
        UUID late = t.added(owner, sam, server, east, "2026-11-15T22:00", DAY + "T00:00");
        closedDay(DAY);
        assertThat(t.patch(owner, late, obj().put("clockIn", ny("2026-11-15T21:00").toString()).put("reason", "earlier"))
                .statusCode()).as("ends at midnight: does not touch the closed day").isEqualTo(200);
    }

    @Test
    void closeRacingTimeEditsNeverFails() throws Exception {
        UUID patEntry = t.added(owner, pat, server, east, DAY + "T10:00", DAY + "T16:00");
        t.added(owner, sam, server, east, DAY + "T16:00", DAY + "T19:00");
        tp.tip(east, DAY + "T12:00", 900);
        java.util.List<Integer> codes = new java.util.ArrayList<>();
        try (java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(4)) {
            java.util.List<java.util.concurrent.Future<Integer>> calls = new java.util.ArrayList<>();
            calls.add(pool.submit(() -> tp.close(owner, east, DAY, policy).statusCode()));
            for (int i = 0; i < 3; i++) {
                int minute = 10 + i;
                calls.add(pool.submit(() -> t.patch(owner, patEntry,
                        obj().put("clockOut", ny(DAY + "T16:" + minute).toString()).put("reason", "fix")).statusCode()));
            }
            for (java.util.concurrent.Future<Integer> f : calls) {
                codes.add(f.get());
            }
        }
        assertThat(codes).as(codes.toString()).containsOnly(200, 201, 409, 412);
    }

    @Test
    void offlinePunchInClosedDayKeptNotApplied() {
        String yesterday = LocalDate.now(ZoneId.of("America/New_York")).minusDays(1).toString();
        closedDay(yesterday);
        DeviceFixture d = new DeviceFixture(dataSource, port);
        DeviceFixture.Device dev = d.enrolledDevice(east);
        String token = s.staffToken(dev.token(), s.pin(owner, pat));
        a.db.sql("update staff_session set created_at = ?, expires_at = ? where token_hash = ?")
                .params(java.sql.Timestamp.from(ny(yesterday + "T19:30")), java.sql.Timestamp.from(ny(yesterday + "T23:30")),
                        AdminFixture.sha256(token))
                .update();
        Instant at = ny(yesterday + "T20:00");
        JsonNode r = ok(t.offline(dev.token(), UUID.randomUUID(), pat, "IN", null, at, at), 200);
        assertThat(r.get("applied").asBoolean()).as("the day's tips are closed").isFalse();
        assertThat(r.get("needsReview").asBoolean()).isTrue();
        assertThat(t.entries(pat)).isEqualTo(1);
    }
}
