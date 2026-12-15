package com.squaretoast.admin;

import static com.squaretoast.admin.StaffApi.etag;
import static com.squaretoast.admin.StaffApi.json;
import static com.squaretoast.admin.StaffApi.obj;
import static org.assertj.core.api.Assertions.assertThat;

import com.squaretoast.admin.AdminFixture.Session;
import com.squaretoast.admin.AdminFixture.User;
import java.net.http.HttpResponse;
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

/** Slice B9: jobs are defined once for the business, with the FLSA flags on them; only MERCHANT scope changes them. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
class JobIT {

    @Container @ServiceConnection
    static final PostgreSQLContainer PG = new PostgreSQLContainer("postgres:17-alpine");

    @Autowired DataSource dataSource;
    @LocalServerPort int port;

    AdminFixture a;
    StaffApi s;
    UUID merchant;
    UUID east;
    Session owner;

    @BeforeEach
    void seed() {
        a = new AdminFixture(dataSource, port);
        s = new StaffApi(a);
        merchant = a.merchant();
        east = a.location(merchant);
        User o = a.user(merchant);
        a.grant(o, "OWNER", "MERCHANT", merchant);
        owner = a.session(o);
    }

    private Session sessionWith(String role, String scopeKind, UUID scopeId) {
        User u = a.user(merchant);
        a.grant(u, role, scopeKind, scopeId);
        return a.session(u);
    }

    @Test
    void onlyMerchantScopeEditsJobs() {
        Session gm = sessionWith("GM", "LOCATION", east);
        Session groupAdmin = sessionWith("GROUP_ADMIN", "GROUP", a.group(merchant, east));
        assertThat(s.createJob(gm, StaffApi.jobBody("Server", true, false, false, false, 213)).statusCode()).isEqualTo(403);
        assertThat(s.createJob(groupAdmin, StaffApi.jobBody("Server", true, false, false, false, 213)).statusCode())
                .as("one job reaches every store, so a group is not enough").isEqualTo(403);

        HttpResponse<String> made = s.createJob(owner, StaffApi.jobBody("Server", true, false, false, false, 213));
        assertThat(made.statusCode()).as(made.body()).isEqualTo(201);
        UUID job = UUID.fromString(json(made).get("id").asString());
        assertThat(a.count("select count(*) from audit_event where action = 'JOB_CREATED' and entity_id = ?", job)).isEqualTo(1);

        assertThat(json(a.call("GET", "/admin/jobs", null, gm))).as("managers pick from the business's jobs").hasSize(1);
        HttpResponse<String> got = a.call("GET", "/admin/jobs/" + job, null, gm);
        assertThat(got.statusCode()).isEqualTo(200);
        assertThat(json(got).get("isManager").asBoolean()).isFalse();
        assertThat(a.callIfMatch("PATCH", "/admin/jobs/" + job, obj().put("isManager", true).toString(), gm, etag(got))
                .statusCode()).isEqualTo(403);
        assertThat(a.call("PATCH", "/admin/jobs/" + job, obj().put("name", "X").toString(), owner).statusCode())
                .isEqualTo(428);
        assertThat(a.callIfMatch("PATCH", "/admin/jobs/" + job, obj().put("name", "X").toString(), owner, "\"7\"")
                .statusCode()).isEqualTo(412);
        HttpResponse<String> renamed = a.callIfMatch("PATCH", "/admin/jobs/" + job, obj().put("name", "Lead server").toString(),
                owner, etag(got));
        assertThat(renamed.statusCode()).as(renamed.body()).isEqualTo(200);

        assertThat(s.createJob(owner, StaffApi.jobBody("lead SERVER", false, false, false, false, 900)).statusCode())
                .as("live job names are unique, ignoring case").isEqualTo(409);
        assertThat(s.createJob(owner, StaffApi.jobBody(" ", false, false, false, false, 900)).statusCode()).isEqualTo(422);
        assertThat(s.createJob(owner, StaffApi.jobBody("Host", false, false, false, false, -1)).statusCode()).isEqualTo(422);

        UUID other = a.merchant();
        User stranger = a.user(other);
        a.grant(stranger, "OWNER", "MERCHANT", other);
        assertThat(a.call("GET", "/admin/jobs/" + job, null, a.session(stranger)).statusCode()).isEqualTo(404);
    }

    @Test
    void archiveRefusedWhileAssigned() {
        UUID cook = s.job(owner, "Cook", 1500);
        UUID pat = s.employee(owner, "Pat", cook, east, null);
        assertThat(a.call("POST", "/admin/jobs/" + cook + "/archive", null, owner).statusCode()).isEqualTo(409);
        assertThat(s.endAssignment(owner, pat, s.assignmentAt(pat, east)).statusCode()).isEqualTo(200);
        assertThat(a.call("POST", "/admin/jobs/" + cook + "/archive", null, owner).statusCode()).isEqualTo(200);
        assertThat(json(a.call("GET", "/admin/jobs", null, owner))).as("archived jobs are not offered").isEmpty();
        assertThat(s.assign(owner, pat, cook, east, null).statusCode()).isEqualTo(422);
        assertThat(s.job(owner, "Cook", 1500)).as("the name is free again").isNotEqualTo(cook);
    }
}
