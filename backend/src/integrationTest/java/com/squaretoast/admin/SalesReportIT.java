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
import java.util.List;
import java.util.Map;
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
 * Slice B14: the sales summary. Per store per business date (the local date of sale), gross, voids, discounts, comps,
 * net = gross − voids − discounts − comps, service charges, tax, and succeeded payments split into tendered and tips.
 * Worked out from the same bill math the checks use, so it matches what guests were charged to the cent. Stores add up
 * only within one currency, and a store the person cannot report on refuses the whole request.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
class SalesReportIT {

    @Container @ServiceConnection
    static final PostgreSQLContainer PG = new PostgreSQLContainer("postgres:17-alpine");

    private static final String DAY = "2026-11-20";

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
    UUID pat; // server, no VOID
    UUID gina; // linked to a GM user at east
    User gmUser;
    String patToken;
    String ginaToken;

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
        gina = s.employee(owner, "Gina", manager, east, null);
        gmUser = a.user(merchant);
        a.grant(gmUser, "GM", "LOCATION", east);
        s.linkUser(owner, gina, gmUser);
        String patPin = s.pin(owner, pat);
        String ginaPin = s.pin(owner, gina);
        pos = d.enrolledDevice(east);
        patToken = s.staffToken(pos.token(), patPin);
        ginaToken = s.staffToken(pos.token(), ginaPin);
        fries = m.menuItem(east, "Fries", 1000);
        burger = m.menuItem(east, "Burger", 500);
        m.exec("delete from tax_rule where state_code = 'US'");
        m.exec("""
                insert into tax_rule(id, state_code, jurisdiction_code, tax_category, rate_ppm, effective_from)
                values (?, 'US', 'US-STATE', 'FOOD', 100000, date '2020-01-01')""", UUID.randomUUID());
    }

    // ------------------------------------------------------------------ helpers

    /** Fries ($10 each, course 1) and burgers ($5 each, course 2) on one check, synced from the POS, sold on DAY: {order, check}. */
    private UUID[] order(Device device, UUID location, int friesQty, int burgerQty) {
        UUID order = UUID.randomUUID();
        UUID check = UUID.randomUUID();
        List<Line> lines = new java.util.ArrayList<>();
        if (friesQty > 0) {
            lines.add(new Line(fries, 1, 1, friesQty, 1000));
        }
        if (burgerQty > 0) {
            lines.add(new Line(burger, 1, 2, burgerQty, 500));
        }
        ObjectNode placed = d.orderPlaced(UUID.randomUUID(), order, location, Map.of(1, UUID.randomUUID(), 2, UUID.randomUUID()),
                lines, check);
        assertThat(DeviceFixture.results(d.sync(device.token(), List.of(placed))).values()).allMatch(v -> v.get(0).equals("APPLIED"));
        a.db.sql("update orders set sold_on = cast(? as date) where id = ?").params(DAY, order).update();
        return new UUID[] {order, check};
    }

    private UUID[] order(int friesQty, int burgerQty) {
        return order(pos, east, friesQty, burgerQty);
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

    private void apply(String staffToken, UUID order, ObjectNode body) {
        HttpResponse<String> r = a.send("POST", "/device/orders/" + order + "/discounts", body.toString(), null, null, pos.token(),
                Map.of("X-Staff-Token", staffToken));
        assertThat(r.statusCode()).as(r.body()).isEqualTo(201);
    }

    private void voidLine(String staffToken, UUID order, UUID line, ObjectNode body) {
        HttpResponse<String> r = a.send("POST", "/device/orders/" + order + "/lines/" + line + "/void", body.toString(), null, null,
                pos.token(), Map.of("X-Staff-Token", staffToken));
        assertThat(r.statusCode()).as(r.body()).isEqualTo(201);
    }

    private void payment(UUID check, String method, long amount, long tip, String status) {
        a.db.sql("""
                insert into payment(id, check_id, processor, method, amount_cents, tip_cents, currency, status, idempotency_key)
                values (?, ?, 'STRIPE', ?, ?, ?, 'USD', ?, ?)""")
                .params(UUID.randomUUID(), check, method, amount, tip, status, UUID.randomUUID()).update();
    }

    private JsonNode bill(UUID check) {
        HttpResponse<String> r = d.bill(pos.token(), check);
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        return DeviceFixture.body(r);
    }

    private HttpResponse<String> report(Session who, String from, String to, UUID... stores) {
        StringBuilder ids = new StringBuilder();
        for (UUID store : stores) {
            ids.append(ids.isEmpty() ? "" : ",").append(store);
        }
        return a.call("GET", "/admin/reports/sales?locations=" + ids + "&from=" + from + "&to=" + to, null, who);
    }

    private JsonNode ok(Session who, String from, String to, UUID... stores) {
        HttpResponse<String> r = report(who, from, to, stores);
        assertThat(r.statusCode()).as(r.body()).isEqualTo(200);
        return json(r);
    }

    /** The store's total for DAY..DAY. */
    private JsonNode total(UUID store) {
        JsonNode body = ok(owner, DAY, DAY, store);
        assertThat(body.get("stores")).hasSize(1);
        return body.get("stores").get(0).get("total");
    }

    private static long cents(JsonNode n, String field) {
        assertThat(n.has(field)).as("has " + field + ": " + n).isTrue();
        return n.get(field).asLong();
    }

    // ------------------------------------------------------------------ the numbers

    @Test
    void netEqualsGrossMinusDiscountsCompsVoids() {
        UUID[] o = order(3, 1); // 3000 + 500
        voidLine(patToken, o[0], line(o[0], fries), obj().put("qty", 1).put("reason", "Rang in wrong")); // before send
        HttpResponse<String> fired = d.transition(pos.token(), d.courseOf(o[0], 1), "FIRE", "HOLD");
        assertThat(fired.statusCode()).as(fired.body()).isEqualTo(200);
        voidLine(ginaToken, o[0], line(o[0], fries), obj().put("qty", 1).put("reason", "Dropped").put("wasMade", true));
        UUID comp = rule(obj().put("name", "Comp").put("comp", true).put("appliesTo", "ITEM"));
        apply(ginaToken, o[0], obj().put("discountId", comp.toString()).put("lineId", line(o[0], burger).toString()).put("reason", "Cold"));
        UUID pct = rule(obj().put("name", "20%").put("kind", "PCT").put("pctPpm", 200_000).put("appliesTo", "CHECK"));
        apply(patToken, o[0], obj().put("discountId", pct.toString()));

        JsonNode t = total(east);
        assertThat(cents(t, "grossCents")).isEqualTo(3500);
        assertThat(cents(t, "voidsCents")).isEqualTo(2000);
        assertThat(cents(t, "voidsMadeCents")).isEqualTo(1000);
        assertThat(cents(t, "compsCents")).isEqualTo(500);
        assertThat(cents(t, "discountsCents")).isEqualTo(200);
        assertThat(cents(t, "netCents")).isEqualTo(3500 - 2000 - 200 - 500);
        assertThat(cents(t, "taxCents")).isEqualTo(80);
        assertThat(cents(t, "orders")).isEqualTo(1);
        assertThat(cents(t, "avgOrderCents")).isEqualTo(800);
        assertThat(cents(t, "netCents")).as("the bill agrees").isEqualTo(bill(o[1]).get("subtotalCents").asLong()
                - bill(o[1]).get("discountCents").asLong() - bill(o[1]).get("compCents").asLong());
    }

    @Test
    void matchesCheckBalanceToTheCent() {
        UUID[] o = order(1, 1);
        UUID other = UUID.randomUUID();
        a.db.sql("insert into guest_check(id, order_id, label) values (?, ?, 'Check 2')").params(other, o[0]).update();
        // the fries are split a third and two thirds, so every figure has a rounding cent to place
        a.db.sql("""
                with part as (update check_allocation set numerator = 2, denominator = 3 where order_line_id = ? returning 1)
                insert into check_allocation(check_id, order_line_id, numerator, denominator) select ?, ?, 1, 3 from part""")
                .params(line(o[0], fries), other, line(o[0], fries)).update();
        a.db.sql("insert into service_charge(id, order_id, kind, rate_bps, taxable) values (?, ?, 'MANDATORY', 1800, true)")
                .params(UUID.randomUUID(), o[0]).update();
        m.exec("""
                insert into tax_rule(id, state_code, jurisdiction_code, tax_category, rate_ppm, effective_from)
                values (?, 'US', 'US-STATE', 'SERVICE_CHARGE', 100000, date '2020-01-01')""", UUID.randomUUID());
        UUID pct = rule(obj().put("name", "15%").put("kind", "PCT").put("pctPpm", 150_000).put("appliesTo", "CHECK"));
        apply(patToken, o[0], obj().put("discountId", pct.toString()));

        JsonNode one = bill(o[1]);
        JsonNode two = bill(other);
        JsonNode t = total(east);
        assertThat(cents(t, "grossCents")).isEqualTo(1500);
        assertThat(cents(t, "discountsCents")).isEqualTo(one.get("discountCents").asLong() + two.get("discountCents").asLong());
        assertThat(cents(t, "serviceChargesCents")).isEqualTo(one.get("serviceChargeCents").asLong() + two.get("serviceChargeCents").asLong());
        assertThat(cents(t, "taxCents")).isEqualTo(one.get("taxCents").asLong() + two.get("taxCents").asLong());
    }

    @Test
    void splitChecksShareServiceChargeExactly() {
        UUID[] o = order(1, 1);
        UUID other = UUID.randomUUID();
        a.db.sql("insert into guest_check(id, order_id, label) values (?, ?, 'Check 2')").params(other, o[0]).update();
        for (UUID item : List.of(fries, burger)) {
            a.db.sql("""
                    with half as (update check_allocation set numerator = 1, denominator = 2 where order_line_id = ? returning 1)
                    insert into check_allocation(check_id, order_line_id, numerator, denominator) select ?, ?, 1, 2 from half""")
                    .params(line(o[0], item), other, line(o[0], item)).update();
        }
        a.db.sql("insert into service_charge(id, order_id, kind, amount_cents, taxable) values (?, ?, 'DELIVERY_FEE', 301, false)")
                .params(UUID.randomUUID(), o[0]).update();
        assertThat(bill(o[1]).get("serviceChargeCents").asLong() + bill(other).get("serviceChargeCents").asLong())
                .as("two equal checks never both take the odd cent").isEqualTo(301);
        assertThat(cents(total(east), "serviceChargesCents")).isEqualTo(301);
    }

    @Test
    void oddCentGoesToTheLowerCheckIdAsTheDatabaseSortsIt() {
        UUID[] o = order(1, 1);
        String tail = UUID.randomUUID().toString().substring(8);
        // Postgres sorts 7fffffff... before 80000000...; Java's UUID.compareTo (signed) sorts them the other way
        UUID low = UUID.fromString("7fffffff" + tail);
        UUID high = UUID.fromString("80000000" + tail);
        for (UUID check : List.of(low, high)) {
            a.db.sql("insert into guest_check(id, order_id, label) values (?, ?, 'Split')").params(check, o[0]).update();
        }
        for (UUID item : List.of(fries, burger)) {
            a.db.sql("""
                    with half as (update check_allocation set check_id = ?, numerator = 1, denominator = 2 where order_line_id = ? returning 1)
                    insert into check_allocation(check_id, order_line_id, numerator, denominator) select ?, ?, 1, 2 from half""")
                    .params(low, line(o[0], item), high, line(o[0], item)).update();
        }
        a.db.sql("insert into service_charge(id, order_id, kind, amount_cents, taxable) values (?, ?, 'DELIVERY_FEE', 301, false)")
                .params(UUID.randomUUID(), o[0]).update();
        assertThat(bill(low).get("serviceChargeCents").asLong()).isEqualTo(151);
        assertThat(bill(high).get("serviceChargeCents").asLong()).isEqualTo(150);
    }

    @Test
    void unclaimedSplitPartStillCounts() {
        UUID[] o = order(1, 1);
        // the burger is on no check yet
        a.db.sql("delete from check_allocation where order_line_id = ?").params(line(o[0], burger)).update();
        assertThat(bill(o[1]).get("subtotalCents").asLong()).isEqualTo(1000);
        JsonNode t = total(east);
        assertThat(cents(t, "grossCents")).isEqualTo(1500);
        assertThat(cents(t, "netCents")).isEqualTo(1500);
        assertThat(cents(t, "taxCents")).isEqualTo(150);
    }

    @Test
    void openGuestOrderIsNotASale() {
        UUID guest = m.order(east, fries, 2); // OPEN, never accepted
        a.db.sql("update orders set sold_on = cast(? as date) where id = ?").params(DAY, guest).update();
        order(1, 0);
        JsonNode t = total(east);
        assertThat(cents(t, "orders")).isEqualTo(1);
        assertThat(cents(t, "grossCents")).isEqualTo(1000);
    }

    @Test
    void rejectedGuestOrderIsNotASale() {
        UUID guest = m.order(east, fries, 2);
        a.db.sql("update orders set sold_on = cast(? as date) where id = ?").params(DAY, guest).update();
        voidLine(patToken, guest, line(guest, fries), obj().put("qty", 2).put("reason", "Guest left"));
        assertThat(m.status(guest)).isEqualTo("VOID");
        JsonNode t = total(east);
        assertThat(cents(t, "orders")).isZero();
        assertThat(cents(t, "grossCents")).isZero();
        assertThat(cents(t, "voidsCents")).isZero();
    }

    @Test
    void fullyVoidedOrderNetsToZero() {
        UUID[] o = order(2, 1);
        HttpResponse<String> r = a.send("POST", "/device/orders/" + o[0] + "/void", obj().put("reason", "Walked out").toString(),
                null, null, pos.token(), Map.of("X-Staff-Token", patToken));
        assertThat(r.statusCode()).as(r.body()).isEqualTo(204);
        JsonNode t = total(east);
        assertThat(cents(t, "grossCents")).isEqualTo(2500);
        assertThat(cents(t, "voidsCents")).isEqualTo(2500);
        assertThat(cents(t, "netCents")).isZero();
        assertThat(cents(t, "taxCents")).isZero();
        assertThat(cents(t, "orders")).isEqualTo(1);
    }

    @Test
    void tipsAndCollectedBySucceededPaymentsOnly() {
        UUID[] o = order(2, 0); // 2000 + 200 tax
        payment(o[1], "CARD_PRESENT", 1400, 200, "SUCCEEDED"); // 1200 of the bill + 200 tip
        payment(o[1], "CASH", 1000, 0, "SUCCEEDED");
        payment(o[1], "CARD_PRESENT", 999, 99, "FAILED");
        payment(o[1], "CARD_PRESENT", 888, 88, "CANCELED");
        UUID[] claimed = order(1, 0);
        a.db.sql("""
                insert into offline_check_claim(check_id, device_id, claim_sig, amount_cents, status, location_id, payload, expires_at)
                values (?, ?, ?, 1100, 'PENDING', ?, ?, now() + interval '1 day')""")
                .params(claimed[1], pos.id(), new byte[] {1}, east, new byte[] {1}).update();
        a.db.sql("""
                insert into payment(id, claim_check_id, processor, method, amount_cents, tip_cents, currency, status, idempotency_key)
                values (?, ?, 'STRIPE', 'BT_READER_OFFLINE', 1100, 0, 'USD', 'PENDING', ?)""")
                .params(UUID.randomUUID(), claimed[1], UUID.randomUUID()).update();

        JsonNode t = total(east);
        assertThat(cents(t, "collectedCents")).isEqualTo(2400);
        assertThat(cents(t, "tipsCents")).isEqualTo(200);
        assertThat(cents(t, "tenderedCents")).isEqualTo(2200);
        assertThat(cents(t, "pendingClaimsCents")).isEqualTo(1100);
        assertThat(cents(t.get("collectedByMethod"), "CARD_PRESENT")).isEqualTo(1400);
        assertThat(cents(t.get("collectedByMethod"), "CASH")).isEqualTo(1000);
        assertThat(cents(t, "netCents")).as("tips are not sales").isEqualTo(3000);
    }

    // ------------------------------------------------------------------ dates

    @Test
    void businessDateIsSoldOnNotUtcDate() {
        // a guest order with no sold_on, opened at 11:30 p.m. New York time: the UTC date is already the next day
        UUID late = m.order(east, fries, 1);
        a.db.sql("update orders set status = 'COMMITTED', committed_at = opened_at, opened_at = timestamptz '2026-11-20 04:30:00+00' where id = ?")
                .params(late).update();
        // a POS order sold on the 19th by the device's clock but opened on the server the next UTC morning
        UUID[] pos19 = order(0, 1);
        a.db.sql("update orders set sold_on = date '2026-11-19', opened_at = timestamptz '2026-11-20 06:00:00+00' where id = ?")
                .params(pos19[0]).update();

        JsonNode store = ok(owner, "2026-11-19", "2026-11-20", east).get("stores").get(0);
        JsonNode days = store.get("days");
        assertThat(days).hasSize(2);
        assertThat(days.get(0).get("date").asString()).isEqualTo("2026-11-19");
        assertThat(cents(days.get(0), "orders")).isEqualTo(2);
        assertThat(cents(days.get(0), "grossCents")).isEqualTo(1500);
        assertThat(days.get(1).get("date").asString()).isEqualTo("2026-11-20");
        assertThat(cents(days.get(1), "orders")).isZero();
        assertThat(cents(days.get(1), "grossCents")).isZero();
    }

    @Test
    void rangeOver92DaysIs400() {
        assertThat(report(owner, "2026-01-01", "2026-04-03", east).statusCode()).as("93 days").isEqualTo(400);
        assertThat(report(owner, "2026-01-01", "2026-04-02", east).statusCode()).as("92 days").isEqualTo(200);
        assertThat(report(owner, "2026-11-21", "2026-11-20", east).statusCode()).as("backwards").isEqualTo(400);
        assertThat(a.call("GET", "/admin/reports/sales?from=" + DAY + "&to=" + DAY, null, owner).statusCode())
                .as("no store").isEqualTo(400);
    }

    // ------------------------------------------------------------------ stores

    @Test
    void rollupAcrossLocationsSameCurrencyOnly() {
        UUID west = a.location(merchant);
        Device westPos = d.enrolledDevice(west);
        UUID westFries = m.menuItem(west, "Fries", 1000);
        UUID north = a.location(merchant);
        a.db.sql("insert into currency(code, minor_digits) values ('CAD', 2) on conflict do nothing").update();
        a.db.sql("update location set currency = 'CAD' where id = ?").params(north).update();
        order(2, 0);
        UUID westOrder = UUID.randomUUID();
        ObjectNode placed = d.orderPlaced(UUID.randomUUID(), westOrder, west, Map.of(1, UUID.randomUUID()),
                List.of(new Line(westFries, 1, 1, 3, 1000)), UUID.randomUUID());
        assertThat(DeviceFixture.results(d.sync(westPos.token(), List.of(placed))).values()).allMatch(v -> v.get(0).equals("APPLIED"));
        a.db.sql("update orders set sold_on = cast(? as date) where id = ?").params(DAY, westOrder).update();

        JsonNode body = ok(owner, DAY, DAY, east, west, north);
        assertThat(body.get("stores")).hasSize(3);
        JsonNode rollups = body.get("rollups");
        assertThat(rollups).hasSize(2);
        JsonNode usd = rollups.get(0).get("currency").asString().equals("USD") ? rollups.get(0) : rollups.get(1);
        JsonNode cad = rollups.get(0).get("currency").asString().equals("USD") ? rollups.get(1) : rollups.get(0);
        assertThat(usd.get("currency").asString()).isEqualTo("USD");
        assertThat(cents(usd.get("total"), "grossCents")).isEqualTo(2000 + 3000);
        assertThat(cents(usd.get("total"), "orders")).isEqualTo(2);
        assertThat(cad.get("currency").asString()).isEqualTo("CAD");
        assertThat(cents(cad.get("total"), "grossCents")).isZero();
    }

    @Test
    void locationOutsideScopeIs403NotFiltered() {
        UUID west = a.location(merchant);
        Session gm = a.session(gmUser);
        assertThat(report(gm, DAY, DAY, east).statusCode()).as("the GM's own store").isEqualTo(200);
        assertThat(report(gm, DAY, DAY, east, west).statusCode()).isEqualTo(403);
        User staff = a.user(merchant);
        a.grant(staff, "STAFF", "LOCATION", east);
        assertThat(report(a.session(staff), DAY, DAY, east).statusCode()).as("no REPORTS_SALES").isEqualTo(403);
    }

    @Test
    void otherMerchantLocationIs404() {
        UUID elsewhere = a.location(a.merchant());
        assertThat(report(owner, DAY, DAY, east, elsewhere).statusCode()).isEqualTo(404);
        assertThat(a.call("GET", "/admin/reports/sales?locations=" + east + "&from=" + DAY + "&to=" + DAY, null, null).statusCode())
                .as("no session").isEqualTo(401);
    }
}
