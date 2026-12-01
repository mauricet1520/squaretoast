package com.squaretoast.admin;

import static org.assertj.core.api.Assertions.assertThat;

import com.squaretoast.admin.AdminFixture.Session;
import com.squaretoast.admin.AdminFixture.User;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import javax.sql.DataSource;
import org.jspecify.annotations.Nullable;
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
import tools.jackson.databind.node.ObjectNode;

/**
 * K11 (docs/plans/kds-ops.md §10.9): kitchen settings in the back office, under admin auth. K11a prep time on the
 * catalog item (published to the store's menu item), K11b capacity and timer thresholds, K11c printers, K11d the
 * speed-of-service report. Foreign ids are 404 before any 403, as in the rest of the admin API.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
class KitchenAdminIT {

    @Container @ServiceConnection
    static final PostgreSQLContainer PG = new PostgreSQLContainer("postgres:17-alpine");

    @Autowired DataSource dataSource;
    @LocalServerPort int port;

    AdminFixture a;
    JdbcClient db;
    UUID merchant;
    UUID store;
    UUID otherStore; // another merchant's
    Session owner;
    Session staff;

    @BeforeEach
    void seed() {
        a = new AdminFixture(dataSource, port);
        db = JdbcClient.create(dataSource);
        merchant = a.merchant();
        store = a.location(merchant);
        otherStore = a.location(a.merchant());
        User o = a.user(merchant);
        a.grant(o, "OWNER", "MERCHANT", merchant);
        owner = a.session(o);
        User s = a.user(merchant);
        a.grant(s, "STAFF", "LOCATION", store);
        staff = a.session(s);
    }

    // --- helpers ---

    private static JsonNode json(HttpResponse<String> r) {
        return AdminFixture.JSON.readTree(r.body());
    }

    private static String tag(HttpResponse<String> r) {
        return r.headers().firstValue("ETag").orElseThrow();
    }

    /** A user holding only the given permissions, through a custom role at the store. */
    private Session only(String... permissions) {
        UUID role = UUID.randomUUID();
        db.sql("insert into role(id, merchant_id, name) values (?, ?, ?)").params(role, merchant, "Custom " + role).update();
        for (String p : permissions) {
            db.sql("insert into role_permission(role_id, permission) values (?, ?)").params(role, p).update();
        }
        User u = a.user(merchant);
        db.sql("insert into role_grant(id, user_id, role_id, scope_kind, scope_id) values (?, ?, ?, 'LOCATION', ?)")
                .params(UUID.randomUUID(), u.id(), role, store).update();
        return a.session(u);
    }

    private UUID station(UUID location, String name) {
        UUID id = UUID.randomUUID();
        db.sql("insert into kds_station(id, location_id, name) values (?, ?, ?)").params(id, location, name).update();
        return id;
    }

    private UUID item() {
        HttpResponse<String> r = a.call("POST", "/admin/catalog/items", AdminFixture.JSON.createObjectNode()
                .put("name", "Burger").put("taxCategory", "PREPARED_FOOD").put("temp", "HOT").put("defaultCourse", 2)
                .put("basePriceCents", 1299L).put("currency", "USD")
                .put("ownerScopeKind", "LOCATION").put("ownerScopeId", store.toString()).toString(), owner);
        assertThat(r.statusCode()).as(r.body()).isEqualTo(201);
        return UUID.fromString(json(r).get("id").asString());
    }

    private HttpResponse<String> setPrep(UUID item, @Nullable Integer prepS, Session s, @Nullable String ifMatch) {
        ObjectNode body = AdminFixture.JSON.createObjectNode();
        if (prepS == null) {
            body.putNull("prepS");
        } else {
            body.put("prepS", prepS);
        }
        return a.callIfMatch("PUT", "/admin/catalog/items/" + item + "/prep-time", body.toString(), s, ifMatch);
    }

    private String itemTag(UUID item) {
        return tag(a.call("GET", "/admin/catalog/items/" + item, null, owner));
    }

    private void publish() {
        long version = a.count("select catalog_version from merchant where id = ?", merchant);
        ObjectNode body = AdminFixture.JSON.createObjectNode().put("catalogVersion", version);
        body.putArray("locationIds").add(store.toString());
        HttpResponse<String> r = a.call("POST", "/admin/catalog/publish", body.toString(), owner);
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
    }

    private @Nullable Integer storePrep(UUID catalogItem) {
        return db.sql("""
                select m.prep_s from menu_item m join catalog_publication p on p.store_row_id = m.id
                where p.catalog_kind = 'ITEM' and p.catalog_id = ? and p.location_id = ?""")
                .params(catalogItem, store).query((rs, n) -> java.util.Optional.ofNullable(rs.getObject(1, Integer.class)))
                .single().orElse(null);
    }

    private String kitchenPath(UUID location) {
        return "/admin/locations/" + location + "/kitchen";
    }

    private ObjectNode kitchenBody(@Nullable Integer items, @Nullable Integer orders, int baseQuote, int warn, int late) {
        ObjectNode b = AdminFixture.JSON.createObjectNode();
        if (items == null) {
            b.putNull("itemsPer15m");
        } else {
            b.put("itemsPer15m", items);
        }
        if (orders == null) {
            b.putNull("ordersPer15m");
        } else {
            b.put("ordersPer15m", orders);
        }
        b.put("baseQuoteMin", baseQuote).put("warnAfterS", warn).put("lateAfterS", late);
        b.putArray("stations");
        return b;
    }

    private static ObjectNode stationTimes(UUID station, int warn, int late) {
        return AdminFixture.JSON.createObjectNode().put("stationId", station.toString()).put("warnAfterS", warn).put("lateAfterS", late);
    }

    private String printersPath(UUID location) {
        return "/admin/locations/" + location + "/printers";
    }

    private ObjectNode printerBody(String host) {
        return AdminFixture.JSON.createObjectNode().put("name", "Grill printer").put("host", host).put("port", 9100)
                .put("width", 42).put("mode", "FALLBACK");
    }

    private HttpResponse<String> speed(UUID location, Instant from, Instant to, Session s) {
        return a.call("GET", "/admin/locations/" + location + "/kitchen/speed?from=" + from + "&to=" + to, null, s);
    }

    // --- K11a: prep time ---

    @Test
    void prepTimeIsSetOnTheCatalogItemAndPublishedToTheStore() {
        UUID burger = item();
        publish();
        assertThat(storePrep(burger)).isNull();

        HttpResponse<String> r = setPrep(burger, 420, owner, itemTag(burger));
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        assertThat(json(r).get("prepS").asInt()).isEqualTo(420);
        assertThat(json(a.call("GET", "/admin/catalog/items/" + burger, null, owner)).get("prepS").asInt()).isEqualTo(420);
        assertThat(storePrep(burger)).isNull(); // not live until published
        publish();
        assertThat(storePrep(burger)).isEqualTo(420);

        assertThat(setPrep(burger, null, owner, itemTag(burger)).statusCode()).isEqualTo(200); // back to "start now"
        publish();
        assertThat(storePrep(burger)).isNull();
        assertThat(a.count("select count(*) from audit_event where action = 'CATALOG_ITEM_PREP_SET' and entity_id = ?", burger))
                .isEqualTo(2);
    }

    @Test
    void prepTimeIsCheckedLikeAnyItemEdit() {
        UUID burger = item();
        String tag = itemTag(burger);
        assertThat(setPrep(burger, 7201, owner, tag).statusCode()).isEqualTo(400);
        assertThat(setPrep(burger, -1, owner, tag).statusCode()).isEqualTo(400);
        assertThat(setPrep(burger, 60, owner, null).statusCode()).isEqualTo(428);
        assertThat(setPrep(burger, 60, owner, "\"99\"").statusCode()).isEqualTo(412);
        assertThat(setPrep(burger, 60, staff, tag).statusCode()).isEqualTo(403);
        assertThat(setPrep(UUID.randomUUID(), 60, owner, tag).statusCode()).isEqualTo(404);
        assertThat(setPrep(burger, 7200, owner, tag).statusCode()).isEqualTo(200);
    }

    @Test
    void aPublishWithoutPrepChangesKeepsTheStoreValue() {
        UUID burger = item();
        setPrep(burger, 300, owner, itemTag(burger));
        publish();
        assertThat(a.callIfMatch("PATCH", "/admin/catalog/items/" + burger, "{\"name\":\"Cheeseburger\"}", owner, itemTag(burger))
                .statusCode()).isEqualTo(200);
        publish();
        assertThat(storePrep(burger)).isEqualTo(300);
    }

    // --- K11b: capacity and timer thresholds ---

    @Test
    void kitchenSettingsStartAtTheDefaults() {
        HttpResponse<String> r = a.call("GET", kitchenPath(store), null, owner);
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        JsonNode k = json(r);
        assertThat(k.get("itemsPer15m").isNull()).isTrue();
        assertThat(k.get("ordersPer15m").isNull()).isTrue();
        assertThat(k.get("baseQuoteMin").asInt()).isEqualTo(15);
        assertThat(k.get("warnAfterS").asInt()).isEqualTo(480);
        assertThat(k.get("lateAfterS").asInt()).isEqualTo(900);
        assertThat(k.get("stations").size()).isZero();
        assertThat(tag(r)).isEqualTo("\"0\"");
    }

    @Test
    void kitchenSettingsSaveCapacityLocationTimesAndStationOverrides() {
        UUID grill = station(store, "Grill");
        UUID fry = station(store, "Fry");
        ObjectNode body = kitchenBody(40, 12, 20, 300, 600);
        body.withArray("stations").add(stationTimes(grill, 600, 1200));
        HttpResponse<String> r = a.callIfMatch("PUT", kitchenPath(store), body.toString(), owner, "\"0\"");
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        assertThat(tag(r)).isEqualTo("\"1\"");

        assertThat(a.count("select items_per_15m from kitchen_capacity where location_id = ?", store)).isEqualTo(40);
        assertThat(a.count("select orders_per_15m from kitchen_capacity where location_id = ?", store)).isEqualTo(12);
        assertThat(a.count("select base_quote_min from kitchen_capacity where location_id = ?", store)).isEqualTo(20);
        assertThat(a.count("select late_after_s from kds_alert_policy where location_id = ? and station_id is null", store))
                .isEqualTo(600);
        assertThat(a.count("select late_after_s from kds_alert_policy where location_id = ? and station_id = ?", store, grill))
                .isEqualTo(1200);

        // The station list is the whole list: Grill's override goes, Fry's comes.
        ObjectNode next = kitchenBody(null, null, 15, 300, 600);
        next.withArray("stations").add(stationTimes(fry, 200, 400));
        assertThat(a.callIfMatch("PUT", kitchenPath(store), next.toString(), owner, "\"1\"").statusCode()).isEqualTo(200);
        assertThat(a.count("select count(*) from kds_alert_policy where location_id = ? and station_id = ?", store, grill)).isZero();
        assertThat(a.count("select count(*) from kds_alert_policy where location_id = ? and station_id = ?", store, fry)).isEqualTo(1);
        JsonNode k = json(a.call("GET", kitchenPath(store), null, owner));
        assertThat(k.get("itemsPer15m").isNull()).isTrue();
        assertThat(k.get("stations").get(0).get("stationId").asString()).isEqualTo(fry.toString());
        assertThat(a.count("select count(*) from audit_event where action = 'KITCHEN_SETTINGS_UPDATED' and location_id = ?", store))
                .isEqualTo(2);
    }

    @Test
    void kitchenSettingsAreChecked() {
        String ok = kitchenBody(40, null, 15, 300, 600).toString();
        assertThat(a.callIfMatch("PUT", kitchenPath(store), ok, owner, null).statusCode()).isEqualTo(428);
        assertThat(a.callIfMatch("PUT", kitchenPath(store), ok, owner, "\"5\"").statusCode()).isEqualTo(412);
        assertThat(a.callIfMatch("PUT", kitchenPath(store), kitchenBody(0, null, 15, 300, 600).toString(), owner, "\"0\"")
                .statusCode()).isEqualTo(400);
        assertThat(a.callIfMatch("PUT", kitchenPath(store), kitchenBody(null, -3, 15, 300, 600).toString(), owner, "\"0\"")
                .statusCode()).isEqualTo(400);
        assertThat(a.callIfMatch("PUT", kitchenPath(store), kitchenBody(null, null, 0, 300, 600).toString(), owner, "\"0\"")
                .statusCode()).isEqualTo(400);
        assertThat(a.callIfMatch("PUT", kitchenPath(store), kitchenBody(null, null, 15, 600, 600).toString(), owner, "\"0\"")
                .statusCode()).isEqualTo(400); // late must be after warn
        ObjectNode foreignStation = kitchenBody(null, null, 15, 300, 600);
        foreignStation.withArray("stations").add(stationTimes(station(otherStore, "Theirs"), 100, 200));
        assertThat(a.callIfMatch("PUT", kitchenPath(store), foreignStation.toString(), owner, "\"0\"").statusCode())
                .isEqualTo(422);
        assertThat(a.call("GET", kitchenPath(store), null, staff).statusCode()).isEqualTo(403);
        assertThat(a.callIfMatch("PUT", kitchenPath(store), ok, staff, "\"0\"").statusCode()).isEqualTo(403);
        assertThat(a.call("GET", kitchenPath(otherStore), null, owner).statusCode()).isEqualTo(404);
        assertThat(a.count("select count(*) from kitchen_capacity where location_id = ?", store)).isZero();
    }

    // --- K11c: printers ---

    @Test
    void printersAreAddedChangedAndRemoved() {
        UUID grill = station(store, "Grill");
        ObjectNode body = printerBody("192.168.1.50").put("stationId", grill.toString());
        HttpResponse<String> made = a.call("POST", printersPath(store), body.toString(), owner);
        assertThat(made.statusCode()).as(made.body()).isEqualTo(201);
        String id = json(made).get("id").asString();

        JsonNode list = json(a.call("GET", printersPath(store), null, owner));
        assertThat(list.size()).isEqualTo(1);
        assertThat(list.get(0).get("host").asString()).isEqualTo("192.168.1.50");
        assertThat(list.get(0).get("mode").asString()).isEqualTo("FALLBACK");
        assertThat(list.get(0).get("stationId").asString()).isEqualTo(grill.toString());

        HttpResponse<String> changed = a.callIfMatch("PUT", printersPath(store) + "/" + id,
                printerBody("10.0.0.9").put("mode", "ALWAYS").put("width", 48).toString(), owner, "\"0\"");
        assertThat(changed.statusCode()).as(changed.body()).isEqualTo(200);
        assertThat(tag(changed)).isEqualTo("\"1\"");
        assertThat(a.callIfMatch("PUT", printersPath(store) + "/" + id, printerBody("10.0.0.9").toString(), owner, "\"0\"")
                .statusCode()).isEqualTo(412);

        assertThat(a.call("DELETE", printersPath(store) + "/" + id, null, owner).statusCode()).isEqualTo(204);
        assertThat(json(a.call("GET", printersPath(store), null, owner)).size()).isZero();
        assertThat(a.count("select count(*) from audit_event where entity_kind = 'kitchen_printer' and location_id = ?", store))
                .isEqualTo(3);
    }

    @Test
    void printersOnlyPointAtTheLocalNetwork() {
        for (String host : new String[] {"8.8.8.8", "printer.example.com", "127.0.0.1", "10.0.0.256", ""}) {
            assertThat(a.call("POST", printersPath(store), printerBody(host).toString(), owner).statusCode()).as(host).isEqualTo(400);
        }
        assertThat(a.call("POST", printersPath(store), printerBody("10.0.0.9").put("width", 50).toString(), owner).statusCode())
                .isEqualTo(400);
        assertThat(a.call("POST", printersPath(store), printerBody("10.0.0.9").put("mode", "SOMETIMES").toString(), owner)
                .statusCode()).isEqualTo(400);
        assertThat(a.call("POST", printersPath(store), printerBody("10.0.0.9").put("port", 70000).toString(), owner).statusCode())
                .isEqualTo(400);
        assertThat(a.call("POST", printersPath(store), printerBody("10.0.0.9").put("stationId", station(otherStore, "X").toString())
                .toString(), owner).statusCode()).isEqualTo(422);
        assertThat(a.call("POST", printersPath(store), printerBody("10.0.0.9").toString(), staff).statusCode()).isEqualTo(403);
        assertThat(a.call("POST", printersPath(otherStore), printerBody("10.0.0.9").toString(), owner).statusCode()).isEqualTo(404);
        assertThat(a.call("DELETE", printersPath(store) + "/" + UUID.randomUUID(), null, owner).statusCode()).isEqualTo(404);
        assertThat(a.count("select count(*) from kitchen_printer where location_id = ?", store)).isZero();
    }

    @Test
    void printerNamesAreUniquePerStoreIgnoringCase() {
        assertThat(a.call("POST", printersPath(store), printerBody("10.0.0.9").toString(), owner).statusCode()).isEqualTo(201);
        assertThat(a.call("POST", printersPath(store), printerBody("10.0.0.10").put("name", " grill PRINTER ").toString(), owner)
                .statusCode()).isEqualTo(409);
        HttpResponse<String> other = a.call("POST", printersPath(store), printerBody("10.0.0.10").put("name", "Expo").toString(), owner);
        assertThat(other.statusCode()).isEqualTo(201);
        String otherId = json(other).get("id").asText();
        assertThat(a.callIfMatch("PUT", printersPath(store) + "/" + otherId, printerBody("10.0.0.10").toString(), owner, "\"0\"")
                .statusCode()).isEqualTo(409);
        assertThat(a.callIfMatch("PUT", printersPath(store) + "/" + otherId,
                printerBody("10.0.0.10").put("name", "EXPO").toString(), owner, "\"0\"").statusCode()).isEqualTo(200);
        assertThat(a.count("select count(*) from audit_event where entity_kind = 'kitchen_printer' and location_id = ?", store))
                .isEqualTo(3);
    }

    @Test
    void aStoreHasAtMostTwentyPrinters() {
        for (int i = 1; i <= 20; i++) {
            assertThat(a.call("POST", printersPath(store), printerBody("10.0.0." + i).put("name", "P" + i).toString(), owner)
                    .statusCode()).as("printer " + i).isEqualTo(201);
        }
        assertThat(a.call("POST", printersPath(store), printerBody("10.0.0.21").put("name", "P21").toString(), owner)
                .statusCode()).isEqualTo(422);
        assertThat(a.count("select count(*) from kitchen_printer where location_id = ?", store)).isEqualTo(20);
    }

    // --- K11d: speed report ---

    @Test
    void speedReportNeedsSalesReports() {
        Instant to = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        Instant from = to.minus(7, ChronoUnit.DAYS);
        HttpResponse<String> r = speed(store, from, to, owner);
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        assertThat(json(r).get("fireToReady").get("count").asInt()).isZero();
        assertThat(json(r).get("stations").size()).isZero();
        assertThat(speed(store, from, to, only("REPORTS_SALES")).statusCode()).isEqualTo(200);
        assertThat(speed(store, from, to, only("REPORTS_LABOR")).statusCode()).isEqualTo(403);
        assertThat(speed(store, from, to, staff).statusCode()).isEqualTo(403);
        assertThat(speed(otherStore, from, to, owner).statusCode()).isEqualTo(404);
    }

    @Test
    void speedReportRangeIsChecked() {
        Instant to = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        assertThat(speed(store, to, to, owner).statusCode()).isEqualTo(400);
        assertThat(speed(store, to, to.minus(1, ChronoUnit.HOURS), owner).statusCode()).isEqualTo(400);
        assertThat(speed(store, to.minus(93, ChronoUnit.DAYS), to, owner).statusCode()).isEqualTo(400);
        assertThat(speed(store, to.minus(92, ChronoUnit.DAYS), to, owner).statusCode()).isEqualTo(200);
        assertThat(a.call("GET", "/admin/locations/" + store + "/kitchen/speed?from=yesterday&to=" + to, null, owner).statusCode())
                .isEqualTo(400);
    }
}
