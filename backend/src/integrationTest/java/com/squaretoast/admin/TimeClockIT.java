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
 * Slice B10: staff clock in and out, and take breaks, on the POS with their B9 staff session. A retried punch with the
 * same client id is the same punch. Nobody is clocked in twice, anywhere in the business. The entry keeps the wage and
 * minimum wage in force when it started, so a later raise never reprices it.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
class TimeClockIT {

    @Container @ServiceConnection
    static final PostgreSQLContainer PG = new PostgreSQLContainer("postgres:17-alpine");

    @Autowired DataSource dataSource;
    @LocalServerPort int port;

    AdminFixture a;
    StaffApi s;
    TimeApi t;
    DeviceFixture d;
    UUID merchant;
    UUID east;
    UUID west;
    Session owner;
    UUID server;
    UUID pat;
    String patPin;
    String eastDevice;
    String staff;

    @BeforeEach
    void seed() {
        a = new AdminFixture(dataSource, port);
        s = new StaffApi(a);
        t = new TimeApi(a);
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
        eastDevice = d.enrolledDevice(east).token();
        staff = s.staffToken(eastDevice, patPin);
    }

    private static UUID entryId(HttpResponse<String> r) {
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        return UUID.fromString(json(r).get("timeEntryId").asString());
    }

    @Test
    void punchInTwiceIsIdempotentByClientId() {
        UUID client = UUID.randomUUID();
        UUID first = entryId(t.punch(eastDevice, staff, "in", client, null));
        UUID again = entryId(t.punch(eastDevice, staff, "in", client, null));
        assertThat(again).isEqualTo(first);
        assertThat(t.entries(pat)).isEqualTo(1);
        assertThat(t.punch(eastDevice, staff, "in").statusCode()).as("a new punch while clocked in").isEqualTo(409);
    }

    @Test
    void sameClientIdDifferentBodyIs409() {
        UUID client = UUID.randomUUID();
        entryId(t.punch(eastDevice, staff, "in", client, null));
        assertThat(t.punch(eastDevice, staff, "out", client, null).statusCode()).isEqualTo(409);
        assertThat(t.openEntries(pat)).as("the reused id did not clock out").isEqualTo(1);
    }

    @Test
    void parallelClockInsGiveOneSuccess() throws Exception {
        List<Integer> codes = new ArrayList<>();
        try (ExecutorService pool = Executors.newFixedThreadPool(6)) {
            List<Future<Integer>> calls = new ArrayList<>();
            for (int i = 0; i < 6; i++) {
                calls.add(pool.submit(() -> t.punch(eastDevice, staff, "in").statusCode()));
            }
            for (Future<Integer> f : calls) {
                codes.add(f.get());
            }
        }
        assertThat(codes).as(codes.toString()).containsOnly(200, 409);
        assertThat(codes.stream().filter(c -> c == 200).count()).isEqualTo(1);
        assertThat(t.entries(pat)).isEqualTo(1);
    }

    @Test
    void cannotBeClockedInAtTwoStores() {
        s.assigned(owner, pat, server, west, null);
        String westDevice = d.enrolledDevice(west).token();
        String westStaff = s.staffToken(westDevice, patPin);
        entryId(t.punch(eastDevice, staff, "in"));
        assertThat(t.punch(westDevice, westStaff, "in").statusCode()).isEqualTo(409);
        entryId(t.punch(eastDevice, staff, "out"));
        assertThat(a.count("select count(*) from time_entry where employee_id = ? and location_id = ?", pat, east)).isEqualTo(1);
        entryId(t.punch(westDevice, westStaff, "in"));
        assertThat(a.count("select count(*) from time_entry where employee_id = ? and location_id = ?", pat, west))
                .as("the store comes from the device").isEqualTo(1);
    }

    @Test
    void needsJobWhenPersonHasSeveral() {
        UUID host = s.job(owner, "Host", 900);
        UUID hostHere = s.assigned(owner, pat, host, east, null);
        UUID cook = s.job(owner, "Cook", 1000);
        s.assigned(owner, pat, cook, west, null);
        assertThat(t.punch(eastDevice, staff, "in").statusCode()).as("which job?").isEqualTo(422);
        assertThat(t.punch(eastDevice, staff, "in", UUID.randomUUID(), cook).statusCode()).as("a job held at another store")
                .isEqualTo(422);
        UUID entry = entryId(t.punch(eastDevice, staff, "in", UUID.randomUUID(), host));
        assertThat(a.count("select count(*) from time_entry where id = ? and employee_job_id = ?", entry, hostHere)).isEqualTo(1);

        JsonNode status = json(t.status(eastDevice, staff));
        assertThat(status.get("openEntry").get("jobName").asString()).isEqualTo("Host");
        assertThat(status.get("jobs")).hasSize(2);
        assertThat(status.toString()).as("no wage on the POS").doesNotContain("wage");
    }

    @Test
    void needsLiveStaffSessionOnThisDevice() {
        String otherDevice = d.enrolledDevice(east).token();
        assertThat(t.punch(otherDevice, staff, "in").statusCode()).as("a staff token from another device").isEqualTo(401);
        assertThat(a.send("POST", "/device/time-clock/in", StaffApi.obj().put("clientId", UUID.randomUUID().toString()).toString(),
                null, null, eastDevice).statusCode()).as("no staff token").isEqualTo(401);
        assertThat(s.signOut(eastDevice, staff).statusCode()).isEqualTo(204);
        assertThat(t.punch(eastDevice, staff, "in").statusCode()).isEqualTo(401);
        assertThat(t.entries(pat)).isZero();
    }

    @Test
    void liveAtIgnored() {
        UUID entry = entryId(t.punch(eastDevice, staff, "in",
                StaffApi.obj().put("clientId", UUID.randomUUID().toString()).put("at", Instant.now().minus(Duration.ofHours(20)).toString())));
        Instant in = a.db.sql("select clock_in from time_entry where id = ?").params(entry)
                .query((rs, n) -> rs.getTimestamp(1).toInstant()).single();
        assertThat(Duration.between(in, Instant.now()).abs()).as("live punches use the server's clock")
                .isLessThan(Duration.ofMinutes(1));
    }

    @Test
    void endingJobWhileClockedInRefused() {
        entryId(t.punch(eastDevice, staff, "in"));
        UUID job = s.assignmentAt(pat, east);
        assertThat(s.endAssignment(owner, pat, job).statusCode()).as("clock them out first").isEqualTo(409);
        assertThat(a.call("POST", "/admin/employees/" + pat + "/archive", null, owner).statusCode()).isEqualTo(409);
        entryId(t.punch(eastDevice, staff, "out"));
        assertThat(s.endAssignment(owner, pat, job).statusCode()).isEqualTo(200);
    }

    @Test
    void breaksFollowTheEntry() {
        assertThat(t.punch(eastDevice, staff, "break/start").statusCode()).as("not clocked in").isEqualTo(409);
        UUID entry = entryId(t.punch(eastDevice, staff, "in"));
        entryId(t.punch(eastDevice, staff, "break/start"));
        assertThat(t.punch(eastDevice, staff, "break/start").statusCode()).as("already on a break").isEqualTo(409);
        assertThat(json(t.status(eastDevice, staff)).get("onBreak").asBoolean()).isTrue();
        entryId(t.punch(eastDevice, staff, "break/end"));
        assertThat(t.punch(eastDevice, staff, "break/end").statusCode()).as("no open break").isEqualTo(409);
        entryId(t.punch(eastDevice, staff, "break/start"));
        entryId(t.punch(eastDevice, staff, "out"));
        assertThat(a.count("select count(*) from time_break where time_entry_id = ? and ended_at is not null", entry))
                .as("clocking out ends the open break").isEqualTo(2);
        assertThat(json(t.status(eastDevice, staff)).get("openEntry").isNull()).isTrue();
    }

    @Test
    void breaksStayInsideTheirEntryAndNeverOverlap() {
        UUID entry = entryId(t.punch(eastDevice, staff, "in"));
        entryId(t.punch(eastDevice, staff, "out"));
        assertThatThrownBy(() -> a.db.sql("""
                insert into time_break(id, time_entry_id, started_at, ended_at)
                select gen_random_uuid(), id, clock_in - interval '1 minute', clock_in from time_entry where id = ?""")
                .params(entry).update()).as("before the entry").isInstanceOf(DataIntegrityViolationException.class);
        a.db.sql("update time_entry set clock_out = clock_in + interval '2 hours' where id = ?").params(entry).update();
        a.db.sql("""
                insert into time_break(id, time_entry_id, started_at, ended_at)
                select gen_random_uuid(), id, clock_in + interval '10 minutes', clock_in + interval '40 minutes' from time_entry where id = ?""")
                .params(entry).update();
        assertThatThrownBy(() -> a.db.sql("""
                insert into time_break(id, time_entry_id, started_at, ended_at)
                select gen_random_uuid(), id, clock_in + interval '30 minutes', clock_in + interval '50 minutes' from time_entry where id = ?""")
                .params(entry).update()).as("overlapping").isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void entryKeepsTheWageInForceWhenItStarted() {
        UUID entry = entryId(t.punch(eastDevice, staff, "in"));
        UUID job = s.assignmentAt(pat, east);
        HttpResponse<String> raise = a.callIfMatch("PATCH", "/admin/employees/" + pat + "/jobs/" + job,
                StaffApi.obj().put("wageCents", 1200).toString(), owner,
                "\"" + a.count("select version from employee_job where id = ?", job) + "\"");
        assertThat(raise.statusCode()).as(raise.body()).isEqualTo(200);
        assertThat(a.count("select count(*) from time_entry where id = ? and wage_cents = 900 and not tipped and min_wage_cents > 0",
                entry)).as("snapshot at clock-in").isEqualTo(1);
        assertThat(a.count("select count(*) from employee_job_rate where employee_job_id = ?", job))
                .as("the first wage and the raise are both kept").isEqualTo(2);
    }

    @Test
    void entryRowsStayInsideOneStore() {
        UUID westJob = s.assigned(owner, pat, server, west, null);
        UUID otherDevice = d.enrolledDevice(west).id();
        assertThatThrownBy(() -> a.db.sql("""
                insert into time_entry(id, employee_id, employee_job_id, location_id, clock_in, source, wage_cents, currency,
                                       tipped, min_wage_cents)
                values (gen_random_uuid(), ?, ?, ?, now(), 'ADMIN', 900, 'USD', false, 725)""")
                .params(pat, westJob, east).update()).as("the assignment is at another store")
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> a.db.sql("""
                insert into time_entry(id, employee_id, employee_job_id, location_id, device_id, clock_in, source, wage_cents,
                                       currency, tipped, min_wage_cents)
                values (gen_random_uuid(), ?, ?, ?, ?, now(), 'POS', 900, 'USD', false, 725)""")
                .params(pat, s.assignmentAt(pat, east), east, otherDevice).update()).as("a device at another store")
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    // --- B10 audit fixes ---

    @Test
    void liveOutOfLockedEntryIsFlagged() {
        UUID entry = entryId(t.punch(eastDevice, staff, "in"));
        a.db.sql("update time_entry set clock_in = now() - interval '3 days' where id = ?").params(entry).update();
        String yesterday = java.time.LocalDate.now(java.time.ZoneId.of("America/New_York")).minusDays(1).toString();
        assertThat(t.lockThrough(owner, yesterday).statusCode()).isEqualTo(200);
        entryId(t.punch(eastDevice, staff, "out"));
        assertThat(a.count("select count(*) from time_entry where id = ? and needs_review and clock_out is not null", entry))
                .as("the worker can still leave, but a manager must look").isEqualTo(1);
    }

    @Test
    void entryCannotOpenOnAnEndedJobOrArchivedPerson() {
        UUID host = s.job(owner, "Host", 900);
        UUID hostHere = s.assigned(owner, pat, host, east, null);
        assertThat(s.endAssignment(owner, pat, hostHere).statusCode()).isEqualTo(200);
        assertThatThrownBy(() -> a.db.sql("""
                insert into time_entry(id, employee_id, employee_job_id, location_id, clock_in, source, wage_cents, currency,
                                       tipped, min_wage_cents)
                values (gen_random_uuid(), ?, ?, ?, now(), 'POS', 900, 'USD', false, 725)""")
                .params(pat, hostHere, east).update()).as("the job has ended").isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void sameClientIdFromAnotherPersonIs409() {
        UUID sam = s.employee(owner, "Sam", server, east, null);
        String samStaff = s.staffToken(eastDevice, s.pin(owner, sam));
        UUID client = UUID.randomUUID();
        entryId(t.punch(eastDevice, staff, "in", client, null));
        assertThat(t.punch(eastDevice, samStaff, "in", client, null).statusCode())
                .as("never hand one person another's punch").isEqualTo(409);
        assertThat(t.entries(sam)).isZero();
    }
}
