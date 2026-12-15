package com.squaretoast.admin;

import static org.assertj.core.api.Assertions.assertThat;

import com.squaretoast.admin.AdminFixture.Session;
import com.squaretoast.admin.AdminFixture.User;
import com.squaretoast.testsupport.DeviceFixture;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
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
 * Slice B12a: discount rules owned by the business, a group or one store, changed with MENU_EDIT at that scope. A comp
 * is a 100% item discount that always needs a manager. Open discounts need a cap. The POS sees the rules live at its
 * store, with no publish step.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
class DiscountRuleIT {

    @Container @ServiceConnection
    static final PostgreSQLContainer PG = new PostgreSQLContainer("postgres:17-alpine");

    @Autowired DataSource dataSource;
    @LocalServerPort int port;

    AdminFixture a;
    UUID merchant;
    UUID east;
    UUID west;
    UUID coast; // east only
    Session owner;

    @BeforeEach
    void seed() {
        a = new AdminFixture(dataSource, port);
        merchant = a.merchant();
        east = a.location(merchant);
        west = a.location(merchant);
        coast = a.group(merchant, east);
        User o = a.user(merchant);
        a.grant(o, "OWNER", "MERCHANT", merchant);
        owner = a.session(o);
    }

    private static JsonNode json(HttpResponse<String> r) {
        return AdminFixture.JSON.readTree(r.body());
    }

    private static ObjectNode pct(String name, long ppm, String scopeKind, UUID scopeId) {
        return AdminFixture.JSON.createObjectNode().put("name", name).put("kind", "PCT").put("pctPpm", ppm)
                .put("appliesTo", "CHECK").put("ownerScopeKind", scopeKind).put("ownerScopeId", scopeId.toString());
    }

    private HttpResponse<String> create(Session s, ObjectNode body) {
        return a.call("POST", "/admin/discounts", body.toString(), s);
    }

    private UUID created(ObjectNode body) {
        HttpResponse<String> r = create(owner, body);
        assertThat(r.statusCode()).as(r.body()).isEqualTo(201);
        return UUID.fromString(json(r).get("id").asString());
    }

    private Session sessionFor(String role, String scopeKind, UUID scopeId) {
        User u = a.user(merchant);
        a.grant(u, role, scopeKind, scopeId);
        return a.session(u);
    }

    @Test
    void needsMenuEditAtScope() {
        Session gmEast = sessionFor("GM", "LOCATION", east);
        Session lead = sessionFor("SHIFT_LEAD", "LOCATION", east);
        assertThat(create(gmEast, pct("Regulars", 100_000, "LOCATION", east)).statusCode()).isEqualTo(201);
        assertThat(create(gmEast, pct("Regulars", 100_000, "LOCATION", west)).statusCode()).as("not their store").isEqualTo(403);
        assertThat(create(gmEast, pct("Regulars", 100_000, "MERCHANT", merchant)).statusCode()).isEqualTo(403);
        assertThat(create(lead, pct("Regulars", 100_000, "LOCATION", east)).statusCode()).as("no MENU_EDIT").isEqualTo(403);
        UUID business = created(pct("Staff meal", 500_000, "MERCHANT", merchant));
        assertThat(a.call("GET", "/admin/discounts/" + business, null, gmEast).statusCode()).as("a store manager reads it").isEqualTo(200);
        assertThat(a.call("GET", "/admin/discounts", null, gmEast).statusCode()).isEqualTo(200);
        assertThat(json(a.call("GET", "/admin/discounts", null, gmEast)).size()).isEqualTo(2);
        assertThat(a.callIfMatch("PATCH", "/admin/discounts/" + business, "{\"name\":\"Crew\"}", gmEast, "\"0\"").statusCode())
                .isEqualTo(403);
    }

    @Test
    void openKindNeedsCap() {
        ObjectNode open = AdminFixture.JSON.createObjectNode().put("name", "Manager's call").put("kind", "OPEN_PCT")
                .put("appliesTo", "CHECK").put("ownerScopeKind", "MERCHANT").put("ownerScopeId", merchant.toString());
        assertThat(create(owner, open).statusCode()).isEqualTo(400);
        assertThat(create(owner, open.deepCopy().put("maxPctPpm", 1_000_001)).statusCode()).isEqualTo(400);
        assertThat(create(owner, open.deepCopy().put("maxPctPpm", 250_000)).statusCode()).isEqualTo(201);
        ObjectNode amount = open.deepCopy().put("kind", "OPEN_AMOUNT");
        assertThat(create(owner, amount).statusCode()).isEqualTo(400);
        assertThat(create(owner, amount.deepCopy().put("maxAmountCents", 0)).statusCode()).isEqualTo(400);
        assertThat(create(owner, amount.deepCopy().put("maxAmountCents", 2_000)).statusCode()).isEqualTo(201);
        assertThat(create(owner, pct("Too much", 1_000_001, "MERCHANT", merchant)).statusCode()).isEqualTo(400);
        assertThat(create(owner, pct("Nothing", 0, "MERCHANT", merchant)).statusCode()).isEqualTo(400);
        ObjectNode fixed = AdminFixture.JSON.createObjectNode().put("name", "$5 off").put("kind", "AMOUNT").put("amountCents", 500)
                .put("appliesTo", "CHECK").put("ownerScopeKind", "MERCHANT").put("ownerScopeId", merchant.toString());
        assertThat(create(owner, fixed).statusCode()).isEqualTo(201);
        assertThat(create(owner, fixed.deepCopy().put("amountCents", -5)).statusCode()).isEqualTo(400);
        assertThat(create(owner, fixed.deepCopy().put("kind", "BOGO")).statusCode()).isEqualTo(400);
        ObjectNode bad = pct("Bad hours", 100_000, "MERCHANT", merchant);
        bad.putObject("schedule").put("start", "16:00").put("end", "16:00");
        assertThat(create(owner, bad).statusCode()).isEqualTo(400);
    }

    @Test
    void compIsItemOnlyAndNeedsApproval() {
        ObjectNode comp = AdminFixture.JSON.createObjectNode().put("name", "Comp").put("comp", true).put("appliesTo", "ITEM")
                .put("ownerScopeKind", "MERCHANT").put("ownerScopeId", merchant.toString());
        assertThat(create(owner, comp.deepCopy().put("appliesTo", "CHECK")).statusCode()).isEqualTo(400);
        assertThat(create(owner, comp.deepCopy().put("needsApproval", false)).statusCode()).isEqualTo(400);
        UUID id = created(comp);
        JsonNode v = json(a.call("GET", "/admin/discounts/" + id, null, owner));
        assertThat(v.get("comp").asBoolean()).isTrue();
        assertThat(v.get("kind").asString()).isEqualTo("PCT");
        assertThat(v.get("pctPpm").asLong()).isEqualTo(1_000_000);
        assertThat(v.get("needsApproval").asBoolean()).isTrue();
        assertThat(a.callIfMatch("PATCH", "/admin/discounts/" + id, "{\"needsApproval\":false}", owner, "\"0\"").statusCode())
                .isEqualTo(400);
    }

    @Test
    void editIsAuditedAndNeedsIfMatch() {
        ObjectNode body = pct("Happy hour", 200_000, "GROUP", coast);
        body.putObject("schedule").put("start", "16:00").put("end", "18:00").putArray("days").add("FRIDAY");
        UUID id = created(body);
        assertThat(a.count("select count(*) from audit_event where merchant_id = ? and action = 'DISCOUNT_CHANGED'", merchant))
                .isEqualTo(1);
        HttpResponse<String> got = a.call("GET", "/admin/discounts/" + id, null, owner);
        assertThat(got.headers().firstValue("ETag")).contains("\"0\"");
        assertThat(json(got).get("schedule").get("days").get(0).asString()).isEqualTo("FRIDAY");
        assertThat(a.callIfMatch("PATCH", "/admin/discounts/" + id, "{\"pctPpm\":250000}", owner, null).statusCode()).isEqualTo(428);
        assertThat(a.callIfMatch("PATCH", "/admin/discounts/" + id, "{\"pctPpm\":250000}", owner, "\"7\"").statusCode()).isEqualTo(412);
        HttpResponse<String> ok = a.callIfMatch("PATCH", "/admin/discounts/" + id, "{\"pctPpm\":250000}", owner, "\"0\"");
        assertThat(ok.statusCode()).as(ok.body()).isEqualTo(200);
        assertThat(json(ok).get("pctPpm").asLong()).isEqualTo(250_000);
        assertThat(json(ok).get("version").asLong()).isEqualTo(1);
        assertThat(a.count("select count(*) from audit_event where merchant_id = ? and action = 'DISCOUNT_CHANGED'", merchant))
                .isEqualTo(2);
        assertThat(a.call("POST", "/admin/discounts/" + id + "/archive", null, owner).statusCode()).isEqualTo(204);
        assertThat(a.callIfMatch("PATCH", "/admin/discounts/" + id, "{\"name\":\"x\"}", owner, "\"2\"").statusCode())
                .as("archived rules are frozen").isEqualTo(409);
        assertThat(a.count("select count(*) from audit_event where merchant_id = ? and action = 'DISCOUNT_CHANGED'", merchant))
                .isEqualTo(3);
    }

    @Test
    void itemRuleNamesOwnCatalogItems() {
        HttpResponse<String> item = a.call("POST", "/admin/catalog/items", AdminFixture.JSON.createObjectNode().put("name", "Wings")
                .put("taxCategory", "PREPARED_FOOD").put("temp", "HOT").put("basePriceCents", 1200).put("currency", "USD")
                .put("ownerScopeKind", "MERCHANT").put("ownerScopeId", merchant.toString()).toString(), owner);
        String wings = json(item).get("id").asString();
        ObjectNode body = pct("Half wings", 500_000, "MERCHANT", merchant).put("appliesTo", "ITEM");
        body.putArray("itemIds").add(wings);
        UUID id = created(body);
        assertThat(json(a.call("GET", "/admin/discounts/" + id, null, owner)).get("itemIds").get(0).asString()).isEqualTo(wings);
        ObjectNode stranger = pct("Half", 500_000, "MERCHANT", merchant).put("appliesTo", "ITEM");
        stranger.putArray("itemIds").add(UUID.randomUUID().toString());
        assertThat(create(owner, stranger).statusCode()).isEqualTo(422);
        ObjectNode onCheck = pct("Half", 500_000, "MERCHANT", merchant);
        onCheck.putArray("itemIds").add(wings);
        assertThat(create(owner, onCheck).statusCode()).as("a check discount lists no items").isEqualTo(400);
    }

    @Test
    void otherMerchantIs404() {
        UUID mine = created(pct("Mine", 100_000, "MERCHANT", merchant));
        UUID other = a.merchant();
        User stranger = a.user(other);
        a.grant(stranger, "OWNER", "MERCHANT", other);
        Session them = a.session(stranger);
        assertThat(a.call("GET", "/admin/discounts/" + mine, null, them).statusCode()).isEqualTo(404);
        assertThat(a.callIfMatch("PATCH", "/admin/discounts/" + mine, "{\"name\":\"x\"}", them, "\"0\"").statusCode()).isEqualTo(404);
        assertThat(a.call("POST", "/admin/discounts/" + mine + "/archive", null, them).statusCode()).isEqualTo(404);
        assertThat(create(them, pct("Theirs", 100_000, "LOCATION", east)).statusCode()).isEqualTo(404);
        assertThat(json(a.call("GET", "/admin/discounts", null, them)).size()).isZero();
    }

    @Test
    void deviceSeesOnlyRulesVisibleAtItsStore() {
        created(pct("Business", 100_000, "MERCHANT", merchant));
        created(pct("Coast", 150_000, "GROUP", coast));
        created(pct("East", 200_000, "LOCATION", east));
        created(pct("West", 250_000, "LOCATION", west));
        UUID gone = created(pct("Gone", 300_000, "LOCATION", east));
        assertThat(a.call("POST", "/admin/discounts/" + gone + "/archive", null, owner).statusCode()).isEqualTo(204);

        DeviceFixture d = new DeviceFixture(dataSource, port);
        DeviceFixture.Device dev = d.enrolledDevice(east);
        HttpResponse<String> r = d.raw("GET", "/api/v1/device/discounts", null, dev.token());
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        List<String> names = new ArrayList<>();
        json(r).forEach(n -> names.add(n.get("name").asString()));
        assertThat(names).containsExactlyInAnyOrder("Business", "Coast", "East");
        assertThat(d.raw("GET", "/api/v1/device/discounts", null, null).statusCode()).isEqualTo(401);
    }
}
