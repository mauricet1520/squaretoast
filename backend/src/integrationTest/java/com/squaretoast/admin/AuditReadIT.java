package com.squaretoast.admin;

import static com.squaretoast.admin.StaffApi.json;
import static org.assertj.core.api.Assertions.assertThat;

import com.squaretoast.admin.AdminFixture.Session;
import com.squaretoast.admin.AdminFixture.User;
import java.net.http.HttpResponse;
import java.time.Instant;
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

/**
 * Slice B19d: the audit log page reads events newest first, scoped like every other admin read. Wages and owner
 * details in before/after are hidden from readers who could not see them elsewhere.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
class AuditReadIT {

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

    private UUID event(UUID merchantId, @Nullable UUID location, @Nullable UUID actorUser, String action, String kind,
                       @Nullable String before, @Nullable String after, Instant at) {
        UUID id = UUID.randomUUID();
        a.db.sql("""
                insert into audit_event(id, merchant_id, location_id, actor_user_id, action, entity_kind, entity_id, before, after, at)
                values (?, ?, ?, ?, ?, ?, ?, cast(? as jsonb), cast(? as jsonb), ?)""")
                .params(java.util.Arrays.asList(id, merchantId, location, actorUser, action, kind, UUID.randomUUID(), before,
                        after, java.sql.Timestamp.from(at)))
                .update();
        return id;
    }

    /** A business-made role with only the given permissions, granted at a scope. */
    private User customRole(String scopeKind, UUID scopeId, String... permissions) {
        UUID role = UUID.randomUUID();
        a.db.sql("insert into role(id, merchant_id, name) values (?, ?, ?)").params(role, merchant, "Custom " + role).update();
        for (String p : permissions) {
            a.db.sql("insert into role_permission(role_id, permission) values (?, ?)").params(role, p).update();
        }
        User u = a.user(merchant);
        a.db.sql("insert into role_grant(id, user_id, role_id, scope_kind, scope_id) values (?, ?, ?, ?, ?)")
                .params(UUID.randomUUID(), u.id(), role, scopeKind, scopeId).update();
        return u;
    }

    private HttpResponse<String> read(@Nullable Session who, String query) {
        return a.call("GET", "/admin/audit" + query, null, who);
    }

    private static List<String> ids(JsonNode body) {
        List<String> out = new ArrayList<>();
        body.get("events").forEach(e -> out.add(e.get("id").asString()));
        return out;
    }

    @Test
    void needsAuditRead() {
        User gmUser = a.user(merchant);
        a.grant(gmUser, "GM", "LOCATION", east);
        assertThat(read(a.session(gmUser), "").statusCode()).as("GM has no AUDIT_READ").isEqualTo(403);
        assertThat(read(null, "").statusCode()).isEqualTo(401);
        HttpResponse<String> r = read(owner, "");
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
    }

    @Test
    void storeReaderSeesOnlyTheirStores() {
        Instant now = Instant.now();
        UUID atEast = event(merchant, east, ownerUser.id(), "PRICE_OVERRIDE_SET", "catalog_item", null, "{\"priceCents\":500}", now);
        UUID atWest = event(merchant, west, ownerUser.id(), "PRICE_OVERRIDE_SET", "catalog_item", null, "{\"priceCents\":600}", now);
        Session reader = a.session(customRole("LOCATION", east, "AUDIT_READ"));

        List<String> seen = ids(json(read(reader, "")));
        assertThat(seen).contains(atEast.toString()).doesNotContain(atWest.toString());

        User groupUser = a.user(merchant);
        a.grant(groupUser, "GROUP_ADMIN", "GROUP", a.group(merchant, west));
        List<String> group = ids(json(read(a.session(groupUser), "")));
        assertThat(group).contains(atWest.toString()).doesNotContain(atEast.toString());
    }

    @Test
    void businessEventsMerchantWideOnly() {
        UUID business = event(merchant, null, ownerUser.id(), "ROLE_GRANTED", "role_grant", null, "{\"role\":\"GM\"}", Instant.now());
        Session reader = a.session(customRole("LOCATION", east, "AUDIT_READ"));
        assertThat(ids(json(read(reader, "")))).doesNotContain(business.toString());
        assertThat(ids(json(read(owner, "")))).contains(business.toString());
    }

    @Test
    void cursorPagesNewestFirst() {
        Instant base = Instant.now().plusSeconds(3600).truncatedTo(java.time.temporal.ChronoUnit.SECONDS); // after the login events the setup writes
        List<UUID> made = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            made.add(event(merchant, east, ownerUser.id(), "DISCOUNT_CHANGED", "discount", null, "{\"n\":" + i + "}",
                    base.plusSeconds(i)));
        }
        JsonNode first = json(read(owner, "?entityKind=discount&limit=2"));
        assertThat(ids(first)).containsExactly(made.get(4).toString(), made.get(3).toString());
        JsonNode e0 = first.get("events").get(0);
        assertThat(e0.get("action").asString()).isEqualTo("DISCOUNT_CHANGED");
        assertThat(e0.get("entityKind").asString()).isEqualTo("discount");
        assertThat(e0.get("locationId").asString()).isEqualTo(east.toString());
        assertThat(e0.get("actor").get("kind").asString()).isEqualTo("USER");
        assertThat(e0.get("actor").get("id").asString()).isEqualTo(ownerUser.id().toString());
        assertThat(e0.get("actor").get("name").asString()).isNotBlank();
        assertThat(e0.get("after").get("n").asInt()).isEqualTo(4);
        String next = first.get("next").asString();
        assertThat(next).isNotBlank();

        JsonNode second = json(read(owner, "?entityKind=discount&limit=2&before=" + next));
        assertThat(ids(second)).containsExactly(made.get(2).toString(), made.get(1).toString());
        JsonNode third = json(read(owner, "?entityKind=discount&limit=2&before=" + second.get("next").asString()));
        assertThat(ids(third)).containsExactly(made.get(0).toString());
        assertThat(third.get("next").isNull()).isTrue();

        assertThat(read(owner, "?limit=0").statusCode()).isEqualTo(400);
        assertThat(read(owner, "?limit=201").statusCode()).isEqualTo(400);
        assertThat(read(owner, "?before=junk").statusCode()).isEqualTo(400);
        JsonNode ranged = json(read(owner, "?from=" + base.plusSeconds(1) + "&to=" + base.plusSeconds(3)));
        assertThat(ids(ranged)).containsExactly(made.get(2).toString(), made.get(1).toString());
        JsonNode kind = json(read(owner, "?entityKind=catalog_item"));
        assertThat(ids(kind)).isEmpty();
    }

    @Test
    void wageCentsAndDefaultWageCentsHiddenWithoutWageEdit() {
        UUID job = event(merchant, east, ownerUser.id(), "EMPLOYEE_JOB_ADDED", "employee_job", null,
                "{\"jobId\":\"x\",\"wageCents\":1500}", Instant.now());
        UUID jobDef = event(merchant, east, ownerUser.id(), "JOB_CHANGED", "job",
                "{\"name\":\"Cook\",\"defaultWageCents\":1200}", "{\"name\":\"Cook\",\"defaultWageCents\":1300}", Instant.now());
        UUID equity = event(merchant, east, ownerUser.id(), "EMPLOYEE_CHANGED", "employee",
                "{\"displayName\":\"Ana\",\"ownerEquityBps\":0,\"ownerActiveMgmt\":false}",
                "{\"displayName\":\"Ana\",\"ownerEquityBps\":2500,\"ownerActiveMgmt\":true}", Instant.now());

        Session plain = a.session(customRole("LOCATION", east, "AUDIT_READ"));
        String body = read(plain, "").body();
        assertThat(body).contains(job.toString(), jobDef.toString(), equity.toString());
        assertThat(body).doesNotContain("wageCents").doesNotContain("defaultWageCents")
                .doesNotContain("ownerEquityBps").doesNotContain("ownerActiveMgmt").contains("Cook").contains("Ana");

        Session wages = a.session(customRole("LOCATION", east, "AUDIT_READ", "WAGE_EDIT"));
        String withWages = read(wages, "").body();
        assertThat(withWages).contains("\"wageCents\":1500").contains("\"defaultWageCents\":1300")
                .as("store-level staff rights do not show owner details").doesNotContain("ownerEquityBps");

        String ownerView = read(owner, "").body();
        assertThat(ownerView).contains("\"wageCents\":1500").contains("\"ownerEquityBps\":2500");
    }

    @Test
    void otherMerchantNeverSeen() {
        UUID other = a.merchant();
        UUID theirs = event(other, null, null, "ROLE_GRANTED", "role_grant", null, "{}", Instant.now());
        assertThat(read(owner, "").body()).doesNotContain(theirs.toString());
        assertThat(read(owner, "?locationId=" + a.location(other)).statusCode()).isIn(403, 404);
    }
}
