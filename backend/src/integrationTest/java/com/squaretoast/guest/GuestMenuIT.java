package com.squaretoast.guest;

import static com.squaretoast.testsupport.DeviceFixture.body;
import static com.squaretoast.testsupport.DeviceFixture.guestOrderBody;
import static org.assertj.core.api.Assertions.assertThat;

import com.squaretoast.testsupport.DeviceFixture;
import com.squaretoast.testsupport.DeviceFixture.GuestLine;
import com.squaretoast.testsupport.MenuFixture;
import com.squaretoast.testsupport.PaymentFixture;
import java.net.http.HttpResponse;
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
 * Slice B8: once a store has menus, a guest sees only items in a menu that is open now on QR (and still visible on
 * QR), and the server refuses an order for anything else. A store with no menus shows every active item, as before.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
class GuestMenuIT {

    @Container @ServiceConnection
    static final PostgreSQLContainer PG = new PostgreSQLContainer("postgres:17-alpine");

    @Autowired DataSource dataSource;
    @LocalServerPort int port;

    DeviceFixture d;
    MenuFixture m;
    UUID loc;
    UUID burger;
    UUID soda;
    String qr;

    @BeforeEach
    void seed() {
        d = new DeviceFixture(dataSource, port);
        m = new MenuFixture(dataSource, port);
        loc = new PaymentFixture(dataSource, port, "whsec_it").location(15, 5, 290, 30);
        d.taxRule("US", "FOOD", 72_500);
        burger = m.menuItem(loc, "Burger", 1500);
        soda = m.menuItem(loc, "Soda", 300);
        qr = d.table(loc, "T7");
    }

    /** A day mask holding only the day three days from today at the store, so the menu is surely closed now. */
    private int farDay() {
        LocalDate today = LocalDate.now(ZoneId.of(m.timezone(loc)));
        return 1 << (today.plusDays(3).getDayOfWeek().getValue() - 1);
    }

    private JsonNode guestMenu() {
        HttpResponse<String> r = d.guestTable(qr);
        assertThat(r.statusCode()).isEqualTo(200);
        return body(r).get("menu");
    }

    private static List<String> itemIds(JsonNode menu) {
        List<String> out = new ArrayList<>();
        menu.get("items").forEach(i -> out.add(i.get("id").asString()));
        return out;
    }

    private HttpResponse<String> order(UUID item) {
        return d.guestOrder(qr, guestOrderBody(UUID.randomUUID(), List.of(new GuestLine(item, 1, List.of()))));
    }

    @Test
    void storeWithNoMenusShowsEverything() {
        JsonNode menu = guestMenu();
        assertThat(itemIds(menu)).containsExactlyInAnyOrder(burger.toString(), soda.toString());
        assertThat(menu.get("menus")).isEmpty();
        assertThat(menu.get("timezone").asString()).isEqualTo(m.timezone(loc));
        assertThat(menu.get("nextChangeAt").isNull()).isTrue();
        assertThat(order(burger).statusCode()).isEqualTo(200);
    }

    @Test
    void qrHidesPosOnlyMenus() {
        UUID qrMenu = m.storeMenu(loc, "Drinks", "QR");
        m.menuSection(qrMenu, "Drinks", 0, soda);
        UUID posMenu = m.storeMenu(loc, "Staff", "POS");
        m.menuSection(posMenu, "Mains", 0, burger);

        JsonNode menu = guestMenu();
        assertThat(itemIds(menu)).containsExactly(soda.toString());
        assertThat(menu.get("menus")).hasSize(1);
        JsonNode drinks = menu.get("menus").get(0);
        assertThat(drinks.get("id").asString()).isEqualTo(qrMenu.toString());
        assertThat(drinks.get("openNow").asBoolean()).isTrue();
        assertThat(drinks.get("sections").get(0).get("itemIds").get(0).asString()).isEqualTo(soda.toString());

        m.setVisible(soda, true, false);
        JsonNode hidden = guestMenu();
        assertThat(itemIds(hidden)).as("the store's own QR switch still applies").isEmpty();
        assertThat(hidden.get("menus").get(0).get("sections").get(0).get("itemIds"))
                .as("sections never name an item the view leaves out").isEmpty();
    }

    @Test
    void qrHidesClosedMenus() {
        UUID later = m.storeMenu(loc, "Later", "QR");
        m.menuHours(later, farDay(), "00:00", "23:59");
        m.menuSection(later, "Mains", 0, burger);
        UUID always = m.storeMenu(loc, "Drinks", "QR");
        m.menuSection(always, "Drinks", 0, soda, burger);

        JsonNode menu = guestMenu();
        assertThat(itemIds(menu)).as("burger is also in an open menu").containsExactlyInAnyOrder(soda.toString(), burger.toString());
        JsonNode laterView = menu.get("menus").valueStream().filter(x -> x.get("id").asString().equals(later.toString()))
                .findFirst().orElseThrow();
        assertThat(laterView.get("openNow").asBoolean()).isFalse();
        assertThat(laterView.get("hours").get(0).get("days").size()).isOne();
        assertThat(menu.get("nextChangeAt").isNull()).as("the later menu opens within the week").isFalse();

        m.exec("delete from menu_section_item where menu_item_id = ? and section_id in (select id from menu_section where menu_id = ?)",
                burger, always);
        assertThat(itemIds(guestMenu())).containsExactly(soda.toString());
    }

    @Test
    void qrOrderForClosedItemIs422() {
        UUID later = m.storeMenu(loc, "Later", "QR");
        m.menuHours(later, farDay(), "00:00", "23:59");
        m.menuSection(later, "Mains", 0, burger);
        UUID drinks = m.storeMenu(loc, "Drinks", "QR");
        m.menuSection(drinks, "Drinks", 0, soda);

        HttpResponse<String> r = order(burger);
        assertThat(r.statusCode()).isEqualTo(422);
        assertThat(body(r).get("error").asString()).isEqualTo("ITEM_CLOSED");
        assertThat(body(r).get("itemId").asString()).isEqualTo(burger.toString());
        assertThat(order(soda).statusCode()).isEqualTo(200);

        UUID notOnAnyMenu = m.menuItem(loc, "Secret", 900);
        assertThat(order(notOnAnyMenu).statusCode()).as("an item on no menu is closed too").isEqualTo(422);
        m.exec("update menu set active = false where id = ?", drinks);
        assertThat(order(soda).statusCode()).as("a turned-off menu is closed").isEqualTo(422);
    }
}
