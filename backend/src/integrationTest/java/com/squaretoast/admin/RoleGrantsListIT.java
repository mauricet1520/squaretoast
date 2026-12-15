package com.squaretoast.admin;

import static com.squaretoast.admin.StaffApi.json;
import static org.assertj.core.api.Assertions.assertThat;

import com.squaretoast.admin.AdminFixture.Session;
import com.squaretoast.admin.AdminFixture.User;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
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

/** Slice B19d: the Users page lists existing role grants so a manager can see and remove them. Read only. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
class RoleGrantsListIT {

    @Container @ServiceConnection
    static final PostgreSQLContainer PG = new PostgreSQLContainer("postgres:17-alpine");

    @Autowired DataSource dataSource;
    @LocalServerPort int port;

    AdminFixture a;
    UUID merchant;
    UUID east;
    UUID west;
    User ownerUser;
    Session owner;

    @BeforeEach
    void seed() {
        a = new AdminFixture(dataSource, port);
        merchant = a.merchant();
        east = a.location(merchant);
        west = a.location(merchant);
        ownerUser = a.user(merchant);
        a.grant(ownerUser, "OWNER", "MERCHANT", merchant);
        owner = a.session(ownerUser);
    }

    private HttpResponse<String> list(@Nullable Session who) {
        return a.call("GET", "/admin/role-grants", null, who);
    }

    private static List<String> ids(JsonNode arr) {
        List<String> out = new ArrayList<>();
        arr.forEach(g -> out.add(g.get("id").asString()));
        return out;
    }

    @Test
    void merchantManagerSeesAll() {
        User eastLead = a.user(merchant);
        UUID g1 = a.grant(eastLead, "SHIFT_LEAD", "LOCATION", east);
        User westGm = a.user(merchant);
        UUID g2 = a.grant(westGm, "GM", "LOCATION", west);

        HttpResponse<String> r = list(owner);
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        JsonNode body = json(r);
        assertThat(ids(body)).contains(g1.toString(), g2.toString());
        JsonNode lead = java.util.stream.StreamSupport.stream(body.spliterator(), false)
                .filter(g -> g.get("id").asString().equals(g1.toString())).findFirst().orElseThrow();
        assertThat(lead.get("userId").asString()).isEqualTo(eastLead.id().toString());
        assertThat(lead.get("roleId").asString()).isEqualTo(a.roleId("SHIFT_LEAD").toString());
        assertThat(lead.get("role").asString()).isNotBlank();
        assertThat(lead.get("scopeKind").asString()).isEqualTo("LOCATION");
        assertThat(lead.get("scopeId").asString()).isEqualTo(east.toString());
    }

    @Test
    void storeManagerSeesOnlyTheirScopes() {
        User gmUser = a.user(merchant);
        UUID gmGrant = a.grant(gmUser, "GM", "LOCATION", east);
        User eastLead = a.user(merchant);
        UUID eastGrant = a.grant(eastLead, "SHIFT_LEAD", "LOCATION", east);
        User westLead = a.user(merchant);
        UUID westGrant = a.grant(westLead, "SHIFT_LEAD", "LOCATION", west);

        List<String> seen = ids(json(list(a.session(gmUser))));
        assertThat(seen).contains(gmGrant.toString(), eastGrant.toString());
        assertThat(seen).doesNotContain(westGrant.toString());
        assertThat(seen).as("the business-wide owner grant is not at the GM's store").doesNotContain(
                a.db.sql("select id from role_grant where user_id = ?").params(ownerUser.id()).query(UUID.class).single().toString());

        User staffUser = a.user(merchant);
        a.grant(staffUser, "STAFF", "LOCATION", east);
        assertThat(list(a.session(staffUser)).statusCode()).isEqualTo(403);
        assertThat(list(null).statusCode()).isEqualTo(401);
    }

    @Test
    void otherMerchantNeverSeen() {
        UUID other = a.merchant();
        UUID theirStore = a.location(other);
        User theirs = a.user(other);
        a.grant(theirs, "OWNER", "MERCHANT", other);
        User theirLead = a.user(other);
        UUID theirGrant = a.grant(theirLead, "SHIFT_LEAD", "LOCATION", theirStore);

        String mine = list(owner).body();
        assertThat(mine).doesNotContain(theirGrant.toString()).doesNotContain(other.toString());
    }
}
