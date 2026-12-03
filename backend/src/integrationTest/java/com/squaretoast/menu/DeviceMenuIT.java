package com.squaretoast.menu;

import static org.assertj.core.api.Assertions.assertThat;

import com.squaretoast.testsupport.MenuFixture;
import java.time.LocalDate;
import java.time.ZoneId;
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

/**
 * Slice B8: the POS gets every active item it may show (honouring {@code visible_pos}), plus its menus with hours,
 * whether each is open now, the store time zone and the next change, so it can work out opening offline. It may still
 * ring an item whose menu is closed: an order rung in just before close may reach the server later.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
class DeviceMenuIT {

    @Container @ServiceConnection
    static final PostgreSQLContainer PG = new PostgreSQLContainer("postgres:17-alpine");

    @Autowired DataSource dataSource;
    @LocalServerPort int port;

    MenuFixture m;
    UUID loc;
    UUID burger;
    UUID soda;

    @BeforeEach
    void seed() {
        m = new MenuFixture(dataSource, port);
        loc = m.location();
        burger = m.menuItem(loc, "Burger", 1500);
        soda = m.menuItem(loc, "Soda", 300);
    }

    private int farDay() {
        LocalDate today = LocalDate.now(ZoneId.of(m.timezone(loc)));
        return 1 << (today.plusDays(3).getDayOfWeek().getValue() - 1);
    }

    private static List<String> itemIds(JsonNode menu) {
        List<String> out = new ArrayList<>();
        menu.get("items").forEach(i -> out.add(i.get("id").asString()));
        return out;
    }

    @Test
    void posHidesItemsNotVisibleOnPos() {
        UUID lunch = m.storeMenu(loc, "Lunch", "POS");
        m.menuSection(lunch, "All", 0, burger, soda);
        m.setVisible(soda, false, true);
        JsonNode menu = m.menu(loc);
        assertThat(itemIds(menu)).containsExactly(burger.toString());
        assertThat(menu.get("menus").get(0).get("sections").get(0).get("itemIds").toString())
                .as("sections never name an item the view leaves out").isEqualTo("[\"" + burger + "\"]");
        m.setVisible(soda, true, false);
        assertThat(itemIds(m.menu(loc))).as("QR visibility does not matter on the POS")
                .containsExactlyInAnyOrder(burger.toString(), soda.toString());
    }

    @Test
    void viewCarriesHoursAndTimezone() {
        UUID lunch = m.storeMenu(loc, "Lunch", "POS", "QR");
        m.menuHours(lunch, 0b0011111, "11:00", "15:00");
        m.menuSection(lunch, "Mains", 0, burger);
        m.menuSection(lunch, "Drinks", 1, soda);
        UUID guestOnly = m.storeMenu(loc, "QR specials", "QR");
        m.menuSection(guestOnly, "Specials", 0, soda);

        JsonNode menu = m.menu(loc);
        assertThat(menu.get("timezone").asString()).isEqualTo("America/New_York");
        assertThat(menu.get("nextChangeAt").isNull()).as("lunch opens or closes within the week").isFalse();
        assertThat(menu.get("menus")).as("QR-only menus are not the POS's").hasSize(1);
        JsonNode l = menu.get("menus").get(0);
        assertThat(l.get("id").asString()).isEqualTo(lunch.toString());
        assertThat(l.get("name").asString()).isEqualTo("Lunch");
        assertThat(l.get("openNow").isBoolean()).isTrue();
        JsonNode w = l.get("hours").get(0);
        assertThat(w.get("days").toString()).isEqualTo("[\"MON\",\"TUE\",\"WED\",\"THU\",\"FRI\"]");
        assertThat(w.get("start").asString()).isEqualTo("11:00");
        assertThat(w.get("end").asString()).isEqualTo("15:00");
        assertThat(l.get("sections").get(0).get("name").asString()).isEqualTo("Mains");
        assertThat(l.get("sections").get(1).get("itemIds").get(0).asString()).isEqualTo(soda.toString());
    }

    @Test
    void posAcceptsOrderForClosedItem() {
        UUID later = m.storeMenu(loc, "Later", "POS");
        m.menuHours(later, farDay(), "00:00", "23:59");
        m.menuSection(later, "Mains", 0, burger);

        JsonNode menu = m.menu(loc);
        assertThat(menu.get("menus").get(0).get("openNow").asBoolean()).isFalse();
        assertThat(itemIds(menu)).as("the POS lists closed items, to show under Closed now").contains(burger.toString());
        assertThat(m.commit(m.order(loc, burger, 1)).statusCode()).isEqualTo(200);
    }
}
