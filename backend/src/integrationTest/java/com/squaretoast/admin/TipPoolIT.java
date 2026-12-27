package com.squaretoast.admin;

import static com.squaretoast.admin.StaffApi.json;
import static com.squaretoast.admin.TimeApi.ny;
import static com.squaretoast.admin.TipApi.policy;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.squaretoast.admin.AdminFixture.Session;
import com.squaretoast.admin.AdminFixture.User;
import com.squaretoast.testsupport.DeviceFixture;
import java.net.http.HttpResponse;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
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
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;

/**
 * Slice B11: a store's tips for a day are split by the hours worked that day on the receiving jobs. The day runs from
 * local midnight to midnight; a shift across midnight counts to both days. The preview and the close run the same code,
 * so they agree to the cent. A closed pool is payroll history and never changes.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
class TipPoolIT {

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
        backdate(pat);
        backdate(sam);
    }

    /** Hired at the start of the year, so past days fall inside the job. */
    private void backdate(UUID person) {
        a.db.sql("update employee_job set started_at = timestamptz '2026-01-01 00:00:00-05' where employee_id = ?").params(person)
                .update();
    }

    private Session sessionWith(String role, UUID store) {
        User u = a.user(merchant);
        a.grant(u, role, "LOCATION", store);
        return a.session(u);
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

    private void work(UUID person, UUID job, String localIn, String localOut) {
        t.added(owner, person, job, east, localIn, localOut);
    }

    @Test
    void previewMatchesCloseToTheCent() {
        UUID policy = tp.policyId(owner, east, policy("HOURS", server, 1));
        work(pat, server, DAY + "T10:00", DAY + "T16:00");
        work(sam, server, DAY + "T16:00", DAY + "T19:00");
        tp.tip(east, DAY + "T12:00", 600);
        tp.tip(east, DAY + "T18:00", 401);
        JsonNode preview = ok(tp.preview(owner, east, DAY), 200);
        assertThat(preview.get("tipsCents").asLong()).isEqualTo(1001);
        assertThat(preview.get("currency").asString()).isEqualTo("USD");
        assertThat(shares(preview)).containsExactlyInAnyOrderEntriesOf(Map.of(pat.toString(), 667L, sam.toString(), 334L));
        JsonNode closed = ok(tp.close(owner, east, DAY, policy), 201);
        assertThat(shares(closed)).isEqualTo(shares(preview));
        assertThat(closed.get("seq").asInt()).isEqualTo(1);
        UUID pool = UUID.fromString(closed.get("poolId").asString());
        assertThat(a.count("select sum(share_cents) from tip_pool_member where pool_id = ?", pool)).isEqualTo(1001);
        assertThat(a.count("select count(*) from tip_pool where id = ? and closed_at is not null and tips_cents = 1001", pool))
                .isEqualTo(1);
        assertThat(a.count("select count(*) from audit_event where merchant_id = ? and action = 'TIP_POOL_CLOSED'", merchant))
                .isEqualTo(1);
        JsonNode listed = ok(tp.list(owner, east, DAY, DAY), 200);
        assertThat(listed.size()).isEqualTo(1);
        assertThat(shares(listed.get(0))).isEqualTo(shares(preview));
    }

    @Test
    void hoursAndPointsWeights() {
        UUID busser = s.job(owner, "Busser", true, false, false, false, 900);
        UUID bo = s.employee(owner, "Bo", busser, east, null);
        backdate(bo);
        tp.policyId(owner, east, policy("POINTS", server, 10, busser, 5));
        work(pat, server, DAY + "T10:00", DAY + "T14:00");
        work(bo, busser, DAY + "T10:00", DAY + "T14:00");
        tp.tip(east, DAY + "T12:00", 900);
        JsonNode preview = ok(tp.preview(owner, east, DAY), 200);
        assertThat(shares(preview)).containsExactlyInAnyOrderEntriesOf(Map.of(pat.toString(), 600L, bo.toString(), 300L));
    }

    @Test
    void midnightShiftSplitsAcrossDays() {
        UUID policy = tp.policyId(owner, east, policy("HOURS", server, 1));
        work(pat, server, DAY + "T22:00", "2026-11-17T02:00");
        work(sam, server, DAY + "T18:00", DAY + "T22:00");
        tp.tip(east, DAY + "T21:00", 300);
        tp.tip(east, "2026-11-17T01:00", 100);
        JsonNode first = ok(tp.close(owner, east, DAY, policy), 201);
        assertThat(shares(first)).containsExactlyInAnyOrderEntriesOf(Map.of(pat.toString(), 100L, sam.toString(), 200L));
        JsonNode second = ok(tp.close(owner, east, "2026-11-17", policy), 201);
        assertThat(shares(second)).containsExactlyInAnyOrderEntriesOf(Map.of(pat.toString(), 100L));
        assertThat(second.get("members").get(0).get("seconds").asLong()).isEqualTo(7200);
    }

    @Test
    void dstDayHas23Hours() {
        tp.policyId(owner, east, policy("HOURS", server, 1));
        work(pat, server, "2026-03-08T00:00", "2026-03-08T05:00"); // clocks jump 2:00 -> 3:00: four real hours
        work(sam, server, "2026-03-08T10:00", "2026-03-08T14:00");
        tp.tip(east, "2026-03-08T12:00", 800);
        JsonNode preview = ok(tp.preview(owner, east, "2026-03-08"), 200);
        assertThat(shares(preview)).containsExactlyInAnyOrderEntriesOf(Map.of(pat.toString(), 400L, sam.toString(), 400L));
    }

    @Test
    void guestOrderTipsCountedRefundedAndPendingLeftOut() {
        tp.policyId(owner, east, policy("HOURS", server, 1));
        work(pat, server, DAY + "T10:00", DAY + "T16:00");
        tp.tip(east, DAY + "T12:00", 100);
        tp.tip(east, DAY + "T13:00", null, 250, "SUCCEEDED");
        tp.tip(east, DAY + "T13:00", DAY, 1000, "REFUNDED");
        tp.tip(east, DAY + "T13:00", DAY, 1000, "PENDING");
        tp.tip(east, DAY + "T13:00", DAY, 1000, "FAILED");
        tp.tip(east, "2026-11-15T13:00", 1000);
        JsonNode preview = ok(tp.preview(owner, east, DAY), 200);
        assertThat(preview.get("tipsCents").asLong()).isEqualTo(350);
    }

    @Test
    void voidedEntryAndZeroWeightLeftOut() {
        tp.policyId(owner, east, policy("HOURS", server, 1));
        work(pat, server, DAY + "T10:00", DAY + "T16:00");
        UUID voided = t.added(owner, sam, server, east, DAY + "T10:00", DAY + "T16:00");
        assertThat(t.voidEntry(owner, voided, "duplicate").statusCode()).isEqualTo(200);
        UUID host = s.job(owner, "Host", 1200);
        UUID hal = s.employee(owner, "Hal", host, east, null);
        backdate(hal);
        work(hal, host, DAY + "T10:00", DAY + "T16:00"); // works, but not on a receiving job
        tp.tip(east, DAY + "T12:00", 500);
        JsonNode preview = ok(tp.preview(owner, east, DAY), 200);
        assertThat(shares(preview)).containsExactlyInAnyOrderEntriesOf(Map.of(pat.toString(), 500L));
    }

    @Test
    void ownerSupervisorAndServerShiftLeadSkippedWithReason() {
        UUID lead = s.job(owner, "Shift lead", true, false, true, false, 1500);
        UUID lee = s.employee(owner, "Lee", server, east, null);
        s.assigned(owner, lee, lead, east, null);
        backdate(lee);
        UUID ola = s.employee(owner, "Ola", server, east, null);
        backdate(ola);
        a.db.sql("update employee set owner_equity_bps = 2500, owner_active_mgmt = true where id = ?").params(ola).update();
        UUID policy = tp.policyId(owner, east, policy("HOURS", server, 1));
        work(pat, server, DAY + "T10:00", DAY + "T14:00");
        work(lee, server, DAY + "T10:00", DAY + "T14:00");
        work(ola, server, DAY + "T10:00", DAY + "T14:00");
        tp.tip(east, DAY + "T12:00", 400);
        JsonNode preview = ok(tp.preview(owner, east, DAY), 200);
        assertThat(shares(preview)).containsExactlyInAnyOrderEntriesOf(Map.of(pat.toString(), 400L));
        Map<String, String> skipped = new HashMap<>();
        preview.get("skipped").forEach(k -> skipped.put(k.get("employeeId").asString(), k.get("reason").asString()));
        assertThat(skipped).containsOnlyKeys(lee.toString(), ola.toString());
        assertThat(skipped.get(lee.toString())).containsIgnoringCase("supervisor");
        assertThat(skipped.get(ola.toString())).containsIgnoringCase("owner");
        assertThat(shares(ok(tp.close(owner, east, DAY, policy), 201))).isEqualTo(shares(preview));
    }

    @Test
    void missedFirstShiftBeforeStartStillPaid() {
        UUID nia = s.employee(owner, "Nia", server, east, null); // hired today; her first shift was added late
        UUID policy = tp.policyId(owner, east, policy("HOURS", server, 1));
        work(nia, server, DAY + "T10:00", DAY + "T14:00");
        tp.tip(east, DAY + "T12:00", 400);
        assertThat(shares(ok(tp.close(owner, east, DAY, policy), 201)))
                .containsExactlyInAnyOrderEntriesOf(Map.of(nia.toString(), 400L));
    }

    @Test
    void closeRefusedUntilTheDayIsSettled() {
        UUID policy = tp.policyId(owner, east, policy("HOURS", server, 1));
        String today = LocalDate.now(ZoneId.of("America/New_York")).toString();
        assertThat(tp.close(owner, east, today, policy).statusCode()).as("day not over").isEqualTo(409);
        tp.tip(east, DAY + "T12:00", 400);
        assertThat(tp.close(owner, east, DAY, policy).statusCode()).as("nobody worked").isEqualTo(409);
        work(pat, server, DAY + "T10:00", DAY + "T14:00");
        // a forgotten clock-out: managers cannot add open entries (B10), so the POS left this one open
        UUID openId = t.added(owner, sam, server, east, DAY + "T20:00", DAY + "T21:00");
        a.db.sql("update time_entry set clock_out = null where id = ?").params(openId).update();
        assertThat(tp.close(owner, east, DAY, policy).statusCode()).as("open entry").isEqualTo(409);
        assertThat(t.patch(owner, openId, StaffApi.obj().put("clockOut", ny(DAY + "T23:00").toString()).put("reason", "closed"))
                .statusCode()).isEqualTo(200);
        a.db.sql("update time_entry set needs_review = true, review_reason = 'test' where id = ?").params(openId).update();
        assertThat(tp.close(owner, east, DAY, policy).statusCode()).as("needs review").isEqualTo(409);
        a.db.sql("update time_entry set needs_review = false where id = ?").params(openId).update();
        assertThat(tp.close(owner, east, DAY, policy).statusCode()).isEqualTo(201);
    }

    @Test
    void stalePolicyOrInvalidPolicyRefused() {
        UUID host = s.job(owner, "Host", 1200);
        UUID first = tp.policyId(owner, east, policy("HOURS", server, 1));
        UUID second = tp.policyId(owner, east, policy("HOURS", server, 1, host, 1));
        work(pat, server, DAY + "T10:00", DAY + "T14:00");
        tp.tip(east, DAY + "T12:00", 400);
        assertThat(tp.close(owner, east, DAY, first).statusCode()).as("not the rule in force").isEqualTo(409);
        a.db.sql("update location set uses_tip_credit = true where id = ?").params(east).update();
        assertThat(tp.preview(owner, east, DAY).statusCode()).as("untipped job at a tip-credit store").isEqualTo(409);
        assertThat(tp.close(owner, east, DAY, second).statusCode()).isEqualTo(409);
    }

    @Test
    void parallelClosesGiveOne() throws Exception {
        UUID policy = tp.policyId(owner, east, policy("HOURS", server, 1));
        work(pat, server, DAY + "T10:00", DAY + "T14:00");
        tp.tip(east, DAY + "T12:00", 400);
        List<Integer> codes = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(4)) {
            List<Future<Integer>> calls = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                calls.add(pool.submit(() -> tp.close(owner, east, DAY, policy).statusCode()));
            }
            for (Future<Integer> f : calls) {
                codes.add(f.get());
            }
        }
        assertThat(codes).as(codes.toString()).containsOnly(201, 409);
        assertThat(codes.stream().filter(c -> c == 201).count()).isEqualTo(1);
        assertThat(a.count("select count(*) from tip_pool where location_id = ?", east)).isEqualTo(1);
    }

    @Test
    void closedPoolIsFrozenAndNoTipPooledTwice() {
        UUID policy = tp.policyId(owner, east, policy("HOURS", server, 1));
        work(pat, server, DAY + "T10:00", DAY + "T14:00");
        UUID p1 = tp.tip(east, DAY + "T12:00", 300);
        UUID p2 = tp.tip(east, DAY + "T13:00", 100);
        UUID pool = UUID.fromString(ok(tp.close(owner, east, DAY, policy), 201).get("poolId").asString());
        assertThat(tp.close(owner, east, DAY, policy).statusCode()).as("nothing new to pool").isEqualTo(409);
        assertThat(a.count("select count(*) from tip_pool_payment where pool_id = ? and payment_id in (?, ?)", pool, p1, p2))
                .isEqualTo(2);
        assertThatThrownBy(() -> a.db.sql("update tip_pool_member set share_cents = 0 where pool_id = ?").params(pool).update())
                .hasMessageContaining("closed");
        assertThatThrownBy(() -> a.db.sql("delete from tip_pool_payment where pool_id = ?").params(pool).update())
                .hasMessageContaining("closed");
    }

    @Test
    void permissionsAndScope() {
        tp.policyId(owner, east, policy("HOURS", server, 1));
        UUID policy = tp.policyId(owner, east, policy("HOURS", server, 1));
        work(pat, server, DAY + "T10:00", DAY + "T14:00");
        tp.tip(east, DAY + "T12:00", 400);
        Session lead = sessionWith("SHIFT_LEAD", east);
        assertThat(tp.preview(lead, east, DAY).statusCode()).isEqualTo(403);
        assertThat(tp.close(lead, east, DAY, policy).statusCode()).isEqualTo(403);
        UUID west = a.location(merchant);
        Session westGm = sessionWith("GM", west);
        assertThat(tp.preview(westGm, east, DAY).statusCode()).isEqualTo(404);
        assertThat(tp.close(westGm, east, DAY, policy).statusCode()).isEqualTo(404);
        assertThat(tp.list(westGm, east, DAY, DAY).statusCode()).isEqualTo(404);
        assertThat(tp.preview(owner, east, "16-11-2026").statusCode()).isEqualTo(400);
        assertThat(tp.preview(sessionWith("GM", east), east, DAY).statusCode()).isEqualTo(200);
    }

    /** The shift behind an unplaced punch cannot be added once the day is closed, so the close waits for a manager. */
    @Test
    void closeRefusedWhileOfflinePunchUnresolved() {
        UUID policy = tp.policyId(owner, east, policy("HOURS", server, 1));
        work(pat, server, DAY + "T10:00", DAY + "T16:00");
        tp.tip(east, DAY + "T12:00", 1000);
        DeviceFixture d = new DeviceFixture(dataSource, port);
        DeviceFixture.Device dev = d.enrolledDevice(east);
        s.staffToken(dev.token(), s.pin(owner, sam));
        a.db.sql("update staff_session set created_at = timestamptz '2026-11-01 00:00:00-05' where employee_id = ?").params(sam).update();
        // one unplaced clock-out that day, and one the day before, which is no business of this day's close
        for (java.time.Instant out : List.of(TimeApi.ny(DAY + "T15:00"), TimeApi.ny("2026-11-15T15:00"))) {
            JsonNode r = ok(t.offline(dev.token(), UUID.randomUUID(), sam, "OUT", null, out, out), 200);
            assertThat(r.get("applied").asBoolean()).isFalse();
        }

        assertThat(ok(tp.preview(owner, east, DAY), 200).get("warnings").valueStream().map(JsonNode::asString))
                .containsExactly("Sam has an offline punch to review");
        assertThat(tp.close(owner, east, DAY, policy).statusCode()).isEqualTo(409);

        work(sam, server, DAY + "T09:00", DAY + "T15:00");
        UUID punch = a.db.sql("select id from punch where employee_id = ? and at = ?")
                .params(sam, java.sql.Timestamp.from(TimeApi.ny(DAY + "T15:00"))).query(UUID.class).single();
        ok(a.call("POST", "/admin/punches/" + punch + "/resolve", "{\"reason\":\"shift added\"}", owner), 200);
        assertThat(shares(ok(tp.close(owner, east, DAY, policy), 201)))
                .containsOnly(Map.entry(pat.toString(), 500L), Map.entry(sam.toString(), 500L));
    }
}
