package com.squaretoast.admin;

import static com.squaretoast.admin.StaffApi.json;
import static com.squaretoast.admin.StaffApi.obj;
import static org.assertj.core.api.Assertions.assertThat;

import com.squaretoast.admin.AdminFixture.Session;
import com.squaretoast.admin.AdminFixture.User;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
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
 * Slice B9: one person, many jobs at many stores, a wage for each. A manager sees and changes only the assignments at
 * stores they manage; other stores show only as a count. Wages need WAGE_EDIT; owner fields need MERCHANT scope.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
class EmployeeJobIT {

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
        server = s.job(owner, "Server", true, false, false, false, 213);
    }

    private Session sessionWith(String role, String scopeKind, UUID scopeId) {
        User u = a.user(merchant);
        a.grant(u, role, scopeKind, scopeId);
        return a.session(u);
    }

    private static List<String> jobStores(JsonNode employee) {
        List<String> out = new ArrayList<>();
        employee.get("jobs").forEach(j -> out.add(j.get("locationId").asString()));
        return out;
    }

    @Test
    void onePersonTwoLocationsTwoWages() {
        UUID pat = s.employee(owner, "Pat", server, east, 800L);
        s.assigned(owner, pat, server, west, 950L);

        HttpResponse<String> got = s.getEmployee(owner, pat);
        assertThat(got.statusCode()).isEqualTo(200);
        JsonNode e = json(got);
        assertThat(e.get("displayName").asString()).isEqualTo("Pat");
        assertThat(jobStores(e)).containsExactlyInAnyOrder(east.toString(), west.toString());
        List<Long> wages = new ArrayList<>();
        e.get("jobs").forEach(j -> {
            wages.add(j.get("wageCents").asLong());
            assertThat(j.get("currency").asString()).isEqualTo("USD");
            assertThat(j.get("jobName").asString()).isEqualTo("Server");
        });
        assertThat(wages).containsExactlyInAnyOrder(800L, 950L);
        assertThat(a.count("select count(*) from employee where id = ?", pat)).as("one person, not two").isEqualTo(1);
    }

    @Test
    void otherStoresShowOnlyAsACount() {
        UUID pat = s.employee(owner, "Pat", server, east, 800L);
        s.assigned(owner, pat, server, west, 950L);
        Session eastGm = sessionWith("GM", "LOCATION", east);

        JsonNode e = json(s.getEmployee(eastGm, pat));
        assertThat(jobStores(e)).containsExactly(east.toString());
        assertThat(e.get("otherStores").asInt()).isEqualTo(1);
        assertThat(s.getEmployee(eastGm, pat).body()).as("the other store, its job and its wage never show")
                .doesNotContain(west.toString()).doesNotContain("\"wageCents\":950");

        JsonNode list = json(a.call("GET", "/admin/employees", null, eastGm));
        assertThat(list).hasSize(1);
        assertThat(list.get(0).get("otherStores").asInt()).isEqualTo(1);

        UUID westOnly = s.employee(owner, "Sam", server, west, 750L);
        assertThat(s.getEmployee(eastGm, westOnly).statusCode()).as("not one of mine: 404, not 403").isEqualTo(404);
    }

    @Test
    void gmCannotAddJobAtOtherStore() {
        UUID pat = s.employee(owner, "Pat", server, east, 800L);
        Session eastGm = sessionWith("GM", "LOCATION", east);
        assertThat(s.assign(eastGm, pat, server, west, 800L).statusCode()).isEqualTo(403);
        UUID westJob = s.assigned(owner, pat, server, west, 950L);
        assertThat(s.endAssignment(eastGm, pat, westJob).statusCode()).as("hidden from this GM").isEqualTo(404);
        UUID host = s.job(owner, "Host", true, false, false, false, 213);
        assertThat(s.assign(eastGm, pat, host, east, 850L).statusCode()).as("a second job at my store is fine")
                .isEqualTo(201);
    }

    @Test
    void gmCreatesPersonOnlyWithAJobAtTheirStore() {
        Session eastGm = sessionWith("GM", "LOCATION", east);
        assertThat(s.createEmployee(eastGm, obj().put("displayName", "Lee")).statusCode())
                .as("a person with no job would vanish from this GM's view").isEqualTo(422);
        assertThat(s.createEmployee(eastGm, obj().put("displayName", "Lee").set("job", StaffApi.firstJob(server, west, 750L)))
                .statusCode()).isEqualTo(403);
        UUID lee = s.employee(eastGm, "Lee", server, east, 750L);
        assertThat(s.getEmployee(eastGm, lee).statusCode()).isEqualTo(200);

        HttpResponse<String> bare = s.createEmployee(owner, obj().put("displayName", "Kim"));
        assertThat(bare.statusCode()).as("the owner sees everyone, so may create a person with no job yet").isEqualTo(201);
    }

    @Test
    void wagesNeedWageEdit() {
        UUID pat = s.employee(owner, "Pat", server, east, 800L);
        UUID assignment = s.assignmentAt(pat, east);
        Session lead = sessionWith("SHIFT_LEAD", "LOCATION", east);
        // A shift lead has no STAFF_MANAGE, so sees nobody; give a custom role with STAFF_MANAGE but no WAGE_EDIT.
        UUID role = UUID.randomUUID();
        a.db.sql("insert into role(id, merchant_id, name) values (?, ?, 'Team lead')").params(role, merchant).update();
        a.db.sql("insert into role_permission(role_id, permission) values (?, 'STAFF_MANAGE')").params(role).update();
        User t = a.user(merchant);
        a.db.sql("insert into role_grant(id, user_id, role_id, scope_kind, scope_id) values (?, ?, ?, 'LOCATION', ?)")
                .params(UUID.randomUUID(), t.id(), role, east).update();
        Session team = a.session(t);

        assertThat(s.getEmployee(lead, pat).statusCode()).isEqualTo(404);
        JsonNode e = json(s.getEmployee(team, pat));
        assertThat(e.get("jobs").get(0).has("wageCents")).as("no WAGE_EDIT, no wage shown").isFalse();
        assertThat(s.assign(team, pat, server, east, 850L).statusCode()).isEqualTo(403);
        UUID host = s.job(owner, "Host", 900);
        HttpResponse<String> byDefault = s.assign(team, pat, host, east, null);
        assertThat(byDefault.statusCode()).as("without a wage, the job default is used").isEqualTo(201);
        assertThat(a.count("select wage_cents from employee_job where id = ?", UUID.fromString(json(byDefault).get("id").asString())))
                .isEqualTo(900);

        Session gm = sessionWith("GM", "LOCATION", east);
        JsonNode job = json(s.getEmployee(gm, pat)).get("jobs").valueStream()
                .filter(j -> j.get("id").asString().equals(assignment.toString())).findFirst().orElseThrow();
        String tag = "\"" + job.get("version").asLong() + "\"";
        HttpResponse<String> raise = a.callIfMatch("PATCH", "/admin/employees/" + pat + "/jobs/" + assignment,
                obj().put("wageCents", 1000).toString(), gm, tag);
        assertThat(raise.statusCode()).as(raise.body()).isEqualTo(200);
        JsonNode audit = AdminFixture.JSON.readTree(a.db.sql("""
                select jsonb_build_object('before', before, 'after', after)::text from audit_event
                where action = 'EMPLOYEE_JOB_CHANGED' and entity_id = ?""").params(assignment).query(String.class).single());
        assertThat(audit.get("before").get("wageCents").asLong()).isEqualTo(800);
        assertThat(audit.get("after").get("wageCents").asLong()).isEqualTo(1000);
    }

    @Test
    void wageBelowStateFloorIs422() {
        UUID cook = s.job(owner, "Cook", 1500);
        assertThat(s.createEmployee(owner, obj().put("displayName", "Pat").set("job", StaffApi.firstJob(cook, east, 724L)))
                .statusCode()).as("an untipped job pays at least the minimum wage").isEqualTo(422);
        assertThat(s.createEmployee(owner, obj().put("displayName", "Pat").set("job", StaffApi.firstJob(server, east, 213L)))
                .statusCode()).as("no tip credit at this store: a tipped job pays the full minimum too").isEqualTo(422);
        a.db.sql("update location set uses_tip_credit = true where id = ?").params(east).update();
        assertThat(s.createEmployee(owner, obj().put("displayName", "Pat").set("job", StaffApi.firstJob(server, east, 213L)))
                .statusCode()).as("tip credit: the cash wage floor").isEqualTo(201);
        assertThat(s.createEmployee(owner, obj().put("displayName", "Pat").set("job", StaffApi.firstJob(server, east, 212L)))
                .statusCode()).isEqualTo(422);
        assertThat(s.createEmployee(owner, obj().put("displayName", "Pat").set("job", StaffApi.firstJob(server, east, -1L)))
                .statusCode()).isEqualTo(422);
    }

    @Test
    void ownerEquityNeedsMerchantScope() {
        UUID pat = s.employee(owner, "Pat", server, east, 800L);
        Session eastGm = sessionWith("GM", "LOCATION", east);
        assertThat(s.patchEmployee(eastGm, pat, obj().put("ownerEquityBps", 2500)).statusCode()).isEqualTo(403);
        assertThat(s.patchEmployee(eastGm, pat, obj().put("ownerActiveMgmt", true)).statusCode()).isEqualTo(403);
        assertThat(s.patchEmployee(eastGm, pat, obj().put("appUserId", a.user(merchant).id().toString())).statusCode())
                .isEqualTo(403);
        assertThat(s.patchEmployee(eastGm, pat, obj().put("displayName", "Pat R.")).statusCode()).isEqualTo(200);
        assertThat(s.patchEmployee(owner, pat, obj().put("ownerEquityBps", 2500)).statusCode()).isEqualTo(200);
        assertThat(s.patchEmployee(owner, pat, obj().put("ownerEquityBps", 10001)).statusCode()).isEqualTo(422);

        UUID other = a.merchant();
        assertThat(s.patchEmployee(owner, pat, obj().put("appUserId", a.user(other).id().toString())).statusCode())
                .as("a user of another business").isEqualTo(422);
        HttpResponse<String> noIfMatch = a.call("PATCH", "/admin/employees/" + pat, obj().put("displayName", "X").toString(), owner);
        assertThat(noIfMatch.statusCode()).isEqualTo(428);
    }

    @Test
    void endedJobKeepsHistory() {
        UUID pat = s.employee(owner, "Pat", server, east, 800L);
        UUID west1 = s.assigned(owner, pat, server, west, 950L);
        assertThat(s.endAssignment(owner, pat, west1).statusCode()).isEqualTo(200);
        assertThat(a.count("select count(*) from employee_job where id = ? and ended_at is not null", west1))
                .as("ended, never deleted").isEqualTo(1);
        assertThat(jobStores(json(s.getEmployee(owner, pat)))).containsExactly(east.toString());
        assertThat(a.count("select count(*) from audit_event where action = 'EMPLOYEE_JOB_ENDED' and entity_id = ?", west1))
                .isEqualTo(1);
        assertThat(s.endAssignment(owner, pat, west1).statusCode()).as("already ended").isEqualTo(409);
    }

    @Test
    void locationFilterOutsideScopeIs404() {
        UUID pat = s.employee(owner, "Pat", server, east, 800L);
        Session eastGm = sessionWith("GM", "LOCATION", east);
        UUID other = a.merchant();
        User stranger = a.user(other);
        a.grant(stranger, "OWNER", "MERCHANT", other);
        Session strangerSession = a.session(stranger);
        assertThat(s.getEmployee(strangerSession, pat).statusCode()).as("another business: 404").isEqualTo(404);
        assertThat(s.resetPin(strangerSession, pat).statusCode()).isEqualTo(404);
        assertThat(s.assign(strangerSession, pat, server, east, 800L).statusCode()).isEqualTo(404);
        assertThat(a.call("GET", "/admin/employees?location=" + west, null, eastGm).statusCode()).isEqualTo(404);
        assertThat(a.call("GET", "/admin/employees?location=" + a.location(a.merchant()), null, owner).statusCode())
                .isEqualTo(404);
        assertThat(json(a.call("GET", "/admin/employees?location=" + east, null, eastGm))).hasSize(1);
        assertThat(json(a.call("GET", "/admin/employees?location=" + west, null, owner))).isEmpty();
    }

    // --- B9 audit fixes ---

    @Test
    void sameJobTwiceAtOneStoreIsRefused() {
        UUID pat = s.employee(owner, "Pat", server, east, 800L);
        assertThat(s.assign(owner, pat, server, east, 900L).statusCode()).as("change the wage instead").isEqualTo(409);
        UUID first = s.assignmentAt(pat, east);
        assertThat(s.endAssignment(owner, pat, first).statusCode()).isEqualTo(200);
        assertThat(s.assign(owner, pat, server, east, 900L).statusCode()).as("ended rows do not count").isEqualTo(201);
    }

    @Test
    void archiveEndsEachJobInTheAuditAndUnlinksTheUser() {
        UUID pat = s.employee(owner, "Pat", server, east, 800L);
        UUID westJob = s.assigned(owner, pat, server, west, 950L);
        UUID eastJob = s.assignmentAt(pat, east);
        User lead = a.user(merchant);
        s.linkUser(owner, pat, lead);
        assertThat(a.call("POST", "/admin/employees/" + pat + "/archive", null, owner).statusCode()).isEqualTo(200);
        for (UUID job : List.of(eastJob, westJob)) {
            assertThat(a.count("select count(*) from audit_event where action = 'EMPLOYEE_JOB_ENDED' and entity_id = ?", job))
                    .as("each ended job is in the audit trail").isEqualTo(1);
        }
        assertThat(a.count("select count(*) from employee where id = ? and app_user_id is null", pat))
                .as("the user can be linked to someone else").isEqualTo(1);
        UUID sam = s.employee(owner, "Sam", server, east, 800L);
        s.linkUser(owner, sam, lead);
    }

    @Test
    void defaultWageKeepsItsCurrency() {
        a.db.sql("insert into currency (code, minor_digits) values ('CAD', 2) on conflict do nothing").update();
        a.db.sql("update location set currency = 'CAD' where id = ?").params(west).update();
        UUID cook = s.job(owner, "Cook", false, false, false, false, 1500);
        assertThat(json(a.call("GET", "/admin/jobs/" + cook, null, owner)).get("defaultWageCurrency").asString())
                .isEqualTo("USD");
        UUID pat = s.employee(owner, "Pat", cook, east, null);
        assertThat(s.assign(owner, pat, cook, west, null).statusCode()).as("a USD default is not a CAD wage").isEqualTo(422);
        assertThat(s.assign(owner, pat, cook, west, 1500L).statusCode()).as("an explicit wage is in the store's currency")
                .isEqualTo(201);
        assertThat(a.count("select count(*) from employee_job where employee_id = ? and location_id = ? and currency = 'CAD'",
                pat, west)).isEqualTo(1);
    }
}
