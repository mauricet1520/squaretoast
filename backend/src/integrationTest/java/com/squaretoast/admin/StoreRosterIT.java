package com.squaretoast.admin;

import static com.squaretoast.admin.StaffApi.json;
import static com.squaretoast.admin.StaffApi.obj;
import static org.assertj.core.api.Assertions.assertThat;

import com.squaretoast.admin.AdminFixture.Session;
import com.squaretoast.admin.AdminFixture.User;
import java.net.http.HttpResponse;
import java.util.UUID;
import javax.sql.DataSource;
import org.jspecify.annotations.Nullable;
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
 * Slice B19c: who works at one store and which jobs exist, for picking a person on a missed shift and the jobs of a tip
 * rule. Names only, never wages, and only for someone who edits time, manages tips or reads labor at that store.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
class StoreRosterIT {

    @Container @ServiceConnection
    static final PostgreSQLContainer PG = new PostgreSQLContainer("postgres:17-alpine");

    @Autowired DataSource dataSource;
    @LocalServerPort int port;

    AdminFixture a;
    StaffApi s;
    UUID merchant;
    UUID east;
    UUID west;
    Session owner;
    UUID cook;
    UUID server;

    @BeforeEach
    void seed() {
        a = new AdminFixture(dataSource, port);
        s = new StaffApi(a);
        merchant = a.merchant();
        east = a.location(merchant);
        west = a.location(merchant);
        User o = a.user(merchant);
        a.grant(o, "OWNER", "MERCHANT", merchant);
        owner = a.session(o);
        cook = s.job(owner, "Cook", false, false, false, true, 1500);
        server = s.job(owner, "Server", true, false, false, false, 1500);
    }

    private HttpResponse<String> roster(@Nullable Session who, UUID store) {
        return a.call("GET", "/admin/stores/" + store + "/roster", null, who);
    }

    private Session with(String role, UUID store) {
        User u = a.user(merchant);
        a.grant(u, role, "LOCATION", store);
        return a.session(u);
    }

    @Test
    void openAssignmentsOnlyNoWages() {
        UUID pat = s.employee(owner, "Pat", cook, east, 1600L);
        UUID sam = s.employee(owner, "Sam", server, east, null);
        s.assigned(owner, sam, cook, east, null);
        UUID wes = s.employee(owner, "Wes", server, west, null);
        UUID gone = s.employee(owner, "Gone", server, east, null);
        assertThat(s.endAssignment(owner, gone, s.assignmentAt(gone, east)).statusCode()).isLessThan(300);

        HttpResponse<String> r = roster(owner, east);
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        assertThat(r.body()).doesNotContain("wage").doesNotContain("Wage").doesNotContain(wes.toString())
                .doesNotContain(gone.toString());
        JsonNode people = json(r).get("people");
        assertThat(people).hasSize(2);
        JsonNode samRow = people.valueStream().filter(p -> p.get("employeeId").asString().equals(sam.toString())).findFirst().orElseThrow();
        assertThat(samRow.get("displayName").asString()).isEqualTo("Sam");
        assertThat(samRow.get("jobs")).hasSize(2);
        assertThat(people.valueStream().anyMatch(p -> p.get("employeeId").asString().equals(pat.toString()))).isTrue();

        JsonNode jobs = json(r).get("jobs");
        JsonNode cookRow = jobs.valueStream().filter(j -> j.get("jobId").asString().equals(cook.toString())).findFirst().orElseThrow();
        assertThat(cookRow.get("name").asString()).isEqualTo("Cook");
        assertThat(cookRow.get("boh").asBoolean()).isTrue();
        assertThat(cookRow.get("tipped").asBoolean()).isFalse();
        assertThat(cookRow.has("manager")).isTrue();
        assertThat(cookRow.has("supervisor")).isTrue();
    }

    @Test
    void archivedJobNotListedForAPerson() {
        UUID bar = s.job(owner, "Bar", true, false, false, false, 1500);
        UUID ana = s.employee(owner, "Ana", server, east, null);
        s.assigned(owner, ana, bar, east, null);
        // An older row may still be open on a job archived since; the roster must not offer it.
        a.db.sql("update job set archived_at = now() where id = ?").params(bar).update();
        HttpResponse<String> r = roster(owner, east);
        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(r.body()).doesNotContain(bar.toString());
    }

    @Test
    void needsTimeTipsOrLaborAtThatStore() {
        s.employee(owner, "Pat", cook, east, null);
        assertThat(roster(with("SHIFT_LEAD", east), east).statusCode()).as("TIME_EDIT").isEqualTo(200);
        assertThat(roster(with("GM", east), east).statusCode()).isEqualTo(200);
        assertThat(roster(with("STAFF", east), east).statusCode()).isEqualTo(403);
        assertThat(roster(with("GM", west), east).statusCode()).as("a store the caller cannot see").isEqualTo(404);
        assertThat(roster(null, east).statusCode()).isEqualTo(401);
    }

    @Test
    void otherMerchantStoreIs404() {
        UUID other = a.merchant();
        UUID theirStore = a.location(other);
        assertThat(roster(owner, theirStore).statusCode()).isEqualTo(404);
        assertThat(roster(owner, UUID.randomUUID()).statusCode()).isEqualTo(404);
    }
}
