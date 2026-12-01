package com.squaretoast.kds;

import static com.squaretoast.testsupport.DeviceFixture.body;
import static org.assertj.core.api.Assertions.assertThat;

import com.squaretoast.testsupport.DeviceFixture;
import com.squaretoast.testsupport.DeviceFixture.Device;
import com.squaretoast.testsupport.DeviceFixture.Line;
import com.squaretoast.testsupport.MenuFixture;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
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

/** K4 (docs/plans/kds-ops.md §10.4): allergens, kitchen notes, rush/VIP and modifier highlight reach the ticket. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
class KitchenFlagsIT {

    @Container @ServiceConnection
    static final PostgreSQLContainer PG = new PostgreSQLContainer("postgres:17-alpine");

    @Autowired DataSource dataSource;
    @LocalServerPort int port;

    DeviceFixture d;
    MenuFixture m;
    UUID loc;
    UUID burger;
    UUID salad;
    UUID noBun;
    Device pos;
    Device kds;

    @BeforeEach
    void seed() {
        d = new DeviceFixture(dataSource, port);
        m = new MenuFixture(dataSource, port);
        loc = m.location();
        burger = m.menuItem(loc, "Burger", 1500);
        salad = m.menuItem(loc, "Salad", 900);
        d.assignStation(burger, d.station(loc, "Grill"));
        d.assignStation(salad, d.station(loc, "Cold"));
        UUID group = m.group(loc, "Bun", 0, 1);
        noBun = m.option(group, "No bun", 0);
        m.exec("insert into menu_item_modifier_group(menu_item_id, modifier_group_id) values (?, ?)", burger, group);
        m.exec("update modifier_option set kds_highlight = 'RED' where id = ?", noBun);
        d.table(loc, "T4");
        pos = d.enrolledDevice(loc);
        kds = d.enrolledDevice(loc);
    }

    /** Places one course (burger then salad) with {@code edit} applied to the payload; returns the sync result. */
    private String place(UUID order, UUID course, Consumer<ObjectNode> edit) {
        ObjectNode mutation = d.orderPlaced(UUID.randomUUID(), order, loc, Map.of(1, course),
                List.of(new Line(burger, 1, 1, 1, 1500), new Line(salad, 1, 1, 1, 900)));
        ObjectNode payload = (ObjectNode) DeviceFixture.JSON.readTree(mutation.get("payloadJson").asString());
        edit.accept(payload);
        mutation.put("payloadJson", payload.toString());
        return DeviceFixture.results(d.sync(pos.token(), List.of(mutation))).values().iterator().next().get(0);
    }

    private static ObjectNode line(ObjectNode payload, int i) {
        return (ObjectNode) payload.get("lines").get(i);
    }

    private static List<String> codes(JsonNode allergens) {
        List<String> out = new java.util.ArrayList<>();
        for (JsonNode a : allergens) {
            out.add(a.get("code").asString());
        }
        return out;
    }

    private JsonNode firedTicket(UUID course) {
        assertThat(d.transition(kds.token(), course, "FIRE", "HOLD").statusCode()).isEqualTo(200);
        for (JsonNode t : body(d.board(kds.token())).get("tickets")) {
            if (t.get("courseId").asString().equals(course.toString())) {
                return t;
            }
        }
        throw new AssertionError("course not on the board");
    }

    @Test
    void priorityNoteAllergensAndHighlightReachTheTicket() {
        UUID order = UUID.randomUUID();
        UUID course = UUID.randomUUID();
        String result = place(order, course, p -> {
            p.put("priority", "VIP");
            ObjectNode burgerLine = line(p, 0);
            burgerLine.put("note", "  well done, cut in half  ");
            burgerLine.putArray("allergens").add("SESAME").add("WHEAT").add("SESAME"); // a repeat collapses
            burgerLine.putArray("optionIds").add(noBun.toString());
            line(p, 1).putArray("allergens").add("PEANUT");
        });
        assertThat(result).isEqualTo("APPLIED");

        JsonNode t = firedTicket(course);
        assertThat(t.get("priority").asString()).isEqualTo("VIP");
        assertThat(codes(t.get("allergens"))).containsExactly("PEANUT", "SESAME", "WHEAT"); // every line's, so each station sees the table's allergies
        JsonNode burgerLine = t.get("lines").get(0);
        assertThat(burgerLine.get("name").asString()).isEqualTo("Burger");
        assertThat(burgerLine.get("note").asString()).isEqualTo("well done, cut in half");
        assertThat(codes(burgerLine.get("allergens"))).containsExactly("SESAME", "WHEAT");
        assertThat(burgerLine.get("allergens").get(0).get("label").asString()).isEqualTo("Sesame");
        assertThat(burgerLine.get("options").get(0).get("name").asString()).isEqualTo("No bun");
        assertThat(burgerLine.get("options").get(0).get("highlight").asString()).isEqualTo("RED");
        assertThat(burgerLine.get("modifiers").get(0).asString()).isEqualTo("No bun"); // old clients keep working
    }

    @Test
    void anOlderPosThatSendsNoneOfThemGetsAPlainTicket() {
        UUID course = UUID.randomUUID();
        assertThat(place(UUID.randomUUID(), course, p -> line(p, 0).put("note", "   "))).isEqualTo("APPLIED");

        JsonNode t = firedTicket(course);
        assertThat(t.get("priority").asString()).isEqualTo("NORMAL");
        assertThat(t.get("allergens")).isEmpty();
        JsonNode first = t.get("lines").get(0);
        assertThat(first.get("note").isNull()).isTrue(); // blank means no note
        assertThat(first.get("allergens")).isEmpty();
        assertThat(first.get("options")).isEmpty();
    }

    @Test
    void aLongNoteAnUnknownAllergenOrABadPriorityIsRefusedAndLeavesNoOrder() {
        record Bad(String reason, Consumer<ObjectNode> edit) {}
        for (Bad bad : List.of(
                new Bad("INVALID_LINE", p -> line(p, 0).put("note", "x".repeat(141))),
                new Bad("INVALID_LINE", p -> line(p, 0).putArray("allergens").add("UNICORN")),
                new Bad("INVALID_MUTATION", p -> p.put("priority", "URGENT")))) {
            UUID order = UUID.randomUUID();
            ObjectNode mutation = d.orderPlaced(UUID.randomUUID(), order, loc, Map.of(1, UUID.randomUUID()),
                    List.of(new Line(burger, 1, 1, 1, 1500), new Line(salad, 1, 1, 1, 900)));
            ObjectNode payload = (ObjectNode) DeviceFixture.JSON.readTree(mutation.get("payloadJson").asString());
            bad.edit().accept(payload);
            mutation.put("payloadJson", payload.toString());
            List<String> r = DeviceFixture.results(d.sync(pos.token(), List.of(mutation))).values().iterator().next();
            assertThat(r).containsExactly("CONFLICT", bad.reason());
            assertThat(d.count("select count(*) from orders where id = ?", order)).isZero();
            assertThat(d.count("select count(*) from order_line where order_id = ?", order)).isZero();
            assertThat(d.count("""
                    select count(*) from order_line_allergen x where not exists
                    (select 1 from order_line l where l.id = x.order_line_id)""")).isZero();
        }
        assertThat(place(UUID.randomUUID(), UUID.randomUUID(), p -> line(p, 0).put("note", "x".repeat(140))))
                .isEqualTo("APPLIED"); // 140 is the limit, not 139
    }
}
