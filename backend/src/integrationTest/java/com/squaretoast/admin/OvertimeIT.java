package com.squaretoast.admin;

import static com.squaretoast.admin.StaffApi.json;
import static org.assertj.core.api.Assertions.assertThat;

import com.squaretoast.admin.AdminFixture.Session;
import com.squaretoast.admin.AdminFixture.User;
import com.squaretoast.testsupport.DeviceFixture;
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
 * Slice B10: the week's hours and pay preview. The workweek is the business's fixed Sunday-to-Sunday week in its own
 * time zone; hours at every store add up; past 40 the premium is half the weighted regular rate, with tipped time at
 * the store's full minimum wage. Short breaks are paid whatever the device said.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
class OvertimeIT {

    @Container @ServiceConnection
    static final PostgreSQLContainer PG = new PostgreSQLContainer("postgres:17-alpine");

    @Autowired DataSource dataSource;
    @LocalServerPort int port;

    static final long HOUR = 3600;

    AdminFixture a;
    StaffApi s;
    TimeApi t;
    UUID merchant;
    UUID east;
    UUID west;
    Session owner;
    UUID cook;
    UUID pat;

    @BeforeEach
    void seed() {
        a = new AdminFixture(dataSource, port);
        s = new StaffApi(a);
        t = new TimeApi(a);
        merchant = a.merchant();
        east = a.location(merchant);
        west = a.location(merchant);
        User o = a.user(merchant);
        a.grant(o, "OWNER", "MERCHANT", merchant);
        owner = a.session(o);
        cook = s.job(owner, "Cook", 1000);
        pat = s.employee(owner, "Pat", cook, east, null);
    }

    /** Five weekday shifts of {@code hours} hours from 10:00, Monday 2026-11-16 onwards. */
    private void weekdays(UUID person, UUID job, UUID store, int hours) {
        weekdays(person, job, store, 10, hours);
    }

    private void weekdays(UUID person, UUID job, UUID store, int from, int hours) {
        for (int day = 16; day <= 20; day++) {
            t.added(owner, person, job, store, "2026-11-%dT%02d:00".formatted(day, from),
                    "2026-11-%dT%02d:00".formatted(day, from + hours));
        }
    }

    @Test
    void workweekOvertimeOnFullMinimumWageNotCashWage() {
        a.db.sql("update location set uses_tip_credit = true where id = ?").params(east).update();
        UUID server = s.job(owner, "Server", true, false, false, false, 213);
        UUID sam = s.employee(owner, "Sam", server, east, null);
        weekdays(sam, server, east, 9);
        JsonNode row = t.weekRow(owner, east, "2026-11-15", sam);
        assertThat(row.get("workedSeconds").asLong()).isEqualTo(45 * HOUR);
        assertThat(row.get("overtimeSeconds").asLong()).isEqualTo(5 * HOUR);
        assertThat(row.get("regularRateCents").asLong()).as("the full minimum, not the $2.13 cash wage").isEqualTo(725);
        assertThat(row.get("totalCents").asLong()).isEqualTo(11_398);
    }

    @Test
    void hoursAtTwoStoresAddUp() {
        s.assigned(owner, pat, cook, west, null);
        weekdays(pat, cook, east, 5);
        weekdays(pat, cook, west, 16, 4);
        JsonNode row = t.weekRow(owner, east, "2026-11-15", pat);
        assertThat(row.get("workedSeconds").asLong()).isEqualTo(45 * HOUR);
        assertThat(row.get("overtimeSeconds").asLong()).isEqualTo(5 * HOUR);
        assertThat(row.get("totalCents").asLong()).isEqualTo(47_500);
    }

    @Test
    void twoStatesUseEachStoresMinimum() {
        a.db.sql("update location set uses_tip_credit = true where id = ?").params(east).update();
        a.db.sql("update location set state_code = 'CA' where id = ?").params(west).update();
        UUID server = s.job(owner, "Server", true, false, false, false, 213);
        UUID sam = s.employee(owner, "Sam", server, east, null);
        s.assigned(owner, sam, cook, west, 1690L);
        weekdays(sam, server, east, 4);
        weekdays(sam, cook, west, 16, 5);
        assertThat(t.weekRow(owner, east, "2026-11-15", sam).get("totalCents").asLong()).isEqualTo(49_663);
    }

    @Test
    void wageChangeDoesNotRepriceOldWeek() {
        weekdays(pat, cook, east, 2);
        assertThat(t.weekRow(owner, east, "2026-11-15", pat).get("totalCents").asLong()).isEqualTo(10_000);
        UUID job = s.assignmentAt(pat, east);
        assertThat(a.callIfMatch("PATCH", "/admin/employees/" + pat + "/jobs/" + job, StaffApi.obj().put("wageCents", 1500).toString(),
                owner, "\"" + a.count("select version from employee_job where id = ?", job) + "\"").statusCode()).isEqualTo(200);
        assertThat(t.weekRow(owner, east, "2026-11-15", pat).get("totalCents").asLong()).isEqualTo(10_000);
    }

    @Test
    void entrySpanningWeekBoundaryIsSplit() {
        weekdays(pat, cook, east, 7); // 35h
        t.added(owner, pat, cook, east, "2026-11-21T01:00", "2026-11-21T04:00"); // 38h
        t.added(owner, pat, cook, east, "2026-11-21T20:00", "2026-11-22T04:00"); // 4h before midnight, 4h after
        JsonNode first = t.weekRow(owner, east, "2026-11-15", pat);
        assertThat(first.get("workedSeconds").asLong()).isEqualTo(42 * HOUR);
        assertThat(first.get("overtimeSeconds").asLong()).isEqualTo(2 * HOUR);
        assertThat(t.weekRow(owner, east, "2026-11-22", pat).get("workedSeconds").asLong()).isEqualTo(4 * HOUR);
    }

    @Test
    void springForwardAndFallBackWeeks() {
        t.added(owner, pat, cook, east, "2026-11-01T00:00", "2026-11-01T04:00");
        assertThat(t.weekRow(owner, east, "2026-11-01", pat).get("workedSeconds").asLong()).as("the clock fell back an hour")
                .isEqualTo(5 * HOUR);
        t.added(owner, pat, cook, east, "2026-03-08T00:00", "2026-03-08T04:00");
        assertThat(t.weekRow(owner, east, "2026-03-08", pat).get("workedSeconds").asLong()).as("the clock sprang forward")
                .isEqualTo(3 * HOUR);
        assertThat(t.week(owner, east, "2026-11-02").statusCode()).as("a Monday is not a week start").isEqualTo(422);
    }

    @Test
    void exemptPersonSkipped() {
        UUID job = s.assignmentAt(pat, east);
        assertThat(a.callIfMatch("PATCH", "/admin/employees/" + pat + "/jobs/" + job,
                StaffApi.obj().put("overtimeExempt", true).toString(), owner,
                "\"" + a.count("select version from employee_job where id = ?", job) + "\"").statusCode()).isEqualTo(200);
        weekdays(pat, cook, east, 10);
        JsonNode row = t.weekRow(owner, east, "2026-11-15", pat);
        assertThat(row.get("exempt").asBoolean()).isTrue();
        assertThat(row.get("workedSeconds").asLong()).isEqualTo(50 * HOUR);
        assertThat(row.get("overtimeSeconds").asLong()).isZero();
    }

    @Test
    void breaksArePaidUnlessLongAndDeclared() {
        UUID mon = t.added(owner, pat, cook, east, "2026-11-16T10:00", "2026-11-16T19:00");
        t.breakIn(mon, "2026-11-16T12:00", "2026-11-16T12:20", true); // 20 min: paid whatever the flag
        UUID tue = t.added(owner, pat, cook, east, "2026-11-17T10:00", "2026-11-17T19:00");
        t.breakIn(tue, "2026-11-17T12:00", "2026-11-17T12:30", true); // 30 min declared: unpaid
        UUID wed = t.added(owner, pat, cook, east, "2026-11-18T10:00", "2026-11-18T19:00");
        t.breakIn(wed, "2026-11-18T12:00", "2026-11-18T12:30", false); // 30 min not declared: paid
        UUID thu = t.added(owner, pat, cook, east, "2026-11-19T10:00", "2026-11-19T19:00");
        t.breakIn(thu, "2026-11-19T12:00", "2026-11-19T12:25", true); // 25 min: paid, for review
        assertThat(t.weekRow(owner, east, "2026-11-15", pat).get("workedSeconds").asLong())
                .isEqualTo(36 * HOUR - 30 * 60);
        JsonNode list = json(t.list(owner, east, "2026-11-15", "2026-11-21"));
        assertThat(list.valueStream().filter(e -> e.get("needsReview").asBoolean()).map(e -> e.get("id").asString()).toList())
                .containsExactly(thu.toString());
    }

    @Test
    void openEntryBlocksPreviewAndOldOpenEntryIsFlagged() {
        String pin = s.pin(owner, pat);
        DeviceFixture d = new DeviceFixture(dataSource, port);
        String dev = d.enrolledDevice(east).token();
        String staff = s.staffToken(dev, pin);
        assertThat(t.punch(dev, staff, "in").statusCode()).isEqualTo(200);
        a.db.sql("update time_entry set clock_in = now() - interval '17 hours' where employee_id = ?").params(pat).update();
        String weekStart = a.db.sql("""
                select to_char(date_trunc('week', (now() - interval '17 hours') at time zone 'America/New_York' + interval '1 day')
                               - interval '1 day', 'YYYY-MM-DD')""").query(String.class).single();
        assertThat(t.week(owner, east, weekStart).statusCode()).as("someone is still clocked in this week").isEqualTo(409);
        String today = a.db.sql("select to_char(now() at time zone 'America/New_York', 'YYYY-MM-DD')").query(String.class).single();
        JsonNode list = json(t.list(owner, east, weekStart, today));
        assertThat(list.get(0).get("needsReview").asBoolean()).as("open over 16 hours").isTrue();
    }

    // --- B10 audit fixes ---

    @Test
    void tippedWorkerPaidAboveMinimumUsesTheirWage() {
        a.db.sql("update location set uses_tip_credit = true where id = ?").params(east).update();
        UUID server = s.job(owner, "Server", true, false, false, false, 213);
        UUID sam = s.employee(owner, "Sam", server, east, 900L);
        weekdays(sam, server, east, 9);
        JsonNode row = t.weekRow(owner, east, "2026-11-15", sam);
        assertThat(row.get("regularRateCents").asLong()).isEqualTo(900);
        assertThat(row.get("totalCents").asLong()).isEqualTo(42_750);
        assertThat(json(t.week(owner, east, "2026-11-15")).get("currency").asString()).isEqualTo("USD");
    }
}
