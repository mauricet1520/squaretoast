package com.squaretoast.admin;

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
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Slice B8: catalog menus are named, ordered sections of catalog items, with opening hours and channels. A menu holds
 * only items whose scope covers its own. MENU_EDIT at the menu's scope changes it; every change needs If-Match.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
class CatalogMenuIT {

    @Container @ServiceConnection
    static final PostgreSQLContainer PG = new PostgreSQLContainer("postgres:17-alpine");

    @Autowired DataSource dataSource;
    @LocalServerPort int port;

    AdminFixture a;
    UUID merchant;
    UUID east;
    UUID west;
    UUID coast; // east + west
    Session ownerSession;

    @BeforeEach
    void seed() {
        a = new AdminFixture(dataSource, port);
        merchant = a.merchant();
        east = a.location(merchant);
        west = a.location(merchant);
        coast = a.group(merchant, east, west);
        User owner = a.user(merchant);
        a.grant(owner, "OWNER", "MERCHANT", merchant);
        ownerSession = a.session(owner);
    }

    // --- helpers ---

    private static JsonNode json(HttpResponse<String> r) {
        return AdminFixture.JSON.readTree(r.body());
    }

    private Session sessionWith(String role, String scopeKind, UUID scopeId) {
        User u = a.user(merchant);
        a.grant(u, role, scopeKind, scopeId);
        return a.session(u);
    }

    private UUID item(String scopeKind, UUID scopeId) {
        HttpResponse<String> r = a.call("POST", "/admin/catalog/items", AdminFixture.JSON.createObjectNode()
                .put("name", "Burger").put("taxCategory", "PREPARED_FOOD").put("basePriceCents", 1299).put("currency", "USD")
                .put("ownerScopeKind", scopeKind).put("ownerScopeId", scopeId.toString()).toString(), ownerSession);
        assertThat(r.statusCode()).as(r.body()).isEqualTo(201);
        return UUID.fromString(json(r).get("id").asString());
    }

    private static ObjectNode menuBody(String scopeKind, UUID scopeId, List<String> channels) {
        ObjectNode b = AdminFixture.JSON.createObjectNode().put("name", "Lunch")
                .put("ownerScopeKind", scopeKind).put("ownerScopeId", scopeId.toString());
        ArrayNode ch = b.putArray("channels");
        channels.forEach(ch::add);
        ArrayNode hours = b.putArray("hours");
        ObjectNode w = hours.addObject().put("start", "11:00").put("end", "15:00");
        w.putArray("days").add("MON").add("TUE").add("WED").add("THU").add("FRI");
        return b;
    }

    private HttpResponse<String> create(Session s, ObjectNode body) {
        return a.call("POST", "/admin/catalog/menus", body.toString(), s);
    }

    private UUID menu(String scopeKind, UUID scopeId) {
        HttpResponse<String> r = create(ownerSession, menuBody(scopeKind, scopeId, List.of("POS", "QR")));
        assertThat(r.statusCode()).as(r.body()).isEqualTo(201);
        return UUID.fromString(json(r).get("id").asString());
    }

    private HttpResponse<String> get(Session s, UUID menu) {
        return a.call("GET", "/admin/catalog/menus/" + menu, null, s);
    }

    private String etag(UUID menu) {
        HttpResponse<String> r = get(ownerSession, menu);
        assertThat(r.statusCode()).isEqualTo(200);
        return r.headers().firstValue("ETag").orElseThrow();
    }

    private static String sections(List<String> names, List<List<UUID>> items) {
        ObjectNode b = AdminFixture.JSON.createObjectNode();
        ArrayNode s = b.putArray("sections");
        for (int i = 0; i < names.size(); i++) {
            ObjectNode sec = s.addObject().put("name", names.get(i));
            ArrayNode ids = sec.putArray("itemIds");
            items.get(i).forEach(id -> ids.add(id.toString()));
        }
        return b.toString();
    }

    private HttpResponse<String> putSections(Session s, UUID menu, String body, @Nullable String ifMatch) {
        return a.callIfMatch("PUT", "/admin/catalog/menus/" + menu + "/sections", body, s, ifMatch);
    }

    private HttpResponse<String> patch(Session s, UUID menu, String body, @Nullable String ifMatch) {
        return a.callIfMatch("PATCH", "/admin/catalog/menus/" + menu, body, s, ifMatch);
    }

    private static List<String> sectionNames(JsonNode menu) {
        List<String> out = new ArrayList<>();
        menu.get("sections").forEach(s -> out.add(s.get("name").asString()));
        return out;
    }

    // --- tests ---

    @Test
    void menuHoldsOnlyItemsCoveringItsScope() {
        UUID everywhere = item("MERCHANT", merchant);
        UUID coastOnly = item("GROUP", coast);
        UUID eastOnly = item("LOCATION", east);
        UUID westOnly = item("LOCATION", west);

        UUID eastMenu = menu("LOCATION", east);
        HttpResponse<String> ok = putSections(ownerSession, eastMenu,
                sections(List.of("Mains"), List.of(List.of(everywhere, coastOnly, eastOnly))), etag(eastMenu));
        assertThat(ok.statusCode()).as("a store menu may hold business-wide, group and own-store items").isEqualTo(200);
        assertThat(putSections(ownerSession, eastMenu, sections(List.of("Mains"), List.of(List.of(westOnly))), etag(eastMenu))
                .statusCode()).as("another store's item").isEqualTo(422);

        UUID coastMenu = menu("GROUP", coast);
        assertThat(putSections(ownerSession, coastMenu, sections(List.of("Mains"), List.of(List.of(everywhere, coastOnly))),
                etag(coastMenu)).statusCode()).isEqualTo(200);
        assertThat(putSections(ownerSession, coastMenu, sections(List.of("Mains"), List.of(List.of(eastOnly))), etag(coastMenu))
                .statusCode()).as("a group menu cannot hold one store's item").isEqualTo(422);

        UUID wideMenu = menu("MERCHANT", merchant);
        assertThat(putSections(ownerSession, wideMenu, sections(List.of("Mains"), List.of(List.of(coastOnly))), etag(wideMenu))
                .statusCode()).as("a business menu cannot hold a group item").isEqualTo(422);

        UUID otherItem;
        {
            UUID other = a.merchant();
            User stranger = a.user(other);
            a.grant(stranger, "OWNER", "MERCHANT", other);
            HttpResponse<String> r = a.call("POST", "/admin/catalog/items", AdminFixture.JSON.createObjectNode()
                    .put("name", "Theirs").put("taxCategory", "PREPARED_FOOD").put("basePriceCents", 100).put("currency", "USD")
                    .put("ownerScopeKind", "MERCHANT").put("ownerScopeId", other.toString()).toString(), a.session(stranger));
            otherItem = UUID.fromString(json(r).get("id").asString());
        }
        assertThat(putSections(ownerSession, wideMenu, sections(List.of("Mains"), List.of(List.of(otherItem))), etag(wideMenu))
                .statusCode()).as("another business's item is unknown here").isEqualTo(422);
    }

    @Test
    void sectionsReplaceAtomically() {
        UUID burger = item("MERCHANT", merchant);
        UUID fries = item("MERCHANT", merchant);
        UUID westOnly = item("LOCATION", west);
        UUID eastMenu = menu("LOCATION", east);

        HttpResponse<String> first = putSections(ownerSession, eastMenu,
                sections(List.of("Mains", "Sides"), List.of(List.of(burger), List.of(fries, burger))), etag(eastMenu));
        assertThat(first.statusCode()).isEqualTo(200);
        JsonNode view = json(get(ownerSession, eastMenu));
        assertThat(sectionNames(view)).containsExactly("Mains", "Sides");
        assertThat(view.get("sections").get(1).get("itemIds").get(0).asString()).as("order kept").isEqualTo(fries.toString());

        HttpResponse<String> bad = putSections(ownerSession, eastMenu,
                sections(List.of("Drinks", "Oops"), List.of(List.of(burger), List.of(westOnly))), etag(eastMenu));
        assertThat(bad.statusCode()).isEqualTo(422);
        assertThat(sectionNames(json(get(ownerSession, eastMenu)))).as("nothing half-written").containsExactly("Mains", "Sides");

        assertThat(putSections(ownerSession, eastMenu, sections(List.of(), List.of()), etag(eastMenu)).statusCode())
                .as("an empty menu is allowed").isEqualTo(200);
        assertThat(json(get(ownerSession, eastMenu)).get("sections")).isEmpty();
        assertThat(putSections(ownerSession, eastMenu, sections(List.of("Mains"), List.of(List.of(burger, burger))),
                etag(eastMenu)).statusCode()).as("an item twice in one section").isEqualTo(422);
    }

    @Test
    void patchNeedsIfMatch() {
        UUID m = menu("MERCHANT", merchant);
        String tag = etag(m);
        assertThat(tag).isEqualTo("\"0\"");

        assertThat(patch(ownerSession, m, "{\"name\":\"Brunch\"}", null).statusCode()).isEqualTo(428);
        assertThat(putSections(ownerSession, m, sections(List.of(), List.of()), null).statusCode()).isEqualTo(428);
        assertThat(patch(ownerSession, m, "{\"name\":\"Brunch\"}", "\"7\"").statusCode()).isEqualTo(412);

        HttpResponse<String> ok = patch(ownerSession, m, "{\"name\":\"Brunch\",\"channels\":[\"QR\"]}", tag);
        assertThat(ok.statusCode()).as(ok.body()).isEqualTo(200);
        assertThat(ok.headers().firstValue("ETag")).hasValue("\"1\"");
        JsonNode v = json(ok);
        assertThat(v.get("name").asString()).isEqualTo("Brunch");
        assertThat(v.get("channels").get(0).asString()).isEqualTo("QR");
        assertThat(v.get("channels")).hasSize(1);
        assertThat(v.get("hours")).as("hours untouched").hasSize(1);
        assertThat(patch(ownerSession, m, "{\"name\":\"Late\"}", tag).statusCode()).as("old tag is stale now").isEqualTo(412);

        assertThat(a.call("POST", "/admin/catalog/menus/" + m + "/archive", null, ownerSession).statusCode()).isEqualTo(204);
        assertThat(patch(ownerSession, m, "{\"name\":\"Late\"}", etag(m)).statusCode()).as("archived menus are frozen").isEqualTo(409);
        assertThat(json(get(ownerSession, m)).get("archived").asBoolean()).isTrue();

        assertThat(a.count("select count(*) from audit_event where entity_id = ? and action = 'CATALOG_MENU_CREATED'", m)).isOne();
        assertThat(a.count("select count(*) from audit_event where entity_id = ? and action = 'CATALOG_MENU_CHANGED'", m)).isOne();
        assertThat(a.count("select count(*) from audit_event where entity_id = ? and action = 'CATALOG_MENU_ARCHIVED'"
                + " and before ->> 'archived' = 'false' and after ->> 'archived' = 'true'", m)).as("before and after").isOne();
    }

    @Test
    void gmCanEditOwnStoreMenuOnly() {
        Session eastGm = sessionWith("GM", "LOCATION", east);
        assertThat(create(eastGm, menuBody("LOCATION", east, List.of("POS"))).statusCode()).isEqualTo(201);
        assertThat(create(eastGm, menuBody("LOCATION", west, List.of("POS"))).statusCode()).isEqualTo(403);
        assertThat(create(eastGm, menuBody("MERCHANT", merchant, List.of("POS"))).statusCode()).isEqualTo(403);

        UUID wide = menu("MERCHANT", merchant);
        assertThat(patch(eastGm, wide, "{\"name\":\"Mine\"}", etag(wide)).statusCode()).isEqualTo(403);
        assertThat(putSections(eastGm, wide, sections(List.of(), List.of()), etag(wide)).statusCode()).isEqualTo(403);
        assertThat(a.call("POST", "/admin/catalog/menus/" + wide + "/archive", null, eastGm).statusCode()).isEqualTo(403);

        UUID other = a.merchant();
        User stranger = a.user(other);
        a.grant(stranger, "OWNER", "MERCHANT", other);
        Session s = a.session(stranger);
        assertThat(get(s, wide).statusCode()).as("foreign ids are 404 before any 403").isEqualTo(404);
        assertThat(patch(s, wide, "{\"name\":\"x\"}", "\"0\"").statusCode()).isEqualTo(404);
        assertThat(create(s, menuBody("LOCATION", east, List.of("POS"))).statusCode()).isEqualTo(404);
        assertThat(a.call("GET", "/admin/catalog/menus", null, s).body()).doesNotContain(wide.toString());
    }

    @Test
    void leavingOutHoursMeansAlwaysOpen() {
        ObjectNode body = menuBody("MERCHANT", merchant, List.of("QR"));
        body.remove("hours");
        HttpResponse<String> r = create(ownerSession, body);
        assertThat(r.statusCode()).as(r.body()).isEqualTo(201);
        assertThat(json(get(ownerSession, UUID.fromString(json(r).get("id").asString()))).get("hours")).isEmpty();
    }

    @Test
    void badHoursAre422() {
        List<String> bad = List.of(
                "{\"hours\":[{\"days\":[\"MON\"],\"start\":\"11:00\",\"end\":\"11:00\"}]}",
                "{\"hours\":[{\"days\":[],\"start\":\"11:00\",\"end\":\"15:00\"}]}",
                "{\"hours\":[{\"days\":[\"FUNDAY\"],\"start\":\"11:00\",\"end\":\"15:00\"}]}",
                "{\"hours\":[{\"days\":[\"MON\",\"MON\"],\"start\":\"11:00\",\"end\":\"15:00\"}]}",
                "{\"hours\":[{\"days\":[\"MON\"],\"start\":\"25:00\",\"end\":\"15:00\"}]}",
                "{\"hours\":[{\"days\":[\"MON\"],\"end\":\"15:00\"}]}",
                "{\"channels\":[]}",
                "{\"channels\":[\"ONLINE\"]}",
                "{\"channels\":[\"POS\",\"POS\"]}");
        UUID m = menu("MERCHANT", merchant);
        for (String body : bad) {
            assertThat(patch(ownerSession, m, body, etag(m)).statusCode()).as(body).isEqualTo(422);
        }
        assertThat(etag(m)).as("nothing changed").isEqualTo("\"0\"");

        ObjectNode noChannels = menuBody("MERCHANT", merchant, List.of());
        assertThat(create(ownerSession, noChannels).statusCode()).isEqualTo(422);
        ObjectNode allDay = menuBody("MERCHANT", merchant, List.of("QR"));
        allDay.putArray("hours");
        HttpResponse<String> r = create(ownerSession, allDay);
        assertThat(r.statusCode()).as("no hours means always open").isEqualTo(201);
        assertThat(json(get(ownerSession, UUID.fromString(json(r).get("id").asString()))).get("hours")).isEmpty();

        HttpResponse<String> overnight = patch(ownerSession, m,
                "{\"hours\":[{\"days\":[\"FRI\",\"SAT\"],\"start\":\"22:00\",\"end\":\"02:00\"}]}", etag(m));
        assertThat(overnight.statusCode()).as("overnight is fine").isEqualTo(200);
        JsonNode w = json(overnight).get("hours").get(0);
        assertThat(w.get("start").asString()).isEqualTo("22:00");
        assertThat(w.get("end").asString()).isEqualTo("02:00");
        assertThat(w.get("days").toString()).isEqualTo("[\"FRI\",\"SAT\"]");
    }
}
