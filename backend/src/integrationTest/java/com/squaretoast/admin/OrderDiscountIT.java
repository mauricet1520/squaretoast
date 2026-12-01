package com.squaretoast.admin;

import static com.squaretoast.admin.StaffApi.json;
import static com.squaretoast.admin.StaffApi.obj;
import static org.assertj.core.api.Assertions.assertThat;

import com.squaretoast.admin.AdminFixture.Session;
import com.squaretoast.admin.AdminFixture.User;
import com.squaretoast.testsupport.DeviceFixture;
import com.squaretoast.testsupport.DeviceFixture.Device;
import com.squaretoast.testsupport.DeviceFixture.Line;
import com.squaretoast.testsupport.MenuFixture;
import java.net.http.HttpResponse;
import java.time.LocalDate;
import java.time.ZoneId;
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
 * Slice B12b: a signed-in POS user applies a discount to an order. A rule that needs approval, and every comp, needs
 * someone with DISCOUNT_APPLY_MANAGER at the store, by their own PIN at that moment. The value is frozen when applied.
 * Discounts lower the taxable base and the base of percentage service charges, and a check discount is shared across
 * split checks to the cent. Nothing changes once the order has a payment.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
class OrderDiscountIT {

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
    UUID pat; // server, no manager rights
    UUID sam; // server, no manager rights
    UUID gina; // linked to a GM user at east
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
        m.exec("delete from tax_rule where state_code = 'US'");
        m.exec("""
                insert into tax_rule(id, state_code, jurisdiction_code, tax_category, rate_ppm, effective_from)
                values (?, 'US', 'US-STATE', 'FOOD', 100000, date '2020-01-01'),
                       (?, 'US', 'US-STATE', 'SERVICE_CHARGE', 100000, date '2020-01-01')""", UUID.randomUUID(), UUID.randomUUID());
    }

    // ------------------------------------------------------------------ helpers

    /** An order of fries ($10) and a burger ($5) on one check, synced from the POS. Returns {order, check}. */
    private UUID[] order() {
        UUID order = UUID.randomUUID();
        UUID check = UUID.randomUUID();
        ObjectNode placed = d.orderPlaced(UUID.randomUUID(), order, east, Map.of(1, UUID.randomUUID()),
                List.of(new Line(fries, 1, 1, 1, 1000), new Line(burger, 1, 1, 1, 500)), check);
        assertThat(DeviceFixture.results(d.sync(pos.token(), List.of(placed))).values()).allMatch(v -> v.get(0).equals("APPLIED"));
        return new UUID[] {order, check};
    }

    private UUID line(UUID order, UUID item) {
        return a.db.sql("select id from order_line where order_id = ? and menu_item_id = ?").params(order, item).query(UUID.class).single();
    }

    private UUID rule(ObjectNode body) {
        body.put("ownerScopeKind", "LOCATION").put("ownerScopeId", east.toString());
        HttpResponse<String> r = a.call("POST", "/admin/discounts", body.toString(), owner);
        assertThat(r.statusCode()).as(r.body()).isEqualTo(201);
        return UUID.fromString(json(r).get("id").asString());
    }

    private UUID checkPct(long ppm) {
        return rule(obj().put("name", "Pct " + ppm).put("kind", "PCT").put("pctPpm", ppm).put("appliesTo", "CHECK"));
    }

    private HttpResponse<String> apply(@Nullable String staffToken, UUID order, ObjectNode body) {
        return a.send("POST", "/device/orders/" + order + "/discounts", body.toString(), null, null, pos.token(),
                staffToken == null ? Map.of() : Map.of("X-Staff-Token", staffToken));
    }

    private UUID applied(String staffToken, UUID order, ObjectNode body) {
        HttpResponse<String> r = apply(staffToken, order, body);
        assertThat(r.statusCode()).as(r.body()).isEqualTo(201);
        return UUID.fromString(json(r).get("id").asString());
    }

    private HttpResponse<String> remove(String staffToken, UUID order, UUID discount) {
        return a.send("DELETE", "/device/orders/" + order + "/discounts/" + discount, null, null, null, pos.token(),
                Map.of("X-Staff-Token", staffToken));
    }

    private JsonNode bill(UUID check) {
        HttpResponse<String> r = d.bill(pos.token(), check);
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        return DeviceFixture.body(r);
    }

    private long events(String action) {
        return a.count("select count(*) from audit_event where merchant_id = ? and action = ?", merchant, action);
    }

    // ------------------------------------------------------------------ applying

    @Test
    void needsStaffSession() {
        UUID[] o = order();
        UUID tenPct = checkPct(100_000);
        assertThat(apply(null, o[0], obj().put("discountId", tenPct.toString())).statusCode()).isEqualTo(401);
        assertThat(apply("x".repeat(43), o[0], obj().put("discountId", tenPct.toString())).statusCode()).isEqualTo(401);
        assertThat(apply(patToken, UUID.randomUUID(), obj().put("discountId", tenPct.toString())).statusCode()).isEqualTo(404);
        assertThat(apply(patToken, o[0], obj().put("discountId", UUID.randomUUID().toString())).statusCode()).isEqualTo(404);
        UUID id = applied(patToken, o[0], obj().put("discountId", tenPct.toString()));
        assertThat(a.db.sql("select applied_by from order_discount where id = ?").params(id).query(UUID.class).single()).isEqualTo(pat);
        assertThat(events("DISCOUNT_APPLIED")).isEqualTo(1);
    }

    @Test
    void managerDiscountNeedsApproverWithPermission() {
        UUID[] o = order();
        UUID vip = rule(obj().put("name", "VIP").put("kind", "PCT").put("pctPpm", 200_000).put("appliesTo", "CHECK")
                .put("needsApproval", true));
        ObjectNode body = obj().put("discountId", vip.toString());
        HttpResponse<String> none = apply(patToken, o[0], body);
        assertThat(none.statusCode()).isEqualTo(403);
        assertThat(json(none).get("error").asString()).isEqualTo("APPROVAL_REQUIRED");
        assertThat(apply(patToken, o[0], body.deepCopy().put("approverId", sam.toString()).put("approverPin", samPin)).statusCode())
                .as("Sam has no manager rights").isEqualTo(403);
        assertThat(apply(patToken, o[0], body.deepCopy().put("approverId", pat.toString()).put("approverPin", patPin)).statusCode())
                .as("nobody approves their own").isEqualTo(403);
        UUID id = applied(patToken, o[0], body.deepCopy().put("approverId", gina.toString()).put("approverPin", ginaPin));
        assertThat(a.db.sql("select approved_by from order_discount where id = ?").params(id).query(UUID.class).single()).isEqualTo(gina);

        String ginaToken = s.staffToken(pos.token(), ginaPin);
        UUID own = applied(ginaToken, order()[0], obj().put("discountId", vip.toString()));
        assertThat(a.db.sql("select approved_by from order_discount where id = ?").params(own).query(UUID.class).single())
                .as("a manager's own authority").isEqualTo(gina);

        UUID comp = rule(obj().put("name", "Comp").put("comp", true).put("appliesTo", "ITEM"));
        ObjectNode compBody = obj().put("discountId", comp.toString()).put("lineId", line(o[0], fries).toString())
                .put("approverId", gina.toString()).put("approverPin", ginaPin);
        assertThat(apply(patToken, o[0], compBody).statusCode()).as("a comp needs a reason").isEqualTo(400);
        applied(patToken, o[0], compBody.deepCopy().put("reason", "Burnt"));
    }

    @Test
    void wrongApproverPinLocksAfterFive() {
        UUID[] o = order();
        UUID vip = rule(obj().put("name", "VIP").put("kind", "PCT").put("pctPpm", 200_000).put("appliesTo", "CHECK")
                .put("needsApproval", true));
        ObjectNode body = obj().put("discountId", vip.toString()).put("approverId", gina.toString());
        for (int i = 0; i < 5; i++) {
            assertThat(apply(patToken, o[0], body.deepCopy().put("approverPin", s.unusedPin())).statusCode()).isEqualTo(403);
        }
        HttpResponse<String> locked = apply(patToken, o[0], body.deepCopy().put("approverPin", ginaPin));
        assertThat(locked.statusCode()).isEqualTo(429);
        assertThat(locked.headers().firstValue("Retry-After")).isPresent();
        assertThat(events("STAFF_APPROVAL_LOCKED")).isEqualTo(1);
        assertThat(a.count("select count(*) from order_discount where order_id = ?", o[0])).isZero();
    }

    @Test
    void outsideScheduleOrArchivedRefused() {
        UUID[] o = order();
        String tomorrow = LocalDate.now(ZoneId.of("America/New_York")).plusDays(1).getDayOfWeek().name();
        ObjectNode notToday = obj().put("name", "Tomorrow").put("kind", "PCT").put("pctPpm", 100_000).put("appliesTo", "CHECK");
        notToday.putObject("schedule").put("start", "00:00").put("end", "23:59").putArray("days").add(tomorrow);
        assertThat(apply(patToken, o[0], obj().put("discountId", rule(notToday).toString())).statusCode()).isEqualTo(409);

        UUID gone = checkPct(100_000);
        assertThat(a.call("POST", "/admin/discounts/" + gone + "/archive", null, owner).statusCode()).isEqualTo(204);
        assertThat(apply(patToken, o[0], obj().put("discountId", gone.toString())).statusCode()).isEqualTo(409);

        // an item rule limited to the catalog item published as the fries
        UUID wings = UUID.fromString(json(a.call("POST", "/admin/catalog/items", obj().put("name", "Fries").put("taxCategory", "FOOD")
                .put("basePriceCents", 1000).put("currency", "USD").put("ownerScopeKind", "MERCHANT")
                .put("ownerScopeId", merchant.toString()).toString(), owner)).get("id").asString());
        a.db.sql("insert into catalog_publication(catalog_kind, catalog_id, location_id, store_row_id) values ('ITEM', ?, ?, ?)")
                .params(wings, east, fries).update();
        ObjectNode half = obj().put("name", "Half fries").put("kind", "PCT").put("pctPpm", 500_000).put("appliesTo", "ITEM");
        half.putArray("itemIds").add(wings.toString());
        UUID halfFries = rule(half);
        assertThat(apply(patToken, o[0], obj().put("discountId", halfFries.toString()).put("lineId", line(o[0], burger).toString()))
                .statusCode()).as("not a covered item").isEqualTo(409);
        assertThat(apply(patToken, o[0], obj().put("discountId", halfFries.toString())).statusCode()).as("names no line").isEqualTo(400);
        applied(patToken, o[0], obj().put("discountId", halfFries.toString()).put("lineId", line(o[0], fries).toString()));

        UUID open = rule(obj().put("name", "Open").put("kind", "OPEN_AMOUNT").put("maxAmountCents", 300).put("appliesTo", "CHECK"));
        assertThat(apply(patToken, o[0], obj().put("discountId", open.toString())).statusCode()).as("needs a value").isEqualTo(400);
        assertThat(apply(patToken, o[0], obj().put("discountId", open.toString()).put("value", 301)).statusCode()).isEqualTo(422);
        applied(patToken, o[0], obj().put("discountId", open.toString()).put("value", 300));
        assertThat(bill(o[1]).get("discountCents").asLong()).isEqualTo(500 + 300);
    }

    @Test
    void refusedOnceOrderHasPayment() {
        UUID[] o = order();
        UUID tenPct = checkPct(100_000);
        a.db.sql("""
                insert into payment(id, check_id, processor, method, amount_cents, tip_cents, currency, status, idempotency_key)
                values (?, ?, 'STRIPE', 'CARD_PRESENT', 100, 0, 'USD', 'FAILED', ?)""").params(UUID.randomUUID(), o[1], UUID.randomUUID()).update();
        UUID id = applied(patToken, o[0], obj().put("discountId", tenPct.toString()));
        a.db.sql("""
                insert into payment(id, check_id, processor, method, amount_cents, tip_cents, currency, status, idempotency_key)
                values (?, ?, 'STRIPE', 'CARD_PRESENT', 100, 0, 'USD', 'PENDING', ?)""").params(UUID.randomUUID(), o[1], UUID.randomUUID()).update();
        assertThat(apply(patToken, o[0], obj().put("discountId", tenPct.toString())).statusCode()).isEqualTo(409);
        assertThat(remove(patToken, o[0], id).statusCode()).isEqualTo(409);
    }

    @Test
    void valueFrozenWhenRuleChanges() {
        UUID[] o = order();
        UUID tenPct = checkPct(100_000);
        applied(patToken, o[0], obj().put("discountId", tenPct.toString()));
        assertThat(a.callIfMatch("PATCH", "/admin/discounts/" + tenPct, "{\"pctPpm\":500000}", owner, "\"0\"").statusCode()).isEqualTo(200);
        assertThat(bill(o[1]).get("discountCents").asLong()).isEqualTo(150);
    }

    @Test
    void removeKeepsRowAndIsAudited() {
        UUID[] o = order();
        UUID id = applied(patToken, o[0], obj().put("discountId", checkPct(100_000).toString()));
        String samToken = s.staffToken(pos.token(), samPin);
        assertThat(remove(samToken, o[0], id).statusCode()).as("not theirs, no manager rights").isEqualTo(403);
        assertThat(remove(patToken, o[0], id).statusCode()).isEqualTo(204);
        assertThat(remove(patToken, o[0], id).statusCode()).as("already removed").isEqualTo(204);
        assertThat(a.db.sql("select removed_by from order_discount where id = ?").params(id).query(UUID.class).single()).isEqualTo(pat);
        assertThat(events("DISCOUNT_REMOVED")).isEqualTo(1);
        assertThat(bill(o[1]).get("discountCents").asLong()).isZero();
    }

    // ------------------------------------------------------------------ money

    @Test
    void discountReducesTaxableBase() {
        UUID[] o = order();
        applied(patToken, o[0], obj().put("discountId", checkPct(200_000).toString()));
        JsonNode b = bill(o[1]);
        assertThat(b.get("subtotalCents").asLong()).isEqualTo(1500);
        assertThat(b.get("discountCents").asLong()).isEqualTo(300);
        assertThat(b.get("taxCents").asLong()).isEqualTo(120);
        assertThat(b.get("dueCents").asLong()).isEqualTo(1500 - 300 + 120);

        UUID comp = rule(obj().put("name", "Comp").put("comp", true).put("appliesTo", "ITEM"));
        applied(s.staffToken(pos.token(), ginaPin), o[0], obj().put("discountId", comp.toString())
                .put("lineId", line(o[0], burger).toString()).put("reason", "Cold"));
        b = bill(o[1]);
        // the comp takes the burger first (500); the check's 20% then works on the fries alone: 200
        assertThat(b.get("compCents").asLong()).isEqualTo(500);
        assertThat(b.get("discountCents").asLong()).isEqualTo(200);
        assertThat(b.get("taxCents").asLong()).isEqualTo(80);
        assertThat(b.get("dueCents").asLong()).isEqualTo(1500 - 500 - 200 + 80);
    }

    @Test
    void splitChecksShareCheckDiscountToTheCent() {
        UUID[] o = order();
        UUID other = UUID.randomUUID();
        a.db.sql("insert into guest_check(id, order_id, label) values (?, ?, 'Check 2')").params(other, o[0]).update();
        a.db.sql("update check_allocation set check_id = ? where order_line_id = ?").params(other, line(o[0], burger)).update();
        UUID dollar = rule(obj().put("name", "$1 off").put("kind", "AMOUNT").put("amountCents", 100).put("appliesTo", "CHECK"));
        applied(patToken, o[0], obj().put("discountId", dollar.toString()));
        assertThat(bill(o[1]).get("discountCents").asLong()).isEqualTo(67);
        assertThat(bill(other).get("discountCents").asLong()).isEqualTo(33);
        assertThat(bill(o[1]).get("taxCents").asLong()).isEqualTo(93); // 10% of 933.00
        assertThat(bill(other).get("taxCents").asLong()).isEqualTo(47); // 10% of 467, half-up
    }

    @Test
    void serviceChargeOnDiscountedSubtotal() {
        UUID[] o = order();
        a.db.sql("insert into service_charge(id, order_id, kind, rate_bps, taxable) values (?, ?, 'AUTO_GRATUITY', 2000, false)")
                .params(UUID.randomUUID(), o[0]).update();
        applied(patToken, o[0], obj().put("discountId", checkPct(200_000).toString()));
        assertThat(bill(o[1]).get("serviceChargeCents").asLong()).isEqualTo(240); // 20% of 1200
    }

    @Test
    void approverLockLastsFifteenMinutesFromTheFifthWrongPin() {
        UUID[] o = order();
        UUID vip = rule(obj().put("name", "VIP").put("kind", "PCT").put("pctPpm", 200_000).put("appliesTo", "CHECK")
                .put("needsApproval", true));
        for (int i = 0; i < 4; i++) {
            a.db.sql("insert into staff_approval_attempt(employee_id, device_id, at, ok) values (?, ?, now() - interval '14 minutes', false)")
                    .params(gina, pos.id()).update();
        }
        ObjectNode body = obj().put("discountId", vip.toString()).put("approverId", gina.toString());
        assertThat(apply(patToken, o[0], body.deepCopy().put("approverPin", s.unusedPin())).statusCode()).isEqualTo(403);
        HttpResponse<String> locked = apply(patToken, o[0], body.deepCopy().put("approverPin", ginaPin));
        assertThat(locked.statusCode()).isEqualTo(429);
        assertThat(Long.parseLong(locked.headers().firstValue("Retry-After").orElse("0"))).isGreaterThan(14 * 60);
    }

    @Test
    void fixedChargeKeptWhenEveryLineIsComped() {
        UUID[] o = order();
        a.db.sql("insert into service_charge(id, order_id, kind, amount_cents, taxable) values (?, ?, 'DELIVERY_FEE', 300, false)")
                .params(UUID.randomUUID(), o[0]).update();
        UUID comp = rule(obj().put("name", "Comp").put("comp", true).put("appliesTo", "ITEM"));
        String ginaToken = s.staffToken(pos.token(), ginaPin);
        for (UUID item : List.of(fries, burger)) {
            applied(ginaToken, o[0], obj().put("discountId", comp.toString()).put("lineId", line(o[0], item).toString())
                    .put("reason", "Long wait"));
        }
        JsonNode b = bill(o[1]);
        assertThat(b.get("compCents").asLong()).isEqualTo(1500);
        assertThat(b.get("serviceChargeCents").asLong()).as("a fixed fee is not comped").isEqualTo(300);
        assertThat(b.get("dueCents").asLong()).isEqualTo(300);
    }

    // ------------------------------------------------------------------ B12c offline (device token alone)

    private HttpResponse<String> offline(UUID order, UUID clientId, UUID employee, UUID discount, java.time.Instant appliedAt) {
        ObjectNode b = obj().put("clientId", clientId.toString()).put("employeeId", employee.toString())
                .put("discountId", discount.toString()).put("appliedAt", appliedAt.toString());
        return a.send("POST", "/device/orders/" + order + "/discounts/offline", b.toString(), null, null, pos.token());
    }

    @Test
    void plainDiscountAppliesThroughOutbox() {
        UUID[] o = order();
        UUID tenPct = checkPct(100_000);
        java.time.Instant at = java.time.Instant.now().minusSeconds(60);
        HttpResponse<String> r = offline(o[0], UUID.randomUUID(), pat, tenPct, at);
        assertThat(r.statusCode()).as(r.body()).isEqualTo(201);
        UUID id = UUID.fromString(json(r).get("id").asString());
        assertThat(a.db.sql("select applied_by from order_discount where id = ?").params(id).query(UUID.class).single()).isEqualTo(pat);
        assertThat(bill(o[1]).get("discountCents").asLong()).isEqualTo(150);
        assertThat(offline(o[0], UUID.randomUUID(), sam, tenPct, at).statusCode()).as("never signed in on this POS").isEqualTo(409);
        assertThat(offline(UUID.randomUUID(), UUID.randomUUID(), pat, tenPct, at).statusCode()).as("order not synced yet").isEqualTo(404);
    }

    @Test
    void approvalDiscountRefusedOffline() {
        UUID[] o = order();
        UUID vip = rule(obj().put("name", "VIP").put("kind", "PCT").put("pctPpm", 200_000).put("appliesTo", "CHECK")
                .put("needsApproval", true));
        java.time.Instant at = java.time.Instant.now().minusSeconds(60);
        assertThat(offline(o[0], UUID.randomUUID(), pat, vip, at).statusCode()).isEqualTo(409);
        assertThat(a.count("select count(*) from order_discount where order_id = ?", o[0])).isZero();
    }

    @Test
    void scheduleJudgedAtClientTime() {
        ZoneId ny = ZoneId.of("America/New_York");
        LocalDate yesterday = LocalDate.now(ny).minusDays(1);
        ObjectNode body = obj().put("name", "Yesterday").put("kind", "PCT").put("pctPpm", 100_000).put("appliesTo", "CHECK");
        body.putObject("schedule").put("start", "00:00").put("end", "23:59").putArray("days").add(yesterday.getDayOfWeek().name());
        UUID yesterdayOnly = rule(body);
        java.time.Instant noon = yesterday.atTime(12, 0).atZone(ny).toInstant();
        a.db.sql("update staff_session set created_at = ? where employee_id = ?").params(java.sql.Timestamp.from(noon.minusSeconds(1800)), pat)
                .update(); // Pat was signed in on this POS since yesterday 11:30

        UUID[] today = order();
        assertThat(offline(today[0], UUID.randomUUID(), pat, yesterdayOnly, noon).statusCode())
                .as("before the order opened: server time is used").isEqualTo(409);

        UUID[] o = order();
        a.db.sql("update orders set opened_at = ? where id = ?").params(java.sql.Timestamp.from(noon.minusSeconds(3600)), o[0]).update();
        assertThat(offline(o[0], UUID.randomUUID(), pat, yesterdayOnly, noon).statusCode()).isEqualTo(201);
        assertThat(offline(o[0], UUID.randomUUID(), pat, yesterdayOnly, java.time.Instant.now().plusSeconds(3600)).statusCode())
                .as("a future time is not believed").isEqualTo(409);
    }

    @Test
    void replayIsIdempotent() {
        UUID[] o = order();
        UUID tenPct = checkPct(100_000);
        UUID client = UUID.randomUUID();
        java.time.Instant at = java.time.Instant.now().minusSeconds(60);
        HttpResponse<String> first = offline(o[0], client, pat, tenPct, at);
        HttpResponse<String> again = offline(o[0], client, pat, tenPct, at);
        assertThat(first.statusCode()).isEqualTo(201);
        assertThat(again.statusCode()).isEqualTo(201);
        assertThat(json(again).get("id").asString()).isEqualTo(json(first).get("id").asString());
        assertThat(a.count("select count(*) from order_discount where order_id = ?", o[0])).isEqualTo(1);
        assertThat(offline(o[0], client, pat, checkPct(200_000), at).statusCode()).as("same id, other content").isEqualTo(409);
    }
}
