package com.squaretoast.admin;

import static org.assertj.core.api.Assertions.assertThat;

import com.squaretoast.admin.AdminFixture.Session;
import com.squaretoast.admin.AdminFixture.User;
import com.squaretoast.testsupport.MenuFixture;
import java.net.http.HttpResponse;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Slice B7: publishing copies the catalog into each store's own menu rows (what the POS, KDS and QR read). Rows are
 * updated in place, never deleted; store-only fields are kept; a publish needs MENU_PUBLISH at every store, a fresh
 * catalog version, and writes all of its stores or none.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
class CatalogPublishIT {

    @Container @ServiceConnection
    static final PostgreSQLContainer PG = new PostgreSQLContainer("postgres:17-alpine");

    @Autowired DataSource dataSource;
    @LocalServerPort int port;

    AdminFixture a;
    MenuFixture m;
    JdbcClient db;
    UUID merchant;
    UUID east;
    UUID west;
    UUID north;
    UUID coast; // east + west
    Session ownerSession;

    @BeforeEach
    void seed() {
        a = new AdminFixture(dataSource, port);
        m = new MenuFixture(dataSource, port);
        db = JdbcClient.create(dataSource);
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

    private UUID item(String scopeKind, UUID scopeId, long cents) {
        HttpResponse<String> r = a.call("POST", "/admin/catalog/items", AdminFixture.JSON.createObjectNode()
                .put("name", "Burger").put("taxCategory", "PREPARED_FOOD").put("temp", "HOT").put("defaultCourse", 2)
                .put("basePriceCents", cents).put("currency", "USD")
                .put("ownerScopeKind", scopeKind).put("ownerScopeId", scopeId.toString()).toString(), ownerSession);
        assertThat(r.statusCode()).isEqualTo(201);
        return id(r);
    }

    private UUID group(String scopeKind, UUID scopeId, int min, int max) {
        HttpResponse<String> r = a.call("POST", "/admin/catalog/modifier-groups", AdminFixture.JSON.createObjectNode()
                .put("name", "Add-ons").put("minSelect", min).put("maxSelect", max)
                .put("ownerScopeKind", scopeKind).put("ownerScopeId", scopeId.toString()).toString(), ownerSession);
        assertThat(r.statusCode()).isEqualTo(201);
        return id(r);
    }

    private UUID option(UUID group, String name, long delta) {
        HttpResponse<String> r = a.call("POST", "/admin/catalog/modifier-groups/" + group + "/options",
                AdminFixture.JSON.createObjectNode().put("name", name).put("priceDeltaCents", delta).put("currency", "USD")
                        .toString(), ownerSession);
        assertThat(r.statusCode()).isEqualTo(201);
        return id(r);
    }

    private void link(UUID item, UUID group) {
        assertThat(a.call("PUT", "/admin/catalog/items/" + item + "/modifier-groups/" + group, "{\"sort\":0}", ownerSession)
                .statusCode()).isEqualTo(204);
    }

    private void itemOverride(UUID item, UUID location, long cents) {
        assertThat(a.call("PUT", "/admin/catalog/items/" + item + "/price-overrides/" + location, "{\"priceCents\":" + cents + "}",
                ownerSession).statusCode()).isEqualTo(204);
    }

    private HttpResponse<String> preview(Session s, UUID location) {
        return a.call("GET", "/admin/catalog/publish/preview?locationId=" + location, null, s);
    }

    private long catalogVersion() {
        return a.count("select catalog_version from merchant where id = ?", merchant);
    }

    private HttpResponse<String> publish(Session s, @org.jspecify.annotations.Nullable Long version, UUID... locations) {
        ObjectNode body = AdminFixture.JSON.createObjectNode();
        ArrayNode ids = body.putArray("locationIds");
        for (UUID l : locations) {
            ids.add(l.toString());
        }
        if (version != null) {
            body.put("catalogVersion", version);
        }
        return a.call("POST", "/admin/catalog/publish", body.toString(), s);
    }

    private JsonNode publishNow(UUID... locations) {
        HttpResponse<String> r = publish(ownerSession, catalogVersion(), locations);
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        return json(r);
    }

    private UUID storeRow(String kind, UUID catalogId, UUID location) {
        return db.sql("select store_row_id from catalog_publication where catalog_kind = ? and catalog_id = ? and location_id = ?")
                .params(kind, catalogId, location).query(UUID.class).single();
    }

    private long storeItemPrice(UUID storeItem) {
        return db.sql("select price_cents from menu_item where id = ?").params(storeItem).query(Long.class).single();
    }

    private boolean active(String table, UUID id) {
        return db.sql("select active from " + table + " where id = ?").params(id).query(Boolean.class).single();
    }

    private Session sessionWith(String role, String scopeKind, UUID scopeId) {
        User u = a.user(merchant);
        a.grant(u, role, scopeKind, scopeId);
        return a.session(u);
    }

    private long catalogRows(UUID location) {
        return a.count("select count(*) from catalog_publication where location_id = ?", location);
    }

    // --- tests ---

    @Test
    void publishCreatesStoreRowsWithResolvedPrices() {
        UUID burger = item("MERCHANT", merchant, 1299);
        itemOverride(burger, east, 1499);
        UUID addOns = group("MERCHANT", merchant, 0, 2);
        UUID cheese = option(addOns, "Cheese", 100);
        assertThat(a.call("PUT", "/admin/catalog/modifier-options/" + cheese + "/price-overrides/" + east,
                "{\"priceDeltaCents\":150}", ownerSession).statusCode()).isEqualTo(204);
        link(burger, addOns);

        JsonNode runs = publishNow(east, west).get("runs");
        assertThat(runs.size()).isEqualTo(2);
        assertThat(runs.get(0).get("added").asInt()).as("item, group and option").isEqualTo(3);

        UUID eastBurger = storeRow("ITEM", burger, east);
        assertThat(storeItemPrice(eastBurger)).isEqualTo(1499);
        assertThat(storeItemPrice(storeRow("ITEM", burger, west))).isEqualTo(1299);
        assertThat(db.sql("select name || '|' || tax_category || '|' || temp || '|' || default_course || '|' || location_id from menu_item where id = ?")
                .params(eastBurger).query(String.class).single()).isEqualTo("Burger|PREPARED_FOOD|HOT|2|" + east);

        JsonNode menu = m.menu(east);
        assertThat(MenuFixture.menuItem(menu, eastBurger).get("priceCents").asLong()).isEqualTo(1499);
        UUID eastCheese = storeRow("OPTION", cheese, east);
        assertThat(MenuFixture.menuOption(menu, eastBurger, eastCheese).get("priceDeltaCents").asLong()).isEqualTo(150);
        assertThat(db.sql("select price_delta_cents from modifier_option where id = ?").params(storeRow("OPTION", cheese, west))
                .query(Long.class).single()).isEqualTo(100);
        assertThat(db.sql("select min_select || '/' || max_select from modifier_group where id = ?")
                .params(storeRow("GROUP", addOns, east)).query(String.class).single()).isEqualTo("0/2");
        assertThat(catalogRows(north)).as("not in the request").isZero();
    }

    @Test
    void republishUpdatesInPlaceAndKeepsOrderHistory() {
        UUID burger = item("MERCHANT", merchant, 1299);
        publishNow(east);
        UUID eastBurger = storeRow("ITEM", burger, east);
        UUID order = m.order(east, eastBurger, 1);

        assertThat(a.callIfMatch("PATCH", "/admin/catalog/items/" + burger, "{\"basePriceCents\":1599}", ownerSession, "\"0\"")
                .statusCode()).isEqualTo(200);
        JsonNode run = publishNow(east).get("runs").get(0);
        assertThat(run.get("changed").asInt()).isEqualTo(1);
        assertThat(run.get("added").asInt()).isZero();

        assertThat(storeRow("ITEM", burger, east)).as("same row, so order history still points at it").isEqualTo(eastBurger);
        assertThat(storeItemPrice(eastBurger)).isEqualTo(1599);
        assertThat(a.count("select count(*) from menu_item where location_id = ?", east)).isEqualTo(1);
        assertThat(a.count("select unit_price_cents from order_line where order_id = ?", order))
                .as("an open order keeps its snapshot price").isEqualTo(1299);
    }

    @Test
    void archivedOrUncoveredItemIsDeactivatedNotDeleted() {
        UUID burger = item("MERCHANT", merchant, 1299);
        UUID coastSpecial = item("GROUP", coast, 899);
        UUID addOns = group("MERCHANT", merchant, 0, 2);
        UUID cheese = option(addOns, "Cheese", 100);
        UUID bacon = option(addOns, "Bacon", 200);
        link(burger, addOns);
        publishNow(east, north);
        assertThat(a.count("select count(*) from catalog_publication where location_id = ? and catalog_id = ?", north, coastSpecial))
                .as("north is not in coast").isZero();
        UUID eastBurger = storeRow("ITEM", burger, east);
        UUID eastSpecial = storeRow("ITEM", coastSpecial, east);
        UUID eastBacon = storeRow("OPTION", bacon, east);

        a.call("POST", "/admin/catalog/items/" + burger + "/archive", null, ownerSession);
        a.call("POST", "/admin/catalog/modifier-options/" + bacon + "/archive", null, ownerSession);
        db.sql("delete from location_group_member where group_id = ? and location_id = ?").params(coast, east).update();
        JsonNode run = publishNow(east).get("runs").get(0);

        assertThat(active("menu_item", eastBurger)).isFalse();
        assertThat(active("menu_item", eastSpecial)).as("east left coast").isFalse();
        assertThat(active("modifier_option", eastBacon)).isFalse();
        assertThat(active("modifier_option", storeRow("OPTION", cheese, east))).isTrue();
        assertThat(run.get("deactivated").asInt()).isGreaterThanOrEqualTo(3);
        assertThat(a.count("select count(*) from menu_item where id in (?, ?)", eastBurger, eastSpecial)).as("never deleted").isEqualTo(2);

        UUID fries = item("MERCHANT", merchant, 399);
        UUID sides = group("MERCHANT", merchant, 0, 1);
        option(sides, "Ketchup", 0);
        link(fries, sides);
        publishNow(east);
        assertThat(a.call("DELETE", "/admin/catalog/items/" + fries + "/modifier-groups/" + sides, null, ownerSession).statusCode())
                .isEqualTo(204);
        publishNow(east);
        assertThat(a.count("select count(*) from menu_item_modifier_group where menu_item_id = ?", storeRow("ITEM", fries, east)))
                .as("an unlinked group leaves the store item").isZero();
    }

    @Test
    void storeOnlyFieldsSurvivePublish() {
        UUID burger = item("MERCHANT", merchant, 1299);
        UUID handMade = m.menuItem(east, "Local pie", 500);
        publishNow(east);
        UUID eastBurger = storeRow("ITEM", burger, east);
        UUID grill = UUID.randomUUID();
        db.sql("insert into kds_station(id, location_id, name) values (?, ?, 'Grill')").params(grill, east).update();
        db.sql("update menu_item set kds_station_id = ?, visible_qr = false where id = ?").params(grill, eastBurger).update();
        UUID buns = m.trackedInventory(east, "Buns", 0);
        m.itemConsumes(eastBurger, buns, 1);
        db.sql("update inventory_item set manually_86ed = true where id = ?").params(buns).update();

        assertThat(a.callIfMatch("PATCH", "/admin/catalog/items/" + burger, "{\"name\":\"Cheeseburger\"}", ownerSession, "\"0\"")
                .statusCode()).isEqualTo(200);
        publishNow(east);

        assertThat(db.sql("select name from menu_item where id = ?").params(eastBurger).query(String.class).single())
                .isEqualTo("Cheeseburger");
        assertThat(db.sql("select kds_station_id from menu_item where id = ?").params(eastBurger).query(UUID.class).single())
                .isEqualTo(grill);
        assertThat(db.sql("select visible_qr from menu_item where id = ?").params(eastBurger).query(Boolean.class).single()).isFalse();
        assertThat(a.count("select count(*) from inventory_consumption where menu_item_id = ?", eastBurger)).isEqualTo(1);
        assertThat(db.sql("select manually_86ed from inventory_item where id = ?").params(buns).query(Boolean.class).single()).isTrue();
        assertThat(active("menu_item", handMade)).as("a hand-made store item is left alone").isTrue();
    }

    @Test
    void previewMatchesPublish() {
        UUID burger = item("MERCHANT", merchant, 1299);
        UUID addOns = group("MERCHANT", merchant, 0, 1);
        option(addOns, "Cheese", 100);
        link(burger, addOns);

        JsonNode p = json(preview(ownerSession, east));
        assertThat(p.get("catalogVersion").asLong()).isEqualTo(catalogVersion());
        assertThat(p.get("added").asInt()).isEqualTo(3);
        assertThat(p.get("changes").toString()).contains(burger.toString(), "ADDED", "1299");
        JsonNode run = publishNow(east).get("runs").get(0);
        assertThat(run.get("added").asInt()).isEqualTo(p.get("added").asInt());
        assertThat(run.get("changed").asInt()).isEqualTo(p.get("changed").asInt());
        assertThat(run.get("deactivated").asInt()).isEqualTo(p.get("deactivated").asInt());

        JsonNode after = json(preview(ownerSession, east));
        assertThat(after.get("added").asInt() + after.get("changed").asInt() + after.get("deactivated").asInt())
                .as("nothing left to publish").isZero();
        assertThat(a.count("select count(*) from catalog_publication where location_id = ?", west)).as("preview writes nothing").isZero();

        itemOverride(burger, east, 1499);
        JsonNode changed = json(preview(ownerSession, east));
        assertThat(changed.get("changed").asInt()).isEqualTo(1);
        assertThat(changed.get("changes").get(0).get("change").asString()).isEqualTo("CHANGED");
        assertThat(changed.get("changes").get(0).get("oldPriceCents").asLong()).isEqualTo(1299);
        assertThat(changed.get("changes").get(0).get("newPriceCents").asLong()).isEqualTo(1499);
    }

    @Test
    void staleCatalogVersionIs412() {
        UUID burger = item("MERCHANT", merchant, 1299);
        long v = catalogVersion();
        itemOverride(burger, east, 1499);
        assertThat(catalogVersion()).as("an override bumps the catalog version").isGreaterThan(v);
        assertThat(publish(ownerSession, v, east).statusCode()).isEqualTo(412);
        assertThat(publish(ownerSession, null, east).statusCode()).isEqualTo(428);

        long v2 = catalogVersion();
        db.sql("delete from location_group_member where group_id = ? and location_id = ?").params(coast, west).update();
        assertThat(catalogVersion()).as("store coverage changed").isGreaterThan(v2);
        assertThat(catalogRows(east)).isZero();
        assertThat(publish(ownerSession, catalogVersion(), east).statusCode()).isEqualTo(200);
    }

    @Test
    void needsMenuPublishAtEachStore() {
        item("MERCHANT", merchant, 1299);
        Session eastGm = sessionWith("GM", "LOCATION", east);
        Session coastAdmin = sessionWith("GROUP_ADMIN", "GROUP", coast);
        long v = catalogVersion();

        assertThat(preview(eastGm, east).statusCode()).isEqualTo(403);
        assertThat(publish(eastGm, v, east).statusCode()).as("GMs lack MENU_PUBLISH").isEqualTo(403);
        assertThat(publish(coastAdmin, v, east, north).statusCode()).isEqualTo(403);
        assertThat(catalogRows(east)).as("nothing written when any store is refused").isZero();
        assertThat(publish(coastAdmin, v, east).statusCode()).isEqualTo(200);
        assertThat(publish(ownerSession, catalogVersion()).statusCode()).as("no stores").isEqualTo(400);
    }

    @Test
    void foreignLocationIs404() {
        item("MERCHANT", merchant, 1299);
        UUID other = a.merchant();
        UUID otherLocation = a.location(other);
        User stranger = a.user(other);
        a.grant(stranger, "OWNER", "MERCHANT", other);
        Session s = a.session(stranger);

        assertThat(preview(ownerSession, otherLocation).statusCode()).isEqualTo(404);
        assertThat(publish(ownerSession, catalogVersion(), east, otherLocation).statusCode()).isEqualTo(404);
        assertThat(preview(s, east).statusCode()).isEqualTo(404);
        assertThat(publish(s, 0L, east).statusCode()).isEqualTo(404);
        assertThat(catalogRows(east)).isZero();
    }

    @Test
    void lineThatCouldGoBelowZeroBlocksPublish() {
        UUID kids = item("MERCHANT", merchant, 100);
        UUID swaps = group("MERCHANT", merchant, 0, 1);
        option(swaps, "No bun", -150);
        link(kids, swaps);

        assertThat(publish(ownerSession, catalogVersion(), east).statusCode()).isEqualTo(422);
        assertThat(preview(ownerSession, east).statusCode()).as("the preview says so too").isEqualTo(422);
        assertThat(catalogRows(east)).isZero();

        itemOverride(kids, east, 150);
        assertThat(publish(ownerSession, catalogVersion(), east).statusCode()).as("exactly zero is fine").isEqualTo(200);
    }

    @Test
    void publishIsAllOrNothingPerStore() {
        item("MERCHANT", merchant, 1299);
        UUID westKids = item("LOCATION", west, 50);
        UUID westSwaps = group("LOCATION", west, 1, 1);
        option(westSwaps, "No bun", -100);
        link(westKids, westSwaps);

        assertThat(publish(ownerSession, catalogVersion(), east, west).statusCode()).isEqualTo(422);
        assertThat(catalogRows(east)).as("east is not half-published").isZero();
        assertThat(catalogRows(west)).isZero();
        assertThat(a.count("select count(*) from publish_run where merchant_id = ?", merchant)).isZero();
    }

    @Test
    void publishSendsMenuChanged() {
        item("MERCHANT", merchant, 1299);
        long before = a.count("select menu_version from location where id = ?", east);
        JsonNode run = publishNow(east).get("runs").get(0);

        long after = a.count("select menu_version from location where id = ?", east);
        assertThat(after).isGreaterThan(before);
        assertThat(run.get("menuVersion").asLong()).isEqualTo(after);
        assertThat(a.count("select count(*) from realtime_event where location_id = ? and topic = 'menu'", east)).isEqualTo(1);
        assertThat(a.count("select (payload->>'menuVersion')::bigint from realtime_event where location_id = ? and topic = 'menu'", east))
                .isEqualTo(after);
        assertThat(a.count("select count(*) from realtime_event where location_id = ? and topic = 'menu'", west)).isZero();
    }

    @Test
    void unchangedStoreGetsNoNewMenuVersion() {
        UUID burger = item("MERCHANT", merchant, 1299);
        publishNow(east);
        UUID eastBurger = storeRow("ITEM", burger, east);
        long menuVersion = a.count("select menu_version from location where id = ?", east);
        long rowVersion = a.count("select version from menu_item where id = ?", eastBurger);

        JsonNode run = publishNow(east).get("runs").get(0);
        assertThat(run.get("menuVersion").asLong()).isEqualTo(menuVersion);
        assertThat(a.count("select menu_version from location where id = ?", east)).as("devices need not reload").isEqualTo(menuVersion);
        assertThat(a.count("select count(*) from realtime_event where location_id = ? and topic = 'menu'", east)).isEqualTo(1);
        assertThat(a.count("select version from menu_item where id = ?", eastBurger)).as("an unchanged row is not rewritten")
                .isEqualTo(rowVersion);
        assertThat(a.count("select count(*) from audit_event where merchant_id = ? and action = 'CATALOG_PUBLISHED'", merchant))
                .as("the publish itself is still recorded").isEqualTo(2);
    }

    @Test
    void missingStoreRowIsRecreated() {
        UUID burger = item("MERCHANT", merchant, 1299);
        publishNow(east);
        UUID gone = storeRow("ITEM", burger, east);
        db.sql("delete from menu_item where id = ?").params(gone).update();

        JsonNode run = publishNow(east).get("runs").get(0);
        assertThat(run.get("added").asInt()).isEqualTo(1);
        UUID again = storeRow("ITEM", burger, east);
        assertThat(again).isNotEqualTo(gone);
        assertThat(storeItemPrice(again)).isEqualTo(1299);
    }

    @Test
    void storeCurrencyChangeBumpsCatalogVersion() {
        a.count("with x as (insert into currency(code, minor_digits) values ('CAD', 2) on conflict do nothing returning 1) select count(*) from x");
        long v = catalogVersion();
        db.sql("update location set currency = 'CAD' where id = ?").params(north).update();
        assertThat(catalogVersion()).isGreaterThan(v);
    }

    @Test
    void everyPublishWritesOneAuditEventPerStore() {
        item("MERCHANT", merchant, 1299);
        publishNow(east, west);

        assertThat(a.count("select count(*) from audit_event where merchant_id = ? and action = 'CATALOG_PUBLISHED'", merchant))
                .isEqualTo(2);
        assertThat(a.count("select count(*) from audit_event where action = 'CATALOG_PUBLISHED' and location_id = ?", east))
                .isEqualTo(1);
        assertThat(a.count("select count(*) from publish_run where merchant_id = ?", merchant)).isEqualTo(2);
        assertThat(a.count("select added from publish_run where location_id = ?", west)).isEqualTo(1);
    }

    // --- Slice B8: menus ---

    private UUID catalogMenu(String scopeKind, UUID scopeId, UUID... items) {
        ObjectNode b = AdminFixture.JSON.createObjectNode().put("name", "Lunch")
                .put("ownerScopeKind", scopeKind).put("ownerScopeId", scopeId.toString());
        b.putArray("channels").add("POS").add("QR");
        ObjectNode w = b.putArray("hours").addObject().put("start", "11:00").put("end", "15:00");
        w.putArray("days").add("MON").add("TUE").add("WED").add("THU").add("FRI");
        HttpResponse<String> r = a.call("POST", "/admin/catalog/menus", b.toString(), ownerSession);
        assertThat(r.statusCode()).as(r.body()).isEqualTo(201);
        UUID menu = id(r);
        ObjectNode sections = AdminFixture.JSON.createObjectNode();
        ArrayNode ids = sections.putArray("sections").addObject().put("name", "Mains").putArray("itemIds");
        for (UUID i : items) {
            ids.add(i.toString());
        }
        assertThat(a.callIfMatch("PUT", "/admin/catalog/menus/" + menu + "/sections", sections.toString(), ownerSession,
                menuTag(menu)).statusCode()).isEqualTo(200);
        return menu;
    }

    private String menuTag(UUID menu) {
        return a.call("GET", "/admin/catalog/menus/" + menu, null, ownerSession).headers().firstValue("ETag").orElseThrow();
    }

    private java.util.List<UUID> sectionItems(UUID storeMenu) {
        return db.sql("""
                select si.menu_item_id from menu_section s join menu_section_item si on si.section_id = s.id
                where s.menu_id = ? order by s.sort, si.sort""").params(storeMenu).query(UUID.class).list();
    }

    @Test
    void publishCopiesMenusAndTurnsOffArchivedOnes() {
        UUID burger = item("MERCHANT", merchant, 1299);
        UUID lunch = catalogMenu("MERCHANT", merchant, burger);

        JsonNode preview = json(preview(ownerSession, east));
        boolean listed = false;
        for (JsonNode c : preview.get("changes")) {
            listed |= c.get("kind").asString().equals("MENU") && c.get("change").asString().equals("ADDED");
        }
        assertThat(listed).as("preview lists the new menu").isTrue();
        assertThat(publishNow(east).get("runs").get(0).get("added").asInt()).as("item and menu").isEqualTo(2);

        UUID eastLunch = storeRow("MENU", lunch, east);
        assertThat(active("menu", eastLunch)).isTrue();
        assertThat(db.sql("select name || '|' || location_id from menu where id = ?").params(eastLunch).query(String.class).single())
                .isEqualTo("Lunch|" + east);
        assertThat(db.sql("select channel from menu_channel where menu_id = ? order by channel").params(eastLunch)
                .query(String.class).list()).containsExactly("POS", "QR");
        assertThat(db.sql("select dow_mask || '|' || start_local || '|' || end_local from menu_hours where menu_id = ?")
                .params(eastLunch).query(String.class).list()).containsExactly("31|11:00:00|15:00:00");
        assertThat(sectionItems(eastLunch)).containsExactly(storeRow("ITEM", burger, east));
        assertThat(m.menu(east).get("menus").get(0).get("id").asString()).isEqualTo(eastLunch.toString());

        long menuVersion = a.count("select menu_version from location where id = ?", east);
        JsonNode again = publishNow(east).get("runs").get(0);
        assertThat(again.get("changed").asInt() + again.get("added").asInt()).as("nothing to do").isZero();
        assertThat(a.count("select menu_version from location where id = ?", east)).isEqualTo(menuVersion);

        assertThat(a.callIfMatch("PATCH", "/admin/catalog/menus/" + lunch, "{\"name\":\"Brunch\"}", ownerSession, menuTag(lunch))
                .statusCode()).isEqualTo(200);
        assertThat(publishNow(east).get("runs").get(0).get("changed").asInt()).isEqualTo(1);
        assertThat(storeRow("MENU", lunch, east)).as("updated in place").isEqualTo(eastLunch);
        assertThat(db.sql("select name from menu where id = ?").params(eastLunch).query(String.class).single()).isEqualTo("Brunch");

        assertThat(a.call("POST", "/admin/catalog/menus/" + lunch + "/archive", null, ownerSession).statusCode()).isEqualTo(204);
        assertThat(publishNow(east).get("runs").get(0).get("deactivated").asInt()).isEqualTo(1);
        assertThat(active("menu", eastLunch)).as("turned off, not deleted").isFalse();
        assertThat(m.menu(east).get("menus")).isEmpty();
    }

    @Test
    void sectionSkipsItemsNotAtTheStore() {
        UUID burger = item("MERCHANT", merchant, 1299);
        UUID fries = item("MERCHANT", merchant, 399);
        UUID lunch = catalogMenu("MERCHANT", merchant, burger, fries);
        assertThat(a.call("POST", "/admin/catalog/items/" + fries + "/archive", null, ownerSession).statusCode()).isEqualTo(204);

        publishNow(east);
        assertThat(sectionItems(storeRow("MENU", lunch, east))).containsExactly(storeRow("ITEM", burger, east));

        UUID coastLunch = catalogMenu("GROUP", coast, burger);
        publishNow(north);
        assertThat(a.count("select count(*) from catalog_publication where catalog_kind = 'MENU' and catalog_id = ?"
                + " and location_id = ?", coastLunch, north)).as("north is not in the coast group").isZero();
    }

    @Test
    void menuChangeBumpsCatalogVersion() {
        UUID burger = item("MERCHANT", merchant, 1299);
        long v0 = catalogVersion();
        UUID lunch = catalogMenu("MERCHANT", merchant, burger);
        long v1 = catalogVersion();
        assertThat(v1).as("create and sections").isGreaterThan(v0);
        assertThat(publish(ownerSession, v0, east).statusCode()).isEqualTo(412);

        assertThat(a.callIfMatch("PATCH", "/admin/catalog/menus/" + lunch,
                "{\"hours\":[{\"days\":[\"SAT\"],\"start\":\"10:00\",\"end\":\"14:00\"}]}", ownerSession, menuTag(lunch))
                .statusCode()).isEqualTo(200);
        long v2 = catalogVersion();
        assertThat(v2).isGreaterThan(v1);
        assertThat(a.callIfMatch("PATCH", "/admin/catalog/menus/" + lunch, "{\"channels\":[\"QR\"]}", ownerSession, menuTag(lunch))
                .statusCode()).isEqualTo(200);
        assertThat(catalogVersion()).isGreaterThan(v2);
        publishNow(east);
        UUID eastLunch = storeRow("MENU", lunch, east);
        assertThat(db.sql("select channel from menu_channel where menu_id = ?").params(eastLunch).query(String.class).list())
                .containsExactly("QR");
        assertThat(db.sql("select dow_mask from menu_hours where menu_id = ?").params(eastLunch).query(Integer.class).list())
                .containsExactly(1 << 5);
    }
}
