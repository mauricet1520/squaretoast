package com.squaretoast.admin;

import static com.squaretoast.admin.StaffApi.json;
import static com.squaretoast.admin.StaffApi.obj;
import static com.squaretoast.admin.TimeApi.ny;
import static org.assertj.core.api.Assertions.assertThat;

import com.squaretoast.admin.AdminFixture.Session;
import com.squaretoast.admin.AdminFixture.User;
import com.squaretoast.testsupport.DeviceFixture;
import java.net.http.HttpResponse;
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
 * Slice B10: managers fix time. Every add, change and void needs TIME_EDIT at the entry's store and a reason, and is
 * audited. Nobody edits their own time, nor time of someone with rights they lack. Entries on or before the business's
 * lock date are closed. Punches that did not fit wait in a review list.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
class TimeEditIT {

    @Container @ServiceConnection
    static final PostgreSQLContainer PG = new PostgreSQLContainer("postgres:17-alpine");

    @Autowired DataSource dataSource;
    @LocalServerPort int port;

    AdminFixture a;
    StaffApi s;
    TimeApi t;
    UUID merchant;
    UUID east;
    UUID west;
    Session owner;
    Session gm;
    User gmUser;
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
        gmUser = a.user(merchant);
        a.grant(gmUser, "GM", "LOCATION", east);
        gm = a.session(gmUser);
        cook = s.job(owner, "Cook", 1000);
        pat = s.employee(owner, "Pat", cook, east, null);
    }

    private Session sessionWith(String role, UUID store) {
        User u = a.user(merchant);
        a.grant(u, role, "LOCATION", store);
        return a.session(u);
    }

    @Test
    void editRequiresTimeEditAndIsAudited() {
        Session staff = sessionWith("STAFF", east);
        assertThat(t.add(staff, pat, cook, east, ny("2026-11-16T10:00"), ny("2026-11-16T18:00"), "forgot").statusCode())
                .isEqualTo(403);
        UUID entry = t.added(gm, pat, cook, east, "2026-11-16T10:00", "2026-11-16T18:00");
        assertThat(a.count("select count(*) from time_entry where id = ? and source = 'ADMIN'", entry)).isEqualTo(1);
        HttpResponse<String> fix = t.patch(gm, entry, obj().put("clockOut", ny("2026-11-16T17:30").toString()).put("reason", "left early"));
        assertThat(fix.statusCode()).as(fix.body()).isEqualTo(200);
        assertThat(t.patch(gm, entry, obj().put("clockOut", ny("2026-11-16T17:00").toString()).put("reason", "x")).statusCode())
                .isEqualTo(200);
        assertThat(a.callIfMatch("PATCH", "/admin/time-entries/" + entry, obj().put("reason", "stale").toString(), gm, "\"0\"")
                .statusCode()).as("stale If-Match").isEqualTo(412);

        JsonNode audit = AdminFixture.JSON.readTree(a.db.sql("""
                select jsonb_build_object('before', before, 'after', after)::text from audit_event
                where action = 'TIME_ENTRY_CHANGED' and entity_id = ? order by at, id limit 1""").params(entry).query(String.class).single());
        assertThat(audit.get("after").get("reason").asString()).isEqualTo("left early");
        assertThat(audit.get("before").get("clockOut").asString()).isNotEqualTo(audit.get("after").get("clockOut").asString());
        assertThat(a.count("select count(*) from audit_event where action = 'TIME_ENTRY_ADDED' and entity_id = ?", entry)).isEqualTo(1);
    }

    @Test
    void reasonRequired() {
        assertThat(t.add(gm, pat, cook, east, ny("2026-11-16T10:00"), ny("2026-11-16T18:00"), null).statusCode()).isEqualTo(422);
        assertThat(t.add(gm, pat, cook, east, ny("2026-11-16T10:00"), ny("2026-11-16T18:00"), "  ").statusCode()).isEqualTo(422);
        assertThat(t.add(gm, pat, cook, east, ny("2026-11-16T10:00"), ny("2026-11-16T18:00"), "x".repeat(201)).statusCode())
                .isEqualTo(422);
        UUID entry = t.added(gm, pat, cook, east, "2026-11-16T10:00", "2026-11-16T18:00");
        assertThat(t.voidEntry(gm, entry, null).statusCode()).isEqualTo(422);
        assertThat(t.add(gm, pat, cook, east, ny("2026-11-17T18:00"), ny("2026-11-17T10:00"), "backwards").statusCode())
                .as("out before in").isEqualTo(422);
    }

    @Test
    void overlappingEntryRefused() {
        t.added(gm, pat, cook, east, "2026-11-16T10:00", "2026-11-16T18:00");
        assertThat(t.add(gm, pat, cook, east, ny("2026-11-16T17:00"), ny("2026-11-16T20:00"), "double").statusCode()).isEqualTo(409);
    }

    @Test
    void cannotEditOwnTimeOrSomeoneWithMoreRights() {
        UUID gia = s.employee(owner, "Gia", cook, east, null);
        s.linkUser(owner, gia, gmUser);
        assertThat(t.add(gm, gia, cook, east, ny("2026-11-16T10:00"), ny("2026-11-16T18:00"), "me").statusCode())
                .as("your own time").isEqualTo(403);
        UUID giaEntry = t.added(owner, gia, cook, east, "2026-11-16T10:00", "2026-11-16T18:00");
        assertThat(t.patch(gm, giaEntry, obj().put("clockOut", ny("2026-11-16T20:00").toString()).put("reason", "me")).statusCode())
                .isEqualTo(403);
        assertThat(t.voidEntry(gm, giaEntry, "me").statusCode()).isEqualTo(403);

        User boss = a.user(merchant);
        a.grant(boss, "OWNER", "MERCHANT", merchant);
        UUID olive = s.employee(owner, "Olive", cook, east, null);
        s.linkUser(owner, olive, boss);
        assertThat(t.add(gm, olive, cook, east, ny("2026-11-16T10:00"), ny("2026-11-16T18:00"), "boss").statusCode())
                .as("the owner holds rights this GM lacks").isEqualTo(403);
    }

    @Test
    void lockedPeriodIs409() {
        UUID early = t.added(gm, pat, cook, east, "2026-11-18T10:00", "2026-11-18T18:00");
        assertThat(t.lockThrough(gm, "2026-11-21").statusCode()).as("merchant scope only").isEqualTo(403);
        assertThat(t.lockThrough(owner, "2026-11-21").statusCode()).isEqualTo(200);
        assertThat(a.count("select count(*) from audit_event where action = 'TIME_LOCK_CHANGED'")).isEqualTo(1);
        assertThat(t.add(gm, pat, cook, east, ny("2026-11-20T10:00"), ny("2026-11-20T18:00"), "late").statusCode()).isEqualTo(409);
        assertThat(t.patch(gm, early, obj().put("clockOut", ny("2026-11-18T17:00").toString()).put("reason", "x")).statusCode())
                .isEqualTo(409);
        assertThat(t.voidEntry(gm, early, "x").statusCode()).isEqualTo(409);
        UUID later = t.added(gm, pat, cook, east, "2026-11-23T10:00", "2026-11-23T18:00");
        assertThat(t.patch(gm, later, obj().put("clockIn", ny("2026-11-21T10:00").toString()).put("reason", "x")).statusCode())
                .as("moved into the locked period").isEqualTo(409);
    }

    @Test
    void voidKeepsRowAndDropsFromTotals() {
        UUID entry = t.added(gm, pat, cook, east, "2026-11-16T10:00", "2026-11-16T18:00");
        t.added(gm, pat, cook, east, "2026-11-17T10:00", "2026-11-17T12:00");
        assertThat(t.weekRow(owner, east, "2026-11-15", pat).get("workedSeconds").asLong()).isEqualTo(10 * 3600);
        assertThat(t.voidEntry(gm, entry, "duplicate").statusCode()).isEqualTo(200);
        assertThat(t.voidEntry(gm, entry, "again").statusCode()).isEqualTo(409);
        assertThat(a.count("select count(*) from time_entry where id = ? and voided_at is not null and void_reason = 'duplicate'", entry))
                .isEqualTo(1);
        assertThat(t.weekRow(owner, east, "2026-11-15", pat).get("workedSeconds").asLong()).isEqualTo(2 * 3600);
        assertThat(a.count("select count(*) from audit_event where action = 'TIME_ENTRY_VOIDED' and entity_id = ?", entry)).isEqualTo(1);
    }

    @Test
    void wagesHiddenWithoutWageEdit() {
        t.added(gm, pat, cook, east, "2026-11-16T10:00", "2026-11-16T18:00");
        Session lead = sessionWith("SHIFT_LEAD", east);
        HttpResponse<String> mine = t.list(lead, east, "2026-11-15", "2026-11-21");
        assertThat(mine.statusCode()).isEqualTo(200);
        assertThat(json(mine)).hasSize(1);
        assertThat(mine.body()).doesNotContain("wageCents");
        assertThat(t.list(gm, east, "2026-11-15", "2026-11-21").body()).contains("\"wageCents\":1000");
        HttpResponse<String> week = t.week(lead, east, "2026-11-15");
        assertThat(week.statusCode()).as("hours need REPORTS_LABOR").isEqualTo(403);
        assertThat(t.list(sessionWith("STAFF", east), east, "2026-11-15", "2026-11-21").statusCode()).isEqualTo(403);
    }

    @Test
    void otherStoreEntryIs404() {
        s.assigned(owner, pat, cook, west, null);
        UUID westEntry = t.added(owner, pat, cook, west, "2026-11-16T10:00", "2026-11-16T18:00");
        assertThat(t.patch(gm, westEntry, obj().put("reason", "x")).statusCode()).isEqualTo(404);
        assertThat(t.voidEntry(gm, westEntry, "x").statusCode()).isEqualTo(404);
        assertThat(t.list(gm, west, "2026-11-15", "2026-11-21").statusCode()).isEqualTo(404);
        assertThat(t.add(gm, pat, cook, west, ny("2026-11-17T10:00"), ny("2026-11-17T18:00"), "x").statusCode()).isEqualTo(404);

        UUID other = a.merchant();
        User o2 = a.user(other);
        a.grant(o2, "OWNER", "MERCHANT", other);
        assertThat(t.voidEntry(a.session(o2), westEntry, "x").statusCode()).as("another business").isEqualTo(404);
    }

    @Test
    void managerClosesOpenEntryThenJobCanEnd() {
        String pin = s.pin(owner, pat);
        DeviceFixture d = new DeviceFixture(dataSource, port);
        String dev = d.enrolledDevice(east).token();
        String staff = s.staffToken(dev, pin);
        UUID entry = UUID.fromString(json(t.punch(dev, staff, "in")).get("timeEntryId").asString());
        UUID job = s.assignmentAt(pat, east);
        assertThat(s.endAssignment(owner, pat, job).statusCode()).isEqualTo(409);
        HttpResponse<String> close = t.patch(gm, entry, obj().put("clockOut", Instant.now().toString()).put("reason", "walked out"));
        assertThat(close.statusCode()).as(close.body()).isEqualTo(200);
        assertThat(s.endAssignment(owner, pat, job).statusCode()).isEqualTo(200);
    }

    @Test
    void punchesForReviewAreListedAndResolved() {
        String pin = s.pin(owner, pat);
        DeviceFixture d = new DeviceFixture(dataSource, port);
        DeviceFixture.Device dev = d.enrolledDevice(east);
        s.staffToken(dev.token(), pin);
        Instant now = Instant.now();
        assertThat(json(t.offline(dev.token(), UUID.randomUUID(), pat, "OUT", null, now, now)).get("needsReview").asBoolean()).isTrue();
        HttpResponse<String> list = a.call("GET", "/admin/punches?location=" + east, null, gm);
        assertThat(list.statusCode()).isEqualTo(200);
        assertThat(json(list)).hasSize(1);
        String id = json(list).get(0).get("id").asString();
        assertThat(json(list).get(0).get("reviewReason").asString()).isEqualTo("no open entry to close");
        assertThat(a.call("POST", "/admin/punches/" + id + "/resolve", obj().put("reason", "added by hand").toString(), gm)
                .statusCode()).isEqualTo(200);
        assertThat(json(a.call("GET", "/admin/punches?location=" + east, null, gm))).isEmpty();
        assertThat(a.call("GET", "/admin/punches?location=" + west, null, gm).statusCode()).isEqualTo(404);
    }

    @Test
    void listFiltersByPersonAndReview() {
        UUID sam = s.employee(owner, "Sam", cook, east, null);
        UUID patEntry = t.added(gm, pat, cook, east, "2026-11-16T10:00", "2026-11-16T18:00");
        t.added(gm, sam, cook, east, "2026-11-16T10:00", "2026-11-16T18:00");
        a.db.sql("update time_entry set needs_review = true, review_reason = 'odd' where id = ?").params(patEntry).update();
        String base = "/admin/time-entries?location=" + east + "&from=2026-11-15&to=2026-11-21";
        assertThat(json(a.call("GET", base + "&employee=" + sam, null, gm))).hasSize(1);
        JsonNode review = json(a.call("GET", base + "&needsReview=true", null, gm));
        assertThat(review).hasSize(1);
        assertThat(review.get(0).get("id").asString()).isEqualTo(patEntry.toString());
    }
}
