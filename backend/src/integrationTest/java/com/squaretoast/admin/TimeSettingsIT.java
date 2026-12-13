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
 * Slice B19c: the admin web reads the business's time zone, workweek day and lock date, and the caller's own person, so
 * it can offer valid weeks and hide Edit on the caller's own time. Read only; the server still checks every edit.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
class TimeSettingsIT {

    @Container @ServiceConnection
    static final PostgreSQLContainer PG = new PostgreSQLContainer("postgres:17-alpine");

    @Autowired DataSource dataSource;
    @LocalServerPort int port;

    AdminFixture a;
    StaffApi s;
    TimeApi t;
    UUID merchant;
    UUID east;
    Session owner;

    @BeforeEach
    void seed() {
        a = new AdminFixture(dataSource, port);
        s = new StaffApi(a);
        t = new TimeApi(a);
        merchant = a.merchant();
        east = a.location(merchant);
        User o = a.user(merchant);
        a.grant(o, "OWNER", "MERCHANT", merchant);
        owner = a.session(o);
    }

    private HttpResponse<String> get(@Nullable Session who) {
        return a.call("GET", "/admin/time-settings", null, who);
    }

    @Test
    void returnsZoneWorkweekLockAndMyEmployee() {
        User leadUser = a.user(merchant);
        a.grant(leadUser, "SHIFT_LEAD", "LOCATION", east);
        Session lead = a.session(leadUser);
        UUID cook = s.job(owner, "Cook", 1000);
        UUID lee = s.employee(owner, "Lee", cook, east, null);
        s.linkUser(owner, lee, leadUser);
        assertThat(t.lockThrough(owner, "2026-11-21").statusCode()).isEqualTo(200);

        HttpResponse<String> r = get(lead);
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        JsonNode body = json(r);
        String zone = a.db.sql("select timezone from merchant where id = ?").params(merchant).query(String.class).single();
        int dow = a.db.sql("select workweek_start_dow from merchant where id = ?").params(merchant).query(Integer.class).single();
        assertThat(body.get("timezone").asString()).isEqualTo(zone);
        assertThat(body.get("workweekStartDow").asInt()).isEqualTo(dow);
        assertThat(body.get("timeLockedThrough").asString()).isEqualTo("2026-11-21");
        assertThat(body.get("myEmployeeId").asString()).isEqualTo(lee.toString());

        JsonNode mine = json(get(owner));
        assertThat(mine.get("myEmployeeId").isNull()).as("an owner with no linked person").isTrue();
    }

    @Test
    void needsTimeEditOrReportsLabor() {
        User staffUser = a.user(merchant);
        a.grant(staffUser, "STAFF", "LOCATION", east);
        assertThat(get(a.session(staffUser)).statusCode()).isEqualTo(403);
        User gmUser = a.user(merchant);
        a.grant(gmUser, "GM", "LOCATION", east);
        assertThat(get(a.session(gmUser)).statusCode()).isEqualTo(200);
        assertThat(get(null).statusCode()).isEqualTo(401);
    }

    @Test
    void otherMerchantNeverSeen() {
        assertThat(t.lockThrough(owner, "2026-11-21").statusCode()).isEqualTo(200);
        UUID other = a.merchant();
        a.location(other);
        User theirs = a.user(other);
        a.grant(theirs, "OWNER", "MERCHANT", other);
        JsonNode body = json(get(a.session(theirs)));
        assertThat(body.get("timeLockedThrough").isNull()).isTrue();
    }
}
