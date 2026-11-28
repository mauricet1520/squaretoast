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
import tools.jackson.databind.node.ObjectNode;

/**
 * Slice B5: one catalog item for the business (or a group, or one store), a base price, and per-location overrides.
 * Edits need {@code If-Match}; prices need PRICE_EDIT where they apply; foreign ids are 404 before any 403.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
class CatalogItemIT {

    @Container @ServiceConnection
    static final PostgreSQLContainer PG = new PostgreSQLContainer("postgres:17-alpine");

    @Autowired DataSource dataSource;
    @LocalServerPort int port;

    AdminFixture a;
    UUID merchant;
    UUID east;
    UUID west;
    UUID north;
    UUID coast; // east + west
    UUID inland; // north
    Session ownerSession;

    @BeforeEach
    void seed() {
        a = new AdminFixture(dataSource, port);
        merchant = a.merchant();
        east = a.location(merchant);
        west = a.location(merchant);
        north = a.location(merchant);
        coast = a.group(merchant, east, west);
        inland = a.group(merchant, north);
        User owner = a.user(merchant);
        a.grant(owner, "OWNER", "MERCHANT", merchant);
        ownerSession = a.session(owner);
    }

    private static JsonNode json(HttpResponse<String> r) {
        return AdminFixture.JSON.readTree(r.body());
    }

    private static ObjectNode itemBody(String scopeKind, UUID scopeId, long basePriceCents) {
        return AdminFixture.JSON.createObjectNode().put("name", "Burger").put("taxCategory", "PREPARED_FOOD")
                .put("temp", "HOT").put("defaultCourse", 2).put("basePriceCents", basePriceCents).put("currency", "USD")
                .put("ownerScopeKind", scopeKind).put("ownerScopeId", scopeId.toString());
    }

    private HttpResponse<String> create(Session s, ObjectNode body) {
        return a.call("POST", "/admin/catalog/items", body.toString(), s);
    }

    private UUID item(String scopeKind, UUID scopeId) {
        HttpResponse<String> r = create(ownerSession, itemBody(scopeKind, scopeId, 1299));
        assertThat(r.statusCode()).isEqualTo(201);
        return UUID.fromString(json(r).get("id").asString());
    }

    private HttpResponse<String> patch(Session s, UUID item, String body, String ifMatch) {
        return a.callIfMatch("PATCH", "/admin/catalog/items/" + item, body, s, ifMatch);
    }

    private HttpResponse<String> setOverride(Session s, UUID item, UUID location, long cents) {
        return a.call("PUT", "/admin/catalog/items/" + item + "/price-overrides/" + location,
                "{\"priceCents\":" + cents + "}", s);
    }

    private JsonNode price(UUID item, UUID location) {
        HttpResponse<String> r = a.call("GET", "/admin/catalog/items/" + item + "/prices?locationId=" + location, null, ownerSession);
        assertThat(r.statusCode()).isEqualTo(200);
        return json(r);
    }

    private Session sessionFor(String role, String scopeKind, UUID scopeId) {
        User u = a.user(merchant);
        a.grant(u, role, scopeKind, scopeId);
        return a.session(u);
    }

    private long events(String action) {
        return a.count("select count(*) from audit_event where merchant_id = ? and action = ?", merchant, action);
    }

    @Test
    void ownerCreatesAndEditsWithIfMatch() {
        UUID burger = item("MERCHANT", merchant);
        HttpResponse<String> got = a.call("GET", "/admin/catalog/items/" + burger, null, ownerSession);
        assertThat(got.statusCode()).isEqualTo(200);
        assertThat(got.headers().firstValue("ETag")).contains("\"0\"");
        JsonNode g = json(got);
        assertThat(g.get("name").asString()).isEqualTo("Burger");
        assertThat(g.get("basePriceCents").asLong()).isEqualTo(1299);
        assertThat(g.get("currency").asString()).isEqualTo("USD");
        assertThat(g.get("temp").asString()).isEqualTo("HOT");
        assertThat(g.get("defaultCourse").asInt()).isEqualTo(2);
        assertThat(g.get("ownerScopeKind").asString()).isEqualTo("MERCHANT");
        assertThat(g.get("version").asLong()).isZero();

        HttpResponse<String> changed = patch(ownerSession, burger, "{\"name\":\"Cheeseburger\",\"basePriceCents\":1399}", "\"0\"");
        assertThat(changed.statusCode()).isEqualTo(200);
        assertThat(changed.headers().firstValue("ETag")).contains("\"1\"");
        assertThat(json(changed).get("name").asString()).isEqualTo("Cheeseburger");
        assertThat(json(changed).get("basePriceCents").asLong()).isEqualTo(1399);
        assertThat(json(changed).get("taxCategory").asString()).as("fields left out stay").isEqualTo("PREPARED_FOOD");

        assertThat(a.call("GET", "/admin/catalog/items", null, ownerSession).body()).contains(burger.toString());
    }

    @Test
    void staleIfMatchReturns412() {
        UUID burger = item("MERCHANT", merchant);
        assertThat(patch(ownerSession, burger, "{\"name\":\"First\"}", "\"0\"").statusCode()).isEqualTo(200);
        assertThat(patch(ownerSession, burger, "{\"name\":\"Second\"}", "\"0\"").statusCode()).isEqualTo(412);
        assertThat(patch(ownerSession, burger, "{\"name\":\"Third\"}", "\"junk\"").statusCode()).isEqualTo(412);
        assertThat(json(a.call("GET", "/admin/catalog/items/" + burger, null, ownerSession)).get("name").asString())
                .isEqualTo("First");
        assertThat(events("CATALOG_ITEM_UPDATED")).isEqualTo(1);
    }

    @Test
    void missingIfMatchReturns428() {
        UUID burger = item("MERCHANT", merchant);
        assertThat(a.callIfMatch("PATCH", "/admin/catalog/items/" + burger, "{\"name\":\"X\"}", ownerSession, null).statusCode())
                .isEqualTo(428);
        assertThat(json(a.call("GET", "/admin/catalog/items/" + burger, null, ownerSession)).get("name").asString())
                .isEqualTo("Burger");
    }

    @Test
    void targetOutsideUserScopeIs403() {
        UUID burger = item("MERCHANT", merchant);
        Session coastAdmin = sessionFor("GROUP_ADMIN", "GROUP", coast);

        assertThat(setOverride(coastAdmin, burger, north, 999).statusCode()).isEqualTo(403);
        assertThat(a.count("select count(*) from catalog_price_override where item_id = ?", burger)).isZero();
        assertThat(setOverride(coastAdmin, burger, east, 999).statusCode()).isEqualTo(204);
        assertThat(price(burger, east).get("priceCents").asLong()).isEqualTo(999);

        assertThat(patch(coastAdmin, burger, "{\"name\":\"Mine now\"}", "\"0\"").statusCode())
                .as("a group admin cannot change a business-wide item").isEqualTo(403);
        assertThat(create(coastAdmin, itemBody("MERCHANT", merchant, 500)).statusCode()).isEqualTo(403);
        assertThat(create(coastAdmin, itemBody("GROUP", inland, 500)).statusCode()).isEqualTo(403);
        assertThat(create(coastAdmin, itemBody("GROUP", coast, 500)).statusCode()).isEqualTo(201);
    }

    @Test
    void foreignItemIs404() {
        UUID burger = item("MERCHANT", merchant);
        UUID other = a.merchant();
        UUID otherLocation = a.location(other);
        User stranger = a.user(other);
        a.grant(stranger, "OWNER", "MERCHANT", other);
        Session s = a.session(stranger);

        assertThat(a.call("GET", "/admin/catalog/items/" + burger, null, s).statusCode()).isEqualTo(404);
        assertThat(a.call("GET", "/admin/catalog/items/" + burger, null, s).body()).isEmpty();
        assertThat(patch(s, burger, "{\"name\":\"Stolen\"}", "\"0\"").statusCode()).isEqualTo(404);
        assertThat(setOverride(s, burger, otherLocation, 1).statusCode()).isEqualTo(404);
        assertThat(a.call("POST", "/admin/catalog/items/" + burger + "/archive", null, s).statusCode()).isEqualTo(404);
        assertThat(a.call("GET", "/admin/catalog/items", null, s).body()).doesNotContain(burger.toString());

        assertThat(setOverride(ownerSession, burger, otherLocation, 1).statusCode()).as("their location, our item").isEqualTo(404);
        assertThat(create(ownerSession, itemBody("LOCATION", otherLocation, 1)).statusCode()).isEqualTo(404);
        assertThat(a.count("select count(*) from catalog_price_override where item_id = ?", burger)).isZero();
    }

    @Test
    void menuEditWithoutPriceEditCannotChangePrice() {
        UUID special = item("LOCATION", east);
        Session gm = sessionFor("GM", "LOCATION", east);

        assertThat(patch(gm, special, "{\"name\":\"Chef special\"}", "\"0\"").statusCode()).isEqualTo(200);
        assertThat(patch(gm, special, "{\"basePriceCents\":1}", "\"1\"").statusCode()).isEqualTo(403);
        assertThat(patch(gm, special, "{\"basePriceCents\":1299}", "\"1\"").statusCode())
                .as("sending the same price is not a price change").isEqualTo(200);
        assertThat(setOverride(gm, special, east, 1).statusCode()).isEqualTo(403);
        assertThat(create(gm, itemBody("LOCATION", east, 500)).statusCode()).as("creating sets a price").isEqualTo(403);
        assertThat(json(a.call("GET", "/admin/catalog/items/" + special, null, ownerSession)).get("basePriceCents").asLong())
                .isEqualTo(1299);
    }

    @Test
    void groupOwnedItemNotEditableByOtherGroupAdmin() {
        UUID coastItem = item("GROUP", coast);
        Session inlandAdmin = sessionFor("GROUP_ADMIN", "GROUP", inland);
        Session coastAdmin = sessionFor("GROUP_ADMIN", "GROUP", coast);

        assertThat(patch(inlandAdmin, coastItem, "{\"name\":\"Ours\"}", "\"0\"").statusCode()).isEqualTo(403);
        assertThat(a.call("GET", "/admin/catalog/items/" + coastItem, null, inlandAdmin).statusCode()).isEqualTo(403);
        assertThat(a.call("GET", "/admin/catalog/items", null, inlandAdmin).body()).doesNotContain(coastItem.toString());
        assertThat(patch(coastAdmin, coastItem, "{\"name\":\"Coast burger\"}", "\"0\"").statusCode()).isEqualTo(200);
        assertThat(a.call("GET", "/admin/catalog/items", null, coastAdmin).body()).contains(coastItem.toString());
    }

    @Test
    void storeManagerSeesItemsSoldAtTheirStore() {
        UUID business = item("MERCHANT", merchant);
        UUID coastItem = item("GROUP", coast);
        UUID northSpecial = item("LOCATION", north);
        Session gm = sessionFor("GM", "LOCATION", east);

        String list = a.call("GET", "/admin/catalog/items", null, gm).body();
        assertThat(list).contains(business.toString(), coastItem.toString()).doesNotContain(northSpecial.toString());
        assertThat(a.call("GET", "/admin/catalog/items/" + northSpecial, null, gm).statusCode()).isEqualTo(403);
    }

    @Test
    void overrideOutsideItemScopeOrInOtherCurrencyIs422() {
        UUID special = item("LOCATION", east);
        assertThat(setOverride(ownerSession, special, west, 100).statusCode()).as("not sold at west").isEqualTo(422);
        UUID coastItem = item("GROUP", coast);
        assertThat(setOverride(ownerSession, coastItem, north, 100).statusCode()).isEqualTo(422);

        a.db.sql("insert into currency(code, minor_digits) values ('CAD', 2) on conflict do nothing").update();
        UUID toronto = a.location(merchant);
        a.db.sql("update location set currency = 'CAD' where id = ?").params(toronto).update();
        UUID business = item("MERCHANT", merchant);
        assertThat(setOverride(ownerSession, business, toronto, 100).statusCode()).isEqualTo(422);
        assertThat(a.call("GET", "/admin/catalog/items/" + business + "/prices?locationId=" + toronto, null, ownerSession)
                .statusCode()).isEqualTo(422);
        assertThat(a.count("select count(*) from catalog_price_override o join catalog_item i on i.id = o.item_id where i.merchant_id = ?", merchant)).isZero();
    }

    @Test
    void resolvedPriceShowsWhereItCameFrom() {
        UUID burger = item("MERCHANT", merchant);
        assertThat(price(burger, east).get("source").asString()).isEqualTo("BASE");
        assertThat(price(burger, east).get("priceCents").asLong()).isEqualTo(1299);
        assertThat(price(burger, east).get("currency").asString()).isEqualTo("USD");

        assertThat(setOverride(ownerSession, burger, east, 1499).statusCode()).isEqualTo(204);
        assertThat(price(burger, east).get("source").asString()).isEqualTo("OVERRIDE");
        assertThat(price(burger, east).get("priceCents").asLong()).isEqualTo(1499);
        assertThat(price(burger, west).get("source").asString()).isEqualTo("BASE");

        assertThat(a.call("DELETE", "/admin/catalog/items/" + burger + "/price-overrides/" + east, null, ownerSession).statusCode())
                .isEqualTo(204);
        assertThat(price(burger, east).get("source").asString()).isEqualTo("BASE");
    }

    @Test
    void archivedItemIsFrozen() {
        UUID burger = item("MERCHANT", merchant);
        assertThat(a.call("POST", "/admin/catalog/items/" + burger + "/archive", null, ownerSession).statusCode()).isEqualTo(204);
        assertThat(a.call("POST", "/admin/catalog/items/" + burger + "/archive", null, ownerSession).statusCode())
                .as("archiving twice is harmless").isEqualTo(204);

        HttpResponse<String> got = a.call("GET", "/admin/catalog/items/" + burger, null, ownerSession);
        assertThat(json(got).get("archived").asBoolean()).isTrue();
        assertThat(patch(ownerSession, burger, "{\"name\":\"Back\"}", got.headers().firstValue("ETag").orElseThrow()).statusCode())
                .isEqualTo(409);
        assertThat(setOverride(ownerSession, burger, east, 1).statusCode()).isEqualTo(409);
        assertThat(a.count("select count(*) from catalog_item where id = ?", burger)).as("never deleted").isEqualTo(1);

        assertThat(a.call("GET", "/admin/catalog/items", null, ownerSession).body()).doesNotContain(burger.toString());
        assertThat(a.call("GET", "/admin/catalog/items?archived=true", null, ownerSession).body()).contains(burger.toString());
    }

    @Test
    void badInputIs400() {
        assertThat(create(ownerSession, itemBody("MERCHANT", merchant, -1)).statusCode()).isEqualTo(400);
        assertThat(create(ownerSession, itemBody("MERCHANT", merchant, 1).put("name", " ")).statusCode()).isEqualTo(400);
        assertThat(create(ownerSession, itemBody("MERCHANT", merchant, 1).put("name", "x".repeat(121))).statusCode()).isEqualTo(400);
        assertThat(create(ownerSession, itemBody("MERCHANT", merchant, 1).put("currency", "XXX")).statusCode()).isEqualTo(400);
        assertThat(create(ownerSession, itemBody("MERCHANT", merchant, 1).put("temp", "WARM")).statusCode()).isEqualTo(400);
        assertThat(create(ownerSession, itemBody("MERCHANT", merchant, 1).put("defaultCourse", 0)).statusCode()).isEqualTo(400);
        assertThat(create(ownerSession, itemBody("MERCHANT", merchant, 1).put("taxCategory", "")).statusCode()).isEqualTo(400);
        assertThat(create(ownerSession, itemBody("PLANET", merchant, 1)).statusCode()).isEqualTo(400);
        UUID burger = item("MERCHANT", merchant);
        assertThat(setOverride(ownerSession, burger, east, -5).statusCode()).isEqualTo(400);
        assertThat(patch(ownerSession, burger, "{\"basePriceCents\":-5}", "\"0\"").statusCode()).isEqualTo(400);
        assertThat(a.count("select count(*) from catalog_item where merchant_id = ?", merchant)).isEqualTo(1);
    }

    @Test
    void everyChangeWritesOneAuditEvent() {
        UUID burger = item("MERCHANT", merchant);
        patch(ownerSession, burger, "{\"name\":\"Cheeseburger\"}", "\"0\"");
        setOverride(ownerSession, burger, east, 1499);
        setOverride(ownerSession, burger, east, 1499); // the same price again is not a change
        a.call("DELETE", "/admin/catalog/items/" + burger + "/price-overrides/" + east, null, ownerSession);
        a.call("DELETE", "/admin/catalog/items/" + burger + "/price-overrides/" + east, null, ownerSession);
        a.call("POST", "/admin/catalog/items/" + burger + "/archive", null, ownerSession);
        a.call("POST", "/admin/catalog/items/" + burger + "/archive", null, ownerSession);

        assertThat(events("CATALOG_ITEM_CREATED")).isEqualTo(1);
        assertThat(events("CATALOG_ITEM_UPDATED")).isEqualTo(1);
        assertThat(events("PRICE_OVERRIDE_SET")).isEqualTo(1);
        assertThat(events("PRICE_OVERRIDE_REMOVED")).isEqualTo(1);
        assertThat(events("CATALOG_ITEM_ARCHIVED")).isEqualTo(1);
        assertThat(a.count("select count(*) from audit_event where action = 'PRICE_OVERRIDE_SET' and location_id = ?", east))
                .isEqualTo(1);
    }
}
