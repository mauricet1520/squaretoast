package com.squaretoast.admin;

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

/** Slice B5: price levels ("Airport", "Downtown") price an item for every location on that level. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
class PriceLevelIT {

    @Container @ServiceConnection
    static final PostgreSQLContainer PG = new PostgreSQLContainer("postgres:17-alpine");

    @Autowired DataSource dataSource;
    @LocalServerPort int port;

    AdminFixture a;
    UUID merchant;
    UUID east;
    UUID west;
    UUID burger;
    Session ownerSession;

    @BeforeEach
    void seed() {
        a = new AdminFixture(dataSource, port);
        merchant = a.merchant();
        east = a.location(merchant);
        west = a.location(merchant);
        User owner = a.user(merchant);
        a.grant(owner, "OWNER", "MERCHANT", merchant);
        ownerSession = a.session(owner);
        HttpResponse<String> r = a.call("POST", "/admin/catalog/items", AdminFixture.JSON.createObjectNode()
                .put("name", "Burger").put("taxCategory", "PREPARED_FOOD").put("basePriceCents", 1299).put("currency", "USD")
                .put("ownerScopeKind", "MERCHANT").put("ownerScopeId", merchant.toString()).toString(), ownerSession);
        assertThat(r.statusCode()).isEqualTo(201);
        burger = UUID.fromString(json(r).get("id").asString());
    }

    private static JsonNode json(HttpResponse<String> r) {
        return AdminFixture.JSON.readTree(r.body());
    }

    private HttpResponse<String> createLevel(Session s, String name) {
        return a.call("POST", "/admin/price-levels", "{\"name\":\"" + name + "\"}", s);
    }

    private UUID level(String name) {
        HttpResponse<String> r = createLevel(ownerSession, name);
        assertThat(r.statusCode()).isEqualTo(201);
        return UUID.fromString(json(r).get("id").asString());
    }

    private HttpResponse<String> assign(Session s, UUID location, UUID level) {
        return a.call("PUT", "/admin/locations/" + location + "/price-level/" + level, null, s);
    }

    private HttpResponse<String> levelPrice(Session s, UUID level, long cents) {
        return a.call("PUT", "/admin/catalog/items/" + burger + "/price-levels/" + level, "{\"priceCents\":" + cents + "}", s);
    }

    private JsonNode price(UUID location) {
        HttpResponse<String> r = a.call("GET", "/admin/catalog/items/" + burger + "/prices?locationId=" + location, null, ownerSession);
        assertThat(r.statusCode()).isEqualTo(200);
        return json(r);
    }

    @Test
    void locationOnLevelGetsLevelPrice() {
        UUID airport = level("Airport");
        assertThat(assign(ownerSession, east, airport).statusCode()).isEqualTo(204);
        assertThat(levelPrice(ownerSession, airport, 1699).statusCode()).isEqualTo(204);

        assertThat(price(east).get("priceCents").asLong()).isEqualTo(1699);
        assertThat(price(east).get("source").asString()).isEqualTo("LEVEL");
        assertThat(price(west).get("source").asString()).isEqualTo("BASE");

        a.call("PUT", "/admin/catalog/items/" + burger + "/price-overrides/" + east, "{\"priceCents\":1799}", ownerSession);
        assertThat(price(east).get("source").asString()).as("override beats level").isEqualTo("OVERRIDE");

        assertThat(a.call("DELETE", "/admin/locations/" + east + "/price-level", null, ownerSession).statusCode()).isEqualTo(204);
        a.call("DELETE", "/admin/catalog/items/" + burger + "/price-overrides/" + east, null, ownerSession);
        assertThat(price(east).get("source").asString()).isEqualTo("BASE");

        assertThat(a.call("GET", "/admin/price-levels", null, ownerSession).body()).contains(airport.toString(), "Airport");
        assertThat(a.count("select count(*) from audit_event where merchant_id = ? and action = 'PRICE_LEVEL_CREATED'", merchant))
                .isEqualTo(1);
        assertThat(a.count("select count(*) from audit_event where merchant_id = ? and action = 'PRICE_LEVEL_PRICE_SET'", merchant))
                .isEqualTo(1);
        assertThat(a.count("select count(*) from audit_event where merchant_id = ? and action = 'LOCATION_PRICE_LEVEL_SET'", merchant))
                .isEqualTo(1);
    }

    @Test
    void archivedLevelFallsBackToBase() {
        UUID airport = level("Airport");
        assign(ownerSession, east, airport);
        levelPrice(ownerSession, airport, 1699);

        assertThat(a.call("POST", "/admin/price-levels/" + airport + "/archive", null, ownerSession).statusCode()).isEqualTo(204);
        assertThat(price(east).get("source").asString()).isEqualTo("BASE");
        assertThat(levelPrice(ownerSession, airport, 1).statusCode()).isEqualTo(409);
        assertThat(assign(ownerSession, west, airport).statusCode()).isEqualTo(409);
        assertThat(a.call("PATCH", "/admin/price-levels/" + airport, "{\"name\":\"Gate\"}", ownerSession).statusCode()).isEqualTo(409);
        assertThat(a.call("GET", "/admin/price-levels", null, ownerSession).body()).doesNotContain(airport.toString());
        assertThat(level("Airport")).as("an archived name is free again").isNotEqualTo(airport);
    }

    @Test
    void onlyMerchantPriceEditorsManageLevels() {
        UUID coast = a.group(merchant, east, west);
        User admin = a.user(merchant);
        a.grant(admin, "GROUP_ADMIN", "GROUP", coast);
        Session s = a.session(admin);

        assertThat(createLevel(s, "Coast prices").statusCode()).isEqualTo(403);
        UUID airport = level("Airport");
        assertThat(a.call("PATCH", "/admin/price-levels/" + airport, "{\"name\":\"Gate\"}", s).statusCode()).isEqualTo(403);
        assertThat(a.call("POST", "/admin/price-levels/" + airport + "/archive", null, s).statusCode()).isEqualTo(403);
        assertThat(levelPrice(s, airport, 1).statusCode()).as("a business-wide item's level price").isEqualTo(403);
        assertThat(assign(s, east, airport).statusCode()).as("PRICE_EDIT at their own store is enough").isEqualTo(204);

        assertThat(createLevel(ownerSession, "airport").statusCode()).as("names are unique, ignoring case").isEqualTo(409);
        assertThat(createLevel(ownerSession, " ").statusCode()).isEqualTo(400);
    }

    @Test
    void foreignLevelOrLocationIs404() {
        UUID airport = level("Airport");
        UUID other = a.merchant();
        UUID otherLocation = a.location(other);
        User stranger = a.user(other);
        a.grant(stranger, "OWNER", "MERCHANT", other);
        Session s = a.session(stranger);

        assertThat(a.call("PATCH", "/admin/price-levels/" + airport, "{\"name\":\"Ours\"}", s).statusCode()).isEqualTo(404);
        assertThat(assign(s, otherLocation, airport).statusCode()).isEqualTo(404);
        assertThat(assign(ownerSession, otherLocation, airport).statusCode()).isEqualTo(404);
        assertThat(a.call("GET", "/admin/price-levels", null, s).body()).doesNotContain(airport.toString());
        assertThat(a.count("select count(*) from location where price_level_id is not null and merchant_id in (?, ?)", merchant, other)).isZero();
    }
}
