package com.squaretoast.admin;

import static com.squaretoast.admin.StaffApi.json;
import static com.squaretoast.admin.StaffApi.obj;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.squaretoast.admin.AdminFixture.Session;
import com.squaretoast.admin.AdminFixture.User;
import com.squaretoast.testsupport.DeviceFixture;
import com.squaretoast.testsupport.DeviceFixture.Device;
import com.squaretoast.testsupport.DeviceFixture.Line;
import com.squaretoast.testsupport.MenuFixture;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;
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
import tools.jackson.databind.node.ObjectNode;

/**
 * Slice B13: a signed-in POS user voids some or all of a line, or the whole order, before any payment. A line whose
 * course was ever sent to the kitchen needs someone with VOID at the store (the user, or a named approver by PIN) and
 * an answer to "was it made?". Stock not made goes back, from the snapshot taken at commit. Void rows never change.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
class VoidIT {

    @Container @ServiceConnection
    static final PostgreSQLContainer PG = new PostgreSQLContainer("postgres:17-alpine");

    @Autowired DataSource dataSource;
    @LocalServerPort int port;

    AdminFixture a;
    StaffApi s;
    DeviceFixture d;
    MenuFixture m;
    UUID merchant;
    UUID east;
    Session owner;
    Device pos;
    UUID fries;
    UUID burger;
    UUID potato; // tracked stock: each fries uses 2
    UUID pat; // server, no VOID
    UUID sam; // server, no VOID
    UUID gina; // linked to a GM user at east (GM holds VOID)
    String patPin;
    String samPin;
    String ginaPin;
    String patToken;

    @BeforeEach
    void seed() {
        a = new AdminFixture(dataSource, port);
        s = new StaffApi(a);
        d = new DeviceFixture(dataSource, port);
        m = new MenuFixture(dataSource, port);
        merchant = a.merchant();
        east = a.location(merchant);
        User o = a.user(merchant);
        a.grant(o, "OWNER", "MERCHANT", merchant);
        owner = a.session(o);
        UUID server = s.job(owner, "Server", 900);
        UUID manager = s.job(owner, "Manager", true, true, false, false, 2000);
        pat = s.employee(owner, "Pat", server, east, null);
        sam = s.employee(owner, "Sam", server, east, null);
        gina = s.employee(owner, "Gina", manager, east, null);
        User gm = a.user(merchant);
        a.grant(gm, "GM", "LOCATION", east);
        s.linkUser(owner, gina, gm);
        patPin = s.pin(owner, pat);
        samPin = s.pin(owner, sam);
        ginaPin = s.pin(owner, gina);
        pos = d.enrolledDevice(east);
        patToken = s.staffToken(pos.token(), patPin);
        fries = m.menuItem(east, "Fries", 1000);
        burger = m.menuItem(east, "Burger", 500);
        potato = m.trackedInventory(east, "Potato", 100);
        m.itemConsumes(fries, potato, 2);
        m.exec("delete from tax_rule where state_code = 'US'");
        m.exec("""
                insert into tax_rule(id, state_code, jurisdiction_code, tax_category, rate_ppm, effective_from)
                values (?, 'US', 'US-STATE', 'FOOD', 100000, date '2020-01-01')""", UUID.randomUUID());
    }

    // ------------------------------------------------------------------ helpers

    /** Fries ($10 each, course 1) and one burger ($5, course 2) on one check, synced from the POS: {order, check}. */
    private UUID[] order(int friesQty) {
        UUID order = UUID.randomUUID();
        UUID check = UUID.randomUUID();
        ObjectNode placed = d.orderPlaced(UUID.randomUUID(), order, east, Map.of(1, UUID.randomUUID(), 2, UUID.randomUUID()),
                List.of(new Line(fries, 1, 1, friesQty, 1000), new Line(burger, 1, 2, 1, 500)), check);
        assertThat(DeviceFixture.results(d.sync(pos.token(), List.of(placed))).values()).allMatch(v -> v.get(0).equals("APPLIED"));
        return new UUID[] {order, check};
    }

    private UUID line(UUID order, UUID item) {
        return a.db.sql("select id from order_line where order_id = ? and menu_item_id = ?").params(order, item).query(UUID.class).single();
    }

    private void fire(UUID order, int course) {
        HttpResponse<String> r = d.transition(pos.token(), d.courseOf(order, course), "FIRE", "HOLD");
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
    }

    private HttpResponse<String> voidLine(@Nullable String staffToken, UUID order, UUID line, ObjectNode body) {
        return a.send("POST", "/device/orders/" + order + "/lines/" + line + "/void", body.toString(), null, null, pos.token(),
                staffToken == null ? Map.of() : Map.of("X-Staff-Token", staffToken));
    }

    private UUID voided(String staffToken, UUID order, UUID line, ObjectNode body) {
        HttpResponse<String> r = voidLine(staffToken, order, line, body);
        assertThat(r.statusCode()).as(r.body()).isEqualTo(201);
        return UUID.fromString(json(r).get("id").asString());
    }

    private HttpResponse<String> voidOrder(String staffToken, UUID order, ObjectNode body) {
        return a.send("POST", "/device/orders/" + order + "/void", body.toString(), null, null, pos.token(),
                Map.of("X-Staff-Token", staffToken));
    }

    private static ObjectNode qty(int n) {
        return obj().put("qty", n).put("reason", "Rang in wrong");
    }

    private JsonNode bill(UUID check) {
        HttpResponse<String> r = d.bill(pos.token(), check);
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        return DeviceFixture.body(r);
    }

    private long events(String action) {
        return a.count("select count(*) from audit_event where merchant_id = ? and action = ?", merchant, action);
    }

    // ------------------------------------------------------------------ B13a line voids

    @Test
    void needsStaffSession() {
        UUID[] o = order(1);
        UUID l = line(o[0], fries);
        assertThat(voidLine(null, o[0], l, qty(1)).statusCode()).isEqualTo(401);
        assertThat(voidLine(patToken, UUID.randomUUID(), l, qty(1)).statusCode()).isEqualTo(404);
        assertThat(voidLine(patToken, o[0], UUID.randomUUID(), qty(1)).statusCode()).isEqualTo(404);
        assertThat(voidLine(patToken, o[0], l, obj().put("qty", 1)).statusCode()).as("a reason is required").isEqualTo(400);
        assertThat(voidLine(patToken, o[0], l, qty(0)).statusCode()).isEqualTo(400);
    }

    @Test
    void voidBeforeSendNeedsNoApprover() {
        UUID[] o = order(2);
        UUID id = voided(patToken, o[0], line(o[0], fries), qty(1));
        record Row(UUID by, @Nullable UUID approver, int qty, @Nullable Boolean made) {}
        Row row = a.db.sql("select voided_by, approved_by, qty, was_made from order_line_void where id = ?").params(id)
                .query((rs, n) -> new Row(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getInt(3),
                        (Boolean) rs.getObject(4))).single();
        assertThat(row).isEqualTo(new Row(pat, null, 1, false));
        assertThat(voidLine(patToken, o[0], line(o[0], fries), qty(1).put("wasMade", true)).statusCode())
                .as("nothing was made before the send").isEqualTo(400);
    }

    @Test
    void voidAfterKitchenSendNeedsApprover() {
        UUID[] o = order(3);
        fire(o[0], 1);
        UUID l = line(o[0], fries);
        HttpResponse<String> none = voidLine(patToken, o[0], l, qty(1).put("wasMade", false));
        assertThat(none.statusCode()).isEqualTo(403);
        assertThat(json(none).get("error").asString()).isEqualTo("APPROVAL_REQUIRED");
        assertThat(voidLine(patToken, o[0], l, qty(1).put("approverId", gina.toString()).put("approverPin", ginaPin)).statusCode())
                .as("was it made? must be answered").isEqualTo(400);
        assertThat(voidLine(patToken, o[0], l, qty(1).put("wasMade", false).put("approverId", sam.toString())
                .put("approverPin", samPin)).statusCode()).as("Sam has no VOID").isEqualTo(403);
        UUID id = voided(patToken, o[0], l, qty(1).put("wasMade", false).put("approverId", gina.toString()).put("approverPin", ginaPin));
        assertThat(a.db.sql("select approved_by from order_line_void where id = ?").params(id).query(UUID.class).single()).isEqualTo(gina);

        String ginaToken = s.staffToken(pos.token(), ginaPin);
        UUID own = voided(ginaToken, o[0], l, qty(1).put("wasMade", true));
        assertThat(a.db.sql("select approved_by from order_line_void where id = ?").params(own).query(UUID.class).single())
                .as("a manager's own authority").isEqualTo(gina);
    }

    @Test
    void unfiredCourseStillCountsAsSent() {
        UUID[] o = order(1);
        fire(o[0], 1);
        assertThat(d.transition(pos.token(), d.courseOf(o[0], 1), "UNFIRE", "FIRED").statusCode()).isEqualTo(200);
        assertThat(voidLine(patToken, o[0], line(o[0], fries), qty(1)).statusCode()).isEqualTo(403);
    }

    @Test
    void wrongApproverPinSharesTheB12Lock() {
        UUID[] o = order(1);
        fire(o[0], 1);
        for (int i = 0; i < 5; i++) {
            a.db.sql("insert into staff_approval_attempt(employee_id, device_id, ok) values (?, ?, false)").params(gina, pos.id()).update();
        }
        HttpResponse<String> locked = voidLine(patToken, o[0], line(o[0], fries), qty(1).put("wasMade", false)
                .put("approverId", gina.toString()).put("approverPin", ginaPin));
        assertThat(locked.statusCode()).isEqualTo(429);
        assertThat(locked.headers().firstValue("Retry-After")).isPresent();
        assertThat(a.count("select count(*) from order_line_void where order_id = ?", o[0])).isZero();
    }

    @Test
    void cannotVoidMoreThanLiveQty() {
        UUID[] o = order(3);
        UUID l = line(o[0], fries);
        voided(patToken, o[0], l, qty(2));
        assertThat(voidLine(patToken, o[0], l, qty(2)).statusCode()).isEqualTo(409);
        voided(patToken, o[0], l, qty(1));
        assertThat(voidLine(patToken, o[0], l, qty(1)).statusCode()).isEqualTo(409);
    }

    @Test
    void voidRestoresInventoryAtomically() {
        UUID[] o = order(3);
        assertThat(m.onHand(potato)).isEqualTo(100 - 6);
        voided(patToken, o[0], line(o[0], fries), qty(2));
        assertThat(m.onHand(potato)).isEqualTo(100 - 2);
        assertThat(a.count("""
                select count(*) from realtime_event e where e.location_id = ? and e.topic = 'availability'""", east))
                .as("restock is broadcast like a commit").isGreaterThanOrEqualTo(2);
    }

    @Test
    void restockUsesCommitSnapshotNotEditedRecipe() {
        UUID[] o = order(2);
        assertThat(m.onHand(potato)).isEqualTo(96);
        m.exec("update inventory_consumption set qty = 5 where menu_item_id = ?", fries);
        voided(patToken, o[0], line(o[0], fries), qty(1));
        assertThat(m.onHand(potato)).as("2 per fries, as at commit").isEqualTo(98);
    }

    @Test
    void guestOrderNotYetAcceptedRestocksNothing() {
        UUID order = m.order(east, fries, 2); // OPEN: no stock taken yet
        assertThat(m.onHand(potato)).isEqualTo(100);
        voided(patToken, order, line(order, fries), qty(1));
        assertThat(m.onHand(potato)).isEqualTo(100);
    }

    @Test
    void madeVoidKeepsStockTaken() {
        UUID[] o = order(2);
        fire(o[0], 1);
        String ginaToken = s.staffToken(pos.token(), ginaPin);
        voided(ginaToken, o[0], line(o[0], fries), qty(1).put("wasMade", true));
        assertThat(m.onHand(potato)).isEqualTo(96);
        voided(ginaToken, o[0], line(o[0], fries), qty(1).put("wasMade", false));
        assertThat(m.onHand(potato)).isEqualTo(98);
    }

    @Test
    void refusedOnceOrderHasPaymentOrClaim() {
        UUID[] o = order(2);
        a.db.sql("""
                insert into payment(id, check_id, processor, method, amount_cents, tip_cents, currency, status, idempotency_key)
                values (?, ?, 'STRIPE', 'CARD_PRESENT', 100, 0, 'USD', 'CANCELED', ?)""").params(UUID.randomUUID(), o[1], UUID.randomUUID()).update();
        voided(patToken, o[0], line(o[0], fries), qty(1));
        a.db.sql("""
                insert into payment(id, check_id, processor, method, amount_cents, tip_cents, currency, status, idempotency_key)
                values (?, ?, 'STRIPE', 'CARD_PRESENT', 100, 0, 'USD', 'SUCCEEDED', ?)""").params(UUID.randomUUID(), o[1], UUID.randomUUID()).update();
        assertThat(voidLine(patToken, o[0], line(o[0], fries), qty(1)).statusCode()).isEqualTo(409);
        assertThat(voidOrder(patToken, o[0], obj().put("reason", "Walked out")).statusCode()).isEqualTo(409);
    }

    @Test
    void voidWritesAuditWithReason() {
        UUID[] o = order(2);
        UUID id = voided(patToken, o[0], line(o[0], fries), qty(1));
        assertThat(events("LINE_VOIDED")).isEqualTo(1);
        String after = a.db.sql("select after::text from audit_event where action = 'LINE_VOIDED' and entity_id = ?").params(id)
                .query(String.class).single();
        assertThat(after).contains("Rang in wrong").contains("\"cents\": 1000").contains("\"wasMade\": false");
    }

    @Test
    void rowsAreNeverChangedOrDeleted() {
        UUID[] o = order(2);
        UUID id = voided(patToken, o[0], line(o[0], fries), qty(1));
        assertThatThrownBy(() -> a.db.sql("update order_line_void set qty = 2 where id = ?").params(id).update()).hasMessageContaining("void");
        assertThatThrownBy(() -> a.db.sql("delete from order_line_void where id = ?").params(id).update()).hasMessageContaining("void");
        assertThatThrownBy(() -> a.db.sql("""
                insert into order_line_void(id, order_id, line_id, qty, reason, was_made, voided_by)
                values (?, ?, ?, 5, 'x', false, ?)""").params(UUID.randomUUID(), o[0], line(o[0], fries), pat).update())
                .as("more than the line holds").hasMessageContaining("void");
    }

    @Test
    void otherStoreOrderIs404() {
        UUID west = a.location(merchant);
        Device westPos = d.enrolledDevice(west);
        UUID[] o = order(1);
        HttpResponse<String> r = a.send("POST", "/device/orders/" + o[0] + "/lines/" + line(o[0], fries) + "/void", qty(1).toString(),
                null, null, westPos.token(), Map.of("X-Staff-Token", patToken));
        assertThat(r.statusCode()).isIn(401, 404);
        assertThat(a.count("select count(*) from order_line_void where order_id = ?", o[0])).isZero();
    }

    // ------------------------------------------------------------------ B13b whole order, bill, kitchen

    @Test
    void orderVoidVoidsEveryLineAndChecks() {
        UUID[] o = order(2);
        assertThat(voidOrder(patToken, o[0], obj()).statusCode()).as("a reason is required").isEqualTo(400);
        assertThat(voidOrder(patToken, o[0], obj().put("reason", "Walked out")).statusCode()).isEqualTo(204);
        assertThat(m.status(o[0])).isEqualTo("VOID");
        assertThat(a.db.sql("select status from guest_check where id = ?").params(o[1]).query(String.class).single()).isEqualTo("VOID");
        assertThat(m.onHand(potato)).isEqualTo(100);
        assertThat(events("ORDER_VOIDED")).isEqualTo(1);
        assertThat(events("LINE_VOIDED")).isEqualTo(2);
        assertThat(voidOrder(patToken, o[0], obj().put("reason", "Again")).statusCode()).isEqualTo(409);
    }

    @Test
    void orderVoidTakesMadePerLine() {
        UUID[] o = order(2);
        fire(o[0], 1); // the fries were sent; the burger (course 2) was not
        String ginaToken = s.staffToken(pos.token(), ginaPin);
        assertThat(voidOrder(ginaToken, o[0], obj().put("reason", "Walked out")).statusCode())
                .as("say which sent lines were made").isEqualTo(400);
        ObjectNode body = obj().put("reason", "Walked out");
        body.putArray("made").add(line(o[0], fries).toString());
        assertThat(voidOrder(patToken, o[0], body).statusCode()).as("a sent line needs VOID").isEqualTo(403);
        assertThat(voidOrder(ginaToken, o[0], body).statusCode()).isEqualTo(204);
        assertThat(a.db.sql("select was_made from order_line_void where line_id = ?").params(line(o[0], fries)).query(Boolean.class).single())
                .isTrue();
        assertThat(m.onHand(potato)).as("the cooked fries stay taken").isEqualTo(96);
    }

    @Test
    void paymentOnVoidCheckRefused() {
        UUID[] o = order(1);
        assertThat(voidOrder(patToken, o[0], obj().put("reason", "Walked out")).statusCode()).isEqualTo(204);
        assertThat(d.pay(pos.token(), o[1], DeviceFixture.payBody(UUID.randomUUID(), "CARD_PRESENT", 0)).statusCode()).isEqualTo(409);
    }

    @Test
    void billUsesLiveQtyAndRecomputesDiscounts() {
        UUID[] o = order(3);
        UUID half = UUID.fromString(json(a.call("POST", "/admin/discounts", obj().put("name", "Half fries").put("kind", "PCT")
                .put("pctPpm", 500_000).put("appliesTo", "ITEM").put("ownerScopeKind", "LOCATION").put("ownerScopeId", east.toString())
                .toString(), owner)).get("id").asString());
        HttpResponse<String> applied = a.send("POST", "/device/orders/" + o[0] + "/discounts", obj().put("discountId", half.toString())
                .put("lineId", line(o[0], fries).toString()).toString(), null, null, pos.token(), Map.of("X-Staff-Token", patToken));
        assertThat(applied.statusCode()).as(applied.body()).isEqualTo(201);
        voided(patToken, o[0], line(o[0], fries), qty(2));
        JsonNode b = bill(o[1]);
        assertThat(b.get("subtotalCents").asLong()).isEqualTo(1000 + 500);
        assertThat(b.get("discountCents").asLong()).isEqualTo(500);
        assertThat(b.get("taxCents").asLong()).isEqualTo(100);
        assertThat(b.get("dueCents").asLong()).isEqualTo(1500 - 500 + 100);
        assertThat(b.get("lines").get(0).get("qty").asInt() + b.get("lines").get(1).get("qty").asInt()).isEqualTo(2);
    }

    @Test
    void splitChecksShareVoidToTheCent() {
        UUID[] o = order(3);
        UUID other = UUID.randomUUID();
        a.db.sql("insert into guest_check(id, order_id, label) values (?, ?, 'Check 2')").params(other, o[0]).update();
        // the fries are shared half and half between the two checks
        // one statement, so the whole-line sum is checked only once both halves exist
        a.db.sql("""
                with half as (update check_allocation set numerator = 1, denominator = 2 where order_line_id = ? returning 1)
                insert into check_allocation(check_id, order_line_id, numerator, denominator) select ?, ?, 1, 2 from half""")
                .params(line(o[0], fries), other, line(o[0], fries)).update();
        voided(patToken, o[0], line(o[0], fries), qty(1)); // 2000 left: 1000 each
        assertThat(bill(o[1]).get("subtotalCents").asLong()).isEqualTo(1000 + 500);
        assertThat(bill(other).get("subtotalCents").asLong()).isEqualTo(1000);
    }

    @Test
    void courseOnVoidedOrderCannotFire() {
        UUID[] o = order(1);
        assertThat(voidOrder(patToken, o[0], obj().put("reason", "Walked out")).statusCode()).isEqualTo(204);
        long before = a.count("select count(*) from course_transition t join course c on c.id = t.course_id where c.order_id = ?", o[0]);
        HttpResponse<String> r = d.transition(pos.token(), d.courseOf(o[0], 1), "FIRE", "HOLD");
        assertThat(r.statusCode()).as(r.body()).isEqualTo(409);
        assertThat(r.body()).contains("ORDER_VOIDED");
        assertThat(a.count("select count(*) from course_transition t join course c on c.id = t.course_id where c.order_id = ?", o[0]))
                .as("nothing is sent to the kitchen").isEqualTo(before);
    }

    @Test
    void kdsTicketDropsVoidedLine() {
        UUID[] o = order(2);
        fire(o[0], 1);
        fire(o[0], 2);
        String ginaToken = s.staffToken(pos.token(), ginaPin);
        voided(ginaToken, o[0], line(o[0], fries), qty(1).put("wasMade", false));
        JsonNode board = DeviceFixture.body(d.board(pos.token()));
        assertThat(board.toString()).contains("\"qty\":1");
        voided(ginaToken, o[0], line(o[0], burger), qty(1).put("wasMade", false));
        board = DeviceFixture.body(d.board(pos.token()));
        assertThat(board.toString()).as("an empty course leaves the board").doesNotContain("Burger");
        assertThat(a.count("""
                select count(*) from realtime_event where location_id = ? and topic = 'course' and payload::text like '%"lines": []%'""", east))
                .as("the empty ticket is broadcast so screens remove it").isEqualTo(1);
    }

    @Test
    void restockLifts86AndBroadcasts() {
        m.exec("update inventory_item set on_hand = 2 where id = ?", potato);
        UUID[] o = order(1); // takes the last 2: fries is now sold out
        assertThat(m.onHand(potato)).isZero();
        long before = a.count("select count(*) from realtime_event where location_id = ? and topic = 'availability'", east);
        voided(patToken, o[0], line(o[0], fries), qty(1));
        assertThat(m.onHand(potato)).isEqualTo(2);
        assertThat(a.count("select count(*) from realtime_event where location_id = ? and topic = 'availability'", east)).isEqualTo(before + 1);
    }

    // ------------------------------------------------------------------ B13 audit

    @Test
    void voidBeforeAcceptCommitsOnlyLiveQty() {
        UUID order = m.order(east, fries, 3); // a guest order not yet accepted
        voided(patToken, order, line(order, fries), qty(2));
        assertThat(m.commit(order).statusCode()).isIn(200, 204);
        assertThat(m.onHand(potato)).as("only the 1 fries left is taken").isEqualTo(98);
        assertThat(a.db.sql("select qty_per_unit from order_line_consumption where line_id = ?").params(line(order, fries))
                .query(Long.class).single()).isEqualTo(2);
    }

    @Test
    void discountOnFullyVoidedLineRefused() {
        UUID[] o = order(1);
        voided(patToken, o[0], line(o[0], fries), qty(1));
        UUID half = UUID.fromString(json(a.call("POST", "/admin/discounts", obj().put("name", "Half fries").put("kind", "PCT")
                .put("pctPpm", 500_000).put("appliesTo", "ITEM").put("ownerScopeKind", "LOCATION").put("ownerScopeId", east.toString())
                .toString(), owner)).get("id").asString());
        HttpResponse<String> r = a.send("POST", "/device/orders/" + o[0] + "/discounts", obj().put("discountId", half.toString())
                .put("lineId", line(o[0], fries).toString()).toString(), null, null, pos.token(), Map.of("X-Staff-Token", patToken));
        assertThat(r.statusCode()).as(r.body()).isEqualTo(409);
    }

    @Test
    void offlineVoidAuditKeepsDeviceTimeAndClientId() {
        UUID[] o = order(2);
        UUID client = UUID.randomUUID();
        java.time.Instant at = java.time.Instant.now().minusSeconds(60);
        HttpResponse<String> r = offline(o[0], line(o[0], fries), client, pat, 1, at);
        assertThat(r.statusCode()).as(r.body()).isEqualTo(201);
        String after = a.db.sql("select after::text from audit_event where action = 'LINE_VOIDED' and entity_id = ?")
                .params(UUID.fromString(json(r).get("id").asString())).query(String.class).single();
        assertThat(after).contains(client.toString()).contains("voidedAt");
    }

    // ------------------------------------------------------------------ B13c offline (device token alone)

    private HttpResponse<String> offline(UUID order, UUID line, UUID clientId, UUID employee, int qty, java.time.Instant at) {
        ObjectNode b = obj().put("clientId", clientId.toString()).put("employeeId", employee.toString()).put("qty", qty)
                .put("reason", "Rang in wrong").put("voidedAt", at.toString());
        return a.send("POST", "/device/orders/" + order + "/lines/" + line + "/void/offline", b.toString(), null, null, pos.token());
    }

    @Test
    void voidBeforeSendAppliesOffline() {
        UUID[] o = order(3);
        UUID l = line(o[0], fries);
        java.time.Instant at = java.time.Instant.now().minusSeconds(60);
        HttpResponse<String> r = offline(o[0], l, UUID.randomUUID(), pat, 2, at);
        assertThat(r.statusCode()).as(r.body()).isEqualTo(201);
        UUID id = UUID.fromString(json(r).get("id").asString());
        assertThat(a.db.sql("select voided_by from order_line_void where id = ?").params(id).query(UUID.class).single()).isEqualTo(pat);
        assertThat(m.onHand(potato)).isEqualTo(100 - 2);
        assertThat(bill(o[1]).get("subtotalCents").asLong()).isEqualTo(1000 + 500);
        assertThat(events("LINE_VOIDED")).isEqualTo(1);
        assertThat(offline(o[0], l, UUID.randomUUID(), sam, 1, at).statusCode()).as("never signed in on this POS").isEqualTo(409);
        assertThat(offline(o[0], l, UUID.randomUUID(), pat, 2, at).statusCode()).as("only 1 left").isEqualTo(409);
        assertThat(offline(UUID.randomUUID(), l, UUID.randomUUID(), pat, 1, at).statusCode()).as("order not synced yet").isEqualTo(404);
    }

    @Test
    void voidAfterSendRefusedOffline() {
        UUID[] o = order(2);
        fire(o[0], 1);
        assertThat(offline(o[0], line(o[0], fries), UUID.randomUUID(), pat, 1, java.time.Instant.now()).statusCode()).isEqualTo(409);
        assertThat(a.count("select count(*) from order_line_void where order_id = ?", o[0])).isZero();
        assertThat(m.onHand(potato)).isEqualTo(96);
    }

    @Test
    void offlineVoidRefusedOnceServerSeesFire() {
        UUID[] o = order(2);
        java.time.Instant before = java.time.Instant.now().minusSeconds(60); // voided offline before the fire synced
        fire(o[0], 1);
        assertThat(offline(o[0], line(o[0], fries), UUID.randomUUID(), pat, 1, before).statusCode()).isEqualTo(409);
        assertThat(a.count("select count(*) from order_line_void where order_id = ?", o[0])).isZero();
    }

    @Test
    void replayIsIdempotent() {
        UUID[] o = order(3);
        UUID l = line(o[0], fries);
        UUID client = UUID.randomUUID();
        java.time.Instant at = java.time.Instant.now().minusSeconds(60);
        HttpResponse<String> first = offline(o[0], l, client, pat, 1, at);
        HttpResponse<String> again = offline(o[0], l, client, pat, 1, at);
        assertThat(first.statusCode()).isEqualTo(201);
        assertThat(again.statusCode()).isEqualTo(201);
        assertThat(json(again).get("id").asString()).isEqualTo(json(first).get("id").asString());
        assertThat(a.count("select count(*) from order_line_void where order_id = ?", o[0])).isEqualTo(1);
        assertThat(m.onHand(potato)).isEqualTo(100 - 4);
        assertThat(offline(o[0], l, client, pat, 2, at).statusCode()).as("same id, other content").isEqualTo(409);
    }
}
