package com.squaretoast.admin;

import static com.squaretoast.admin.StaffApi.json;
import static com.squaretoast.admin.TipApi.policy;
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
import tools.jackson.databind.JsonNode;

/**
 * Slice B11: a store's tip-pool rule names the jobs that receive and how the pool is split. FLSA never lets a manager or
 * supervisor job receive; at a tip-credit store only customarily tipped front-of-house jobs may. Changes need
 * TIPS_MANAGE at the store, never overwrite the old rule, and are audited.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
class TipPolicyIT {

    @Container @ServiceConnection
    static final PostgreSQLContainer PG = new PostgreSQLContainer("postgres:17-alpine");

    @Autowired DataSource dataSource;
    @LocalServerPort int port;

    AdminFixture a;
    StaffApi s;
    TipApi tp;
    UUID merchant;
    UUID east;
    UUID west;
    Session owner;
    UUID server;
    UUID host;

    @BeforeEach
    void seed() {
        a = new AdminFixture(dataSource, port);
        s = new StaffApi(a);
        tp = new TipApi(a);
        merchant = a.merchant();
        east = a.location(merchant);
        west = a.location(merchant);
        User o = a.user(merchant);
        a.grant(o, "OWNER", "MERCHANT", merchant);
        owner = a.session(o);
        server = s.job(owner, "Server", true, false, false, false, 900);
        host = s.job(owner, "Host", 1200);
    }

    private Session sessionWith(String role, UUID store) {
        User u = a.user(merchant);
        a.grant(u, role, "LOCATION", store);
        return a.session(u);
    }

    private void tipCredit(UUID store) {
        a.db.sql("update location set uses_tip_credit = true where id = ?").params(store).update();
    }

    @Test
    void managerOrSupervisorJobRefused() {
        UUID manager = s.job(owner, "Manager", false, true, false, false, 2000);
        UUID lead = s.job(owner, "Shift lead", true, false, true, false, 1500);
        assertThat(tp.putPolicy(owner, east, policy("HOURS", server, 1, manager, 1)).statusCode()).isEqualTo(422);
        assertThat(tp.putPolicy(owner, east, policy("HOURS", server, 1, lead, 1)).statusCode()).isEqualTo(422);
        assertThat(tp.putPolicy(owner, east, policy("HOURS", server, 1)).statusCode()).isEqualTo(200);
    }

    @Test
    void bohOrUntippedJobRefusedAtTipCreditStore() {
        UUID cook = s.job(owner, "Cook", true, false, false, true, 1200);
        assertThat(tp.putPolicy(owner, east, policy("HOURS", server, 1, host, 1)).statusCode()).as("no tip credit").isEqualTo(200);
        assertThat(tp.putPolicy(owner, east, policy("HOURS", server, 1, cook, 1)).statusCode()).isEqualTo(200);
        tipCredit(west);
        assertThat(tp.putPolicy(owner, west, policy("HOURS", server, 1, host, 1)).statusCode()).as("untipped").isEqualTo(422);
        assertThat(tp.putPolicy(owner, west, policy("HOURS", server, 1, cook, 1)).statusCode()).as("BOH").isEqualTo(422);
        assertThat(tp.putPolicy(owner, west, policy("HOURS", server, 1)).statusCode()).isEqualTo(200);
    }

    @Test
    void badBodiesRefused() {
        assertThat(tp.putPolicy(owner, east, policy("SHARES", server, 1)).statusCode()).isEqualTo(422);
        assertThat(tp.putPolicy(owner, east, policy("HOURS")).statusCode()).as("no jobs").isEqualTo(422);
        assertThat(tp.putPolicy(owner, east, policy("POINTS", server, 0)).statusCode()).isEqualTo(422);
        assertThat(tp.putPolicy(owner, east, policy("POINTS", server, 1001)).statusCode()).isEqualTo(422);
        assertThat(tp.putPolicy(owner, east, policy("POINTS", server, 1, server, 2)).statusCode()).as("twice").isEqualTo(422);
        UUID otherMerchant = a.merchant();
        User stranger = a.user(otherMerchant);
        a.grant(stranger, "OWNER", "MERCHANT", otherMerchant);
        UUID foreignJob = s.job(a.session(stranger), "Server", true, false, false, false, 900);
        assertThat(tp.putPolicy(owner, east, policy("HOURS", foreignJob, 1)).statusCode()).as("other business").isEqualTo(422);
        assertThat(a.count("select count(*) from tip_policy where location_id = ?", east)).isZero();
    }

    @Test
    void needsTipsManageAtStore() {
        assertThat(tp.putPolicy(sessionWith("STAFF", east), east, policy("HOURS", server, 1)).statusCode()).isEqualTo(403);
        Session westGm = sessionWith("GM", west);
        assertThat(tp.putPolicy(westGm, east, policy("HOURS", server, 1)).statusCode()).isEqualTo(404);
        assertThat(tp.getPolicy(westGm, east).statusCode()).isEqualTo(404);
        Session eastGm = sessionWith("GM", east);
        assertThat(tp.putPolicy(eastGm, east, policy("HOURS", server, 1)).statusCode()).isEqualTo(200);
        UUID otherMerchant = a.merchant();
        UUID foreign = a.location(otherMerchant);
        assertThat(tp.putPolicy(owner, foreign, policy("HOURS", server, 1)).statusCode()).isEqualTo(404);
    }

    @Test
    void policyChangeIsNewRowAndAudited() {
        assertThat(tp.getPolicy(owner, east).statusCode()).as("none yet").isEqualTo(404);
        UUID busser = s.job(owner, "Busser", true, false, false, false, 900);
        UUID first = tp.policyId(owner, east, policy("HOURS", server, 1));
        UUID second = tp.policyId(owner, east, policy("POINTS", server, 10, busser, 5));
        assertThat(second).isNotEqualTo(first);
        HttpResponse<String> r = tp.getPolicy(owner, east);
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        JsonNode now = json(r);
        assertThat(now.get("id").asString()).isEqualTo(second.toString());
        assertThat(now.get("basis").asString()).isEqualTo("POINTS");
        assertThat(now.get("jobs").size()).isEqualTo(2);
        assertThat(a.count("select count(*) from tip_policy where location_id = ?", east)).as("old rule kept").isEqualTo(2);
        assertThat(a.count("select count(*) from tip_policy_job where policy_id = ?", first)).isEqualTo(1);
        assertThat(a.count("select count(*) from audit_event where merchant_id = ? and action = 'TIP_POLICY_CHANGED'", merchant))
                .isEqualTo(2);
        assertThat(tp.getPolicy(sessionWith("STAFF", east), east).statusCode()).isEqualTo(403);
    }
}
