package com.squaretoast.admin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.squaretoast.admin.AdminFixture.Session;
import com.squaretoast.admin.AdminFixture.User;
import java.net.http.HttpResponse;
import org.jspecify.annotations.Nullable;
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
 * Slice B6: modifier groups ("Burger temp", "Add-ons") and options in the catalog, owned by the business, a group or
 * one store, linked to catalog items and priced per store. MENU_EDIT at the owner scope changes them; any price change
 * needs PRICE_EDIT where it applies. Foreign ids are 404 before any 403. Archived groups and options are frozen.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
class ModifierCatalogIT {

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
    Session ownerSession;

    @BeforeEach
    void seed() {
        a = new AdminFixture(dataSource, port);
        merchant = a.merchant();
        east = a.location(merchant);
        west = a.location(merchant);
        north = a.location(merchant);
        coast = a.group(merchant, east, west);
        User owner = a.user(merchant);
        a.grant(owner, "OWNER", "MERCHANT", merchant);
        ownerSession = a.session(owner);
    }

    // --- helpers ---

    private static JsonNode json(HttpResponse<String> r) {
        return AdminFixture.JSON.readTree(r.body());
    }

    private static UUID id(HttpResponse<String> r) {
        return UUID.fromString(json(r).get("id").asString());
    }

    private static ObjectNode groupBody(String scopeKind, UUID scopeId, int min, int max) {
        return AdminFixture.JSON.createObjectNode().put("name", "Add-ons").put("minSelect", min).put("maxSelect", max)
                .put("ownerScopeKind", scopeKind).put("ownerScopeId", scopeId.toString());
    }

    private HttpResponse<String> createGroup(Session s, ObjectNode body) {
        return a.call("POST", "/admin/catalog/modifier-groups", body.toString(), s);
    }

    private UUID group(String scopeKind, UUID scopeId, int min, int max) {
        HttpResponse<String> r = createGroup(ownerSession, groupBody(scopeKind, scopeId, min, max));
        assertThat(r.statusCode()).isEqualTo(201);
        return id(r);
    }

    private HttpResponse<String> addOption(Session s, UUID group, long deltaCents, String currency) {
        return a.call("POST", "/admin/catalog/modifier-groups/" + group + "/options", AdminFixture.JSON.createObjectNode()
                .put("name", "Cheese").put("priceDeltaCents", deltaCents).put("currency", currency).put("sort", 0).toString(), s);
    }

    private UUID option(UUID group, long deltaCents) {
        HttpResponse<String> r = addOption(ownerSession, group, deltaCents, "USD");
        assertThat(r.statusCode()).isEqualTo(201);
        return id(r);
    }

    private UUID item(String scopeKind, UUID scopeId) {
        HttpResponse<String> r = a.call("POST", "/admin/catalog/items", AdminFixture.JSON.createObjectNode()
                .put("name", "Burger").put("taxCategory", "PREPARED_FOOD").put("basePriceCents", 1299).put("currency", "USD")
                .put("ownerScopeKind", scopeKind).put("ownerScopeId", scopeId.toString()).toString(), ownerSession);
        assertThat(r.statusCode()).isEqualTo(201);
        return id(r);
    }

    private HttpResponse<String> getGroup(Session s, UUID group) {
        return a.call("GET", "/admin/catalog/modifier-groups/" + group, null, s);
    }

    private String etag(UUID group) {
        HttpResponse<String> r = getGroup(ownerSession, group);
        assertThat(r.statusCode()).isEqualTo(200);
        return r.headers().firstValue("ETag").orElseThrow();
    }

    private HttpResponse<String> patchGroup(Session s, UUID group, String body, @Nullable String ifMatch) {
        return a.callIfMatch("PATCH", "/admin/catalog/modifier-groups/" + group, body, s, ifMatch);
    }

    private HttpResponse<String> patchOption(Session s, UUID option, String body) {
        return a.call("PATCH", "/admin/catalog/modifier-options/" + option, body, s);
    }

    private HttpResponse<String> archiveOption(Session s, UUID option) {
        return a.call("POST", "/admin/catalog/modifier-options/" + option + "/archive", null, s);
    }

    private HttpResponse<String> archiveGroup(Session s, UUID group) {
        return a.call("POST", "/admin/catalog/modifier-groups/" + group + "/archive", null, s);
    }

    private HttpResponse<String> setOverride(Session s, UUID option, UUID location, long deltaCents) {
        return a.call("PUT", "/admin/catalog/modifier-options/" + option + "/price-overrides/" + location,
                "{\"priceDeltaCents\":" + deltaCents + "}", s);
    }

    private HttpResponse<String> removeOverride(Session s, UUID option, UUID location) {
        return a.call("DELETE", "/admin/catalog/modifier-options/" + option + "/price-overrides/" + location, null, s);
    }

    private HttpResponse<String> link(Session s, UUID item, UUID group) {
        return a.call("PUT", "/admin/catalog/items/" + item + "/modifier-groups/" + group, "{\"sort\":0}", s);
    }

    private HttpResponse<String> unlink(Session s, UUID item, UUID group) {
        return a.call("DELETE", "/admin/catalog/items/" + item + "/modifier-groups/" + group, null, s);
    }

    private long events(String action) {
        return a.count("select count(*) from audit_event where merchant_id = ? and action = ?", merchant, action);
    }

    private Session sessionWith(String role, String scopeKind, UUID scopeId) {
        User u = a.user(merchant);
        a.grant(u, role, scopeKind, scopeId);
        return a.session(u);
    }

    // --- tests ---

    @Test
    void minMaxSelectValidated() {
        assertThat(createGroup(ownerSession, groupBody("MERCHANT", merchant, -1, 1)).statusCode()).isEqualTo(400);
        assertThat(createGroup(ownerSession, groupBody("MERCHANT", merchant, 0, 0)).statusCode()).isEqualTo(400);
        assertThat(createGroup(ownerSession, groupBody("MERCHANT", merchant, 2, 1)).statusCode()).as("max below min").isEqualTo(400);
        assertThat(createGroup(ownerSession, groupBody("MERCHANT", merchant, 0, 1).put("name", " ")).statusCode()).isEqualTo(400);
        assertThat(createGroup(ownerSession, groupBody("MERCHANT", merchant, 0, 1).put("name", "x".repeat(81))).statusCode())
                .isEqualTo(400);

        HttpResponse<String> ok = createGroup(ownerSession, groupBody("MERCHANT", merchant, 1, 3));
        assertThat(ok.statusCode()).isEqualTo(201);
        assertThat(ok.headers().firstValue("ETag")).hasValue("\"0\"");
        JsonNode g = json(getGroup(ownerSession, id(ok)));
        assertThat(g.get("minSelect").asInt()).isEqualTo(1);
        assertThat(g.get("maxSelect").asInt()).isEqualTo(3);
        assertThat(g.get("ownerScopeKind").asString()).isEqualTo("MERCHANT");

        assertThat(patchGroup(ownerSession, id(ok), "{\"maxSelect\":0}", "\"0\"").statusCode()).isEqualTo(400);
        assertThat(patchGroup(ownerSession, id(ok), "{\"minSelect\":4}", "\"0\"").statusCode()).as("min above max").isEqualTo(400);
    }

    @Test
    void minSelectAboveLiveOptionsIs422() {
        UUID temp = group("MERCHANT", merchant, 2, 2);
        UUID rare = option(temp, 0);
        UUID burger = item("MERCHANT", merchant);

        assertThat(link(ownerSession, burger, temp).statusCode()).as("2 required, 1 option").isEqualTo(422);
        option(temp, 0);
        assertThat(link(ownerSession, burger, temp).statusCode()).isEqualTo(204);
        assertThat(archiveOption(ownerSession, rare).statusCode()).as("would leave a linked group unanswerable").isEqualTo(422);
        assertThat(patchGroup(ownerSession, temp, "{\"minSelect\":3,\"maxSelect\":3}", etag(temp)).statusCode()).isEqualTo(422);
        assertThat(a.count("select count(*) from catalog_item_modifier_group where item_id = ?", burger)).isEqualTo(1);
    }

    @Test
    void negativeDeltaAllowed() {
        UUID g = group("MERCHANT", merchant, 0, 1);
        HttpResponse<String> r = addOption(ownerSession, g, -50, "USD");
        assertThat(r.statusCode()).as("no cheese, -$0.50").isEqualTo(201);
        assertThat(json(getGroup(ownerSession, g)).get("options").get(0).get("priceDeltaCents").asLong()).isEqualTo(-50);
        assertThat(setOverride(ownerSession, id(r), east, -75).statusCode()).isEqualTo(204);
    }

    @Test
    void overrideByLocation() {
        UUID g = group("MERCHANT", merchant, 0, 1);
        UUID cheese = option(g, 100);

        assertThat(setOverride(ownerSession, cheese, east, 150).statusCode()).isEqualTo(204);
        JsonNode o = json(getGroup(ownerSession, g)).get("options").get(0);
        assertThat(o.get("priceDeltaCents").asLong()).isEqualTo(100);
        assertThat(o.get("overrides").get(0).get("locationId").asString()).isEqualTo(east.toString());
        assertThat(o.get("overrides").get(0).get("priceDeltaCents").asLong()).isEqualTo(150);

        assertThat(removeOverride(ownerSession, cheese, east).statusCode()).isEqualTo(204);
        assertThat(json(getGroup(ownerSession, g)).get("options").get(0).get("overrides").size()).isZero();

        UUID eastOnly = group("LOCATION", east, 0, 1);
        UUID side = option(eastOnly, 100);
        assertThat(setOverride(ownerSession, side, west, 50).statusCode()).as("not sold at west").isEqualTo(422);
    }

    @Test
    void overrideOutsideScopeIs403() {
        UUID g = group("MERCHANT", merchant, 0, 1);
        UUID cheese = option(g, 100);
        Session coastAdmin = sessionWith("GROUP_ADMIN", "GROUP", coast);
        Session eastGm = sessionWith("GM", "LOCATION", east);

        assertThat(setOverride(coastAdmin, cheese, north, 50).statusCode()).isEqualTo(403);
        assertThat(setOverride(coastAdmin, cheese, east, 50).statusCode()).as("PRICE_EDIT at their own store").isEqualTo(204);
        assertThat(removeOverride(eastGm, cheese, east).statusCode()).as("GMs lack PRICE_EDIT").isEqualTo(403);
        assertThat(setOverride(eastGm, cheese, east, 10).statusCode()).isEqualTo(403);
        assertThat(patchOption(coastAdmin, cheese, "{\"priceDeltaCents\":1}").statusCode())
                .as("the base delta of a business-wide option").isEqualTo(403);
        assertThat(patchGroup(coastAdmin, g, "{\"name\":\"Ours\"}", "\"0\"").statusCode()).isEqualTo(403);

        UUID northOnly = group("LOCATION", north, 0, 1);
        assertThat(getGroup(coastAdmin, northOnly).statusCode()).as("not their store").isEqualTo(403);
        assertThat(a.call("GET", "/admin/catalog/modifier-groups", null, coastAdmin).body())
                .contains(g.toString()).doesNotContain(northOnly.toString());
    }

    @Test
    void gmMayAddOwnStoreGroupButNotPricedOption() {
        Session eastGm = sessionWith("GM", "LOCATION", east);

        HttpResponse<String> r = createGroup(eastGm, groupBody("LOCATION", east, 0, 2));
        assertThat(r.statusCode()).isEqualTo(201);
        UUID local = id(r);
        HttpResponse<String> free = addOption(eastGm, local, 0, "USD");
        assertThat(free.statusCode()).isEqualTo(201);
        assertThat(addOption(eastGm, local, 100, "USD").statusCode()).as("a priced option needs PRICE_EDIT").isEqualTo(403);
        assertThat(patchOption(eastGm, id(free), "{\"priceDeltaCents\":25}").statusCode()).isEqualTo(403);
        assertThat(patchOption(eastGm, id(free), "{\"name\":\"Pickles\"}").statusCode()).isEqualTo(200);

        assertThat(createGroup(eastGm, groupBody("LOCATION", west, 0, 1)).statusCode()).isEqualTo(403);
        assertThat(createGroup(eastGm, groupBody("MERCHANT", merchant, 0, 1)).statusCode()).isEqualTo(403);

        UUID eastBurger = item("LOCATION", east);
        assertThat(link(eastGm, eastBurger, local).statusCode()).isEqualTo(204);
        UUID businessBurger = item("MERCHANT", merchant);
        UUID business = group("MERCHANT", merchant, 0, 1);
        assertThat(link(eastGm, businessBurger, business).statusCode()).as("MENU_EDIT only at their store").isEqualTo(403);
    }

    @Test
    void foreignIdsAre404() {
        UUID g = group("MERCHANT", merchant, 0, 1);
        UUID cheese = option(g, 100);
        UUID burger = item("MERCHANT", merchant);
        UUID other = a.merchant();
        UUID otherLocation = a.location(other);
        User stranger = a.user(other);
        a.grant(stranger, "OWNER", "MERCHANT", other);
        Session s = a.session(stranger);
        HttpResponse<String> theirs = createGroup(s, groupBody("MERCHANT", other, 0, 1));
        assertThat(theirs.statusCode()).isEqualTo(201);

        assertThat(getGroup(s, g).statusCode()).isEqualTo(404);
        assertThat(patchGroup(s, g, "{\"name\":\"Ours\"}", "\"0\"").statusCode()).isEqualTo(404);
        assertThat(archiveGroup(s, g).statusCode()).isEqualTo(404);
        assertThat(addOption(s, g, 0, "USD").statusCode()).isEqualTo(404);
        assertThat(patchOption(s, cheese, "{\"name\":\"Ours\"}").statusCode()).isEqualTo(404);
        assertThat(archiveOption(s, cheese).statusCode()).isEqualTo(404);
        assertThat(setOverride(s, cheese, otherLocation, 1).statusCode()).isEqualTo(404);
        assertThat(setOverride(ownerSession, cheese, otherLocation, 1).statusCode()).isEqualTo(404);
        assertThat(link(s, burger, g).statusCode()).isEqualTo(404);
        assertThat(link(ownerSession, burger, id(theirs)).statusCode()).isEqualTo(404);
        assertThat(a.call("GET", "/admin/catalog/modifier-groups", null, s).body()).doesNotContain(g.toString());
        assertThat(a.count("select count(*) from catalog_item_modifier_group where item_id = ?", burger)).isZero();
    }

    @Test
    void storeGroupCannotLinkToBusinessItem() {
        UUID businessBurger = item("MERCHANT", merchant);
        UUID coastBurger = item("GROUP", coast);
        UUID eastBurger = item("LOCATION", east);
        UUID northBurger = item("LOCATION", north);
        UUID business = group("MERCHANT", merchant, 0, 1);
        UUID coastGroup = group("GROUP", coast, 0, 1);
        UUID eastGroup = group("LOCATION", east, 0, 1);

        assertThat(link(ownerSession, businessBurger, eastGroup).statusCode()).isEqualTo(422);
        assertThat(link(ownerSession, businessBurger, coastGroup).statusCode()).isEqualTo(422);
        assertThat(link(ownerSession, northBurger, coastGroup).statusCode()).as("north is not in coast").isEqualTo(422);
        assertThat(link(ownerSession, northBurger, eastGroup).statusCode()).isEqualTo(422);

        assertThat(link(ownerSession, businessBurger, business).statusCode()).isEqualTo(204);
        assertThat(link(ownerSession, eastBurger, business).statusCode()).isEqualTo(204);
        assertThat(link(ownerSession, coastBurger, coastGroup).statusCode()).isEqualTo(204);
        assertThat(link(ownerSession, eastBurger, coastGroup).statusCode()).as("east is in coast").isEqualTo(204);
        assertThat(link(ownerSession, eastBurger, eastGroup).statusCode()).isEqualTo(204);
        assertThat(unlink(ownerSession, eastBurger, eastGroup).statusCode()).isEqualTo(204);
        assertThat(a.count("select count(*) from catalog_item_modifier_group where item_id = ?", eastBurger)).isEqualTo(2);
    }

    @Test
    void otherCurrencyIs422() {
        a.count("with x as (insert into currency(code, minor_digits) values ('CAD', 2) on conflict do nothing returning 1) select count(*) from x");
        UUID g = group("MERCHANT", merchant, 0, 1);
        HttpResponse<String> cad = addOption(ownerSession, g, 100, "CAD");
        assertThat(cad.statusCode()).isEqualTo(201);
        assertThat(addOption(ownerSession, g, 100, "ZZZ").statusCode()).as("unknown currency").isEqualTo(400);

        UUID burger = item("MERCHANT", merchant);
        assertThat(link(ownerSession, burger, g).statusCode()).as("a CAD option on a USD item").isEqualTo(422);
        assertThat(setOverride(ownerSession, id(cad), east, 50).statusCode()).as("a USD store").isEqualTo(422);
    }

    @Test
    void otherCurrencyOptionOnLinkedGroupIs422() {
        a.count("with x as (insert into currency(code, minor_digits) values ('CAD', 2) on conflict do nothing returning 1) select count(*) from x");
        UUID g = group("MERCHANT", merchant, 0, 1);
        UUID burger = item("MERCHANT", merchant);
        assertThat(link(ownerSession, burger, g).statusCode()).isEqualTo(204);

        assertThat(addOption(ownerSession, g, 100, "CAD").statusCode()).as("the group is on a USD item").isEqualTo(422);
        assertThat(addOption(ownerSession, g, 100, "USD").statusCode()).isEqualTo(201);
        assertThat(a.count("select count(*) from catalog_modifier_option where group_id = ?", g)).isEqualTo(1);
    }

    @Test
    void ownerScopeNeverChangesInTheDatabase() {
        UUID g = group("LOCATION", east, 0, 1);
        UUID burger = item("LOCATION", east);
        UUID other = a.merchant();
        UUID otherLocation = a.location(other);

        assertThatThrownBy(() -> a.count("with x as (update catalog_modifier_group set merchant_id = ?, owner_scope_id = ? "
                + "where id = ? returning 1) select count(*) from x", other, otherLocation, g)).isInstanceOf(Exception.class);
        assertThatThrownBy(() -> a.count("with x as (update catalog_modifier_group set owner_scope_id = ? "
                + "where id = ? returning 1) select count(*) from x", west, g)).isInstanceOf(Exception.class);
        assertThatThrownBy(() -> a.count("with x as (update catalog_item set merchant_id = ?, owner_scope_id = ? "
                + "where id = ? returning 1) select count(*) from x", other, otherLocation, burger)).isInstanceOf(Exception.class);
        assertThat(a.count("select count(*) from catalog_modifier_group where id = ? and owner_scope_id = ?", g, east)).isEqualTo(1);
    }

    @Test
    void archivedGroupAndOptionFrozen() {
        UUID g = group("MERCHANT", merchant, 0, 1);
        UUID cheese = option(g, 100);
        UUID bacon = option(g, 200);
        UUID burger = item("MERCHANT", merchant);

        assertThat(archiveOption(ownerSession, cheese).statusCode()).isEqualTo(204);
        assertThat(archiveOption(ownerSession, cheese).statusCode()).isEqualTo(204);
        assertThat(patchOption(ownerSession, cheese, "{\"name\":\"Brie\"}").statusCode()).isEqualTo(409);
        assertThat(setOverride(ownerSession, cheese, east, 1).statusCode()).isEqualTo(409);
        assertThat(json(getGroup(ownerSession, g)).get("options").get(0).get("archived").asBoolean()).isTrue();

        String tag = etag(g);
        assertThat(archiveGroup(ownerSession, g).statusCode()).isEqualTo(204);
        assertThat(patchGroup(ownerSession, g, "{\"name\":\"Old\"}", etag(g)).statusCode()).isEqualTo(409);
        assertThat(addOption(ownerSession, g, 0, "USD").statusCode()).isEqualTo(409);
        assertThat(patchOption(ownerSession, bacon, "{\"name\":\"Ham\"}").statusCode()).as("its options freeze too").isEqualTo(409);
        assertThat(setOverride(ownerSession, bacon, east, 1).statusCode()).isEqualTo(409);
        assertThat(link(ownerSession, burger, g).statusCode()).isEqualTo(409);
        assertThat(etag(g)).as("archiving bumps the version").isNotEqualTo(tag);
        assertThat(a.call("GET", "/admin/catalog/modifier-groups", null, ownerSession).body()).doesNotContain(g.toString());
        assertThat(a.call("GET", "/admin/catalog/modifier-groups?archived=true", null, ownerSession).body()).contains(g.toString());
    }

    @Test
    void staleIfMatchReturns412() {
        UUID g = group("MERCHANT", merchant, 0, 1);

        assertThat(patchGroup(ownerSession, g, "{\"name\":\"Sides\"}", null).statusCode()).isEqualTo(428);
        assertThat(patchGroup(ownerSession, g, "{\"name\":\"Sides\"}", "\"5\"").statusCode()).isEqualTo(412);
        HttpResponse<String> ok = patchGroup(ownerSession, g, "{\"name\":\"Sides\"}", "\"0\"");
        assertThat(ok.statusCode()).isEqualTo(200);
        assertThat(ok.headers().firstValue("ETag")).hasValue("\"1\"");
        assertThat(json(ok).get("name").asString()).isEqualTo("Sides");
        assertThat(patchGroup(ownerSession, g, "{\"name\":\"Extras\"}", "\"0\"").statusCode()).isEqualTo(412);
    }

    @Test
    void everyChangeWritesOneAuditEvent() {
        UUID g = group("MERCHANT", merchant, 0, 1);
        patchGroup(ownerSession, g, "{\"name\":\"Sides\"}", "\"0\"");
        UUID cheese = option(g, 100);
        patchOption(ownerSession, cheese, "{\"priceDeltaCents\":125}");
        patchOption(ownerSession, cheese, "{\"priceDeltaCents\":125}"); // the same again is not a change
        setOverride(ownerSession, cheese, east, 150);
        setOverride(ownerSession, cheese, east, 150);
        removeOverride(ownerSession, cheese, east);
        removeOverride(ownerSession, cheese, east);
        UUID burger = item("MERCHANT", merchant);
        link(ownerSession, burger, g);
        link(ownerSession, burger, g);
        unlink(ownerSession, burger, g);
        unlink(ownerSession, burger, g);
        archiveOption(ownerSession, cheese);
        archiveOption(ownerSession, cheese);
        archiveGroup(ownerSession, g);
        archiveGroup(ownerSession, g);

        assertThat(events("MODIFIER_GROUP_CREATED")).isEqualTo(1);
        assertThat(events("MODIFIER_GROUP_UPDATED")).isEqualTo(1);
        assertThat(events("MODIFIER_GROUP_ARCHIVED")).isEqualTo(1);
        assertThat(events("MODIFIER_OPTION_CREATED")).isEqualTo(1);
        assertThat(events("MODIFIER_OPTION_UPDATED")).isEqualTo(1);
        assertThat(events("MODIFIER_OPTION_ARCHIVED")).isEqualTo(1);
        assertThat(events("OPTION_PRICE_OVERRIDE_SET")).isEqualTo(1);
        assertThat(events("OPTION_PRICE_OVERRIDE_REMOVED")).isEqualTo(1);
        assertThat(events("ITEM_MODIFIER_GROUP_LINKED")).isEqualTo(1);
        assertThat(events("ITEM_MODIFIER_GROUP_UNLINKED")).isEqualTo(1);
        assertThat(a.count("select count(*) from audit_event where action = 'OPTION_PRICE_OVERRIDE_SET' and location_id = ?", east))
                .isEqualTo(1);
    }
}
