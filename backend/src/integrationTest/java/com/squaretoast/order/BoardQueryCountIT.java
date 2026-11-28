package com.squaretoast.order;

import static org.assertj.core.api.Assertions.assertThat;

import com.squaretoast.testsupport.DeviceFixture;
import com.squaretoast.testsupport.DeviceFixture.Device;
import com.squaretoast.testsupport.DeviceFixture.Line;
import com.squaretoast.testsupport.MenuFixture;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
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
import tools.jackson.databind.node.ObjectNode;

/** Board fix (docs/plans/kds-ops.md §10.5): the board runs a fixed number of queries, however many tickets it has. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
class BoardQueryCountIT {

    @Container @ServiceConnection
    static final PostgreSQLContainer PG = new PostgreSQLContainer("postgres:17-alpine");

    /** One head query plus one each for options, allergens, tasks and lines. */
    private static final int BOARD_QUERIES = 5;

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
        pos = d.enrolledDevice(loc);
        kds = d.enrolledDevice(loc);
    }

    /** Fires one course: a burger (no bun, sesame) and, on odd {@code i}, a salad with peanut. */
    private UUID fire(int i) {
        UUID course = UUID.randomUUID();
        List<Line> lines = i % 2 == 0 ? List.of(new Line(burger, 1, 1, 1, 1500))
                : List.of(new Line(burger, 1, 1, 1, 1500), new Line(salad, 1, 1, 1, 900));
        ObjectNode mutation = d.orderPlaced(UUID.randomUUID(), UUID.randomUUID(), loc, Map.of(1, course), lines);
        ObjectNode payload = (ObjectNode) DeviceFixture.JSON.readTree(mutation.get("payloadJson").asString());
        ObjectNode burgerLine = (ObjectNode) payload.get("lines").get(0);
        burgerLine.putArray("optionIds").add(noBun.toString());
        burgerLine.putArray("allergens").add("SESAME");
        if (i % 2 == 1) {
            ((ObjectNode) payload.get("lines").get(1)).putArray("allergens").add("PEANUT");
        }
        mutation.put("payloadJson", payload.toString());
        assertThat(DeviceFixture.results(d.sync(pos.token(), List.of(mutation))).values().iterator().next().get(0))
                .isEqualTo("APPLIED");
        assertThat(d.transition(kds.token(), course, "FIRE", "HOLD").statusCode()).isEqualTo(200);
        return course;
    }

    private int queriesFor(AtomicInteger counter, KdsTickets tickets) {
        counter.set(0);
        tickets.board(loc);
        return counter.get();
    }

    @Test
    void theBoardRunsTheSameFewQueriesForOneTicketOrTwenty() {
        AtomicInteger counter = new AtomicInteger();
        KdsTickets tickets = new KdsTickets(JdbcClient.create(counting(dataSource, counter)));

        fire(0);
        int one = queriesFor(counter, tickets);
        for (int i = 1; i < 20; i++) {
            fire(i);
        }
        int twenty = queriesFor(counter, tickets);

        assertThat(one).isLessThanOrEqualTo(BOARD_QUERIES);
        assertThat(twenty).isEqualTo(one);
    }

    @Test
    void batchedLinesStayOnTheirOwnTicket() {
        UUID even = fire(0);
        UUID odd = fire(1);
        List<KdsTickets.Ticket> board = new KdsTickets(JdbcClient.create(dataSource)).board(loc);

        KdsTickets.Ticket a = board.stream().filter(t -> t.courseId().equals(even)).findFirst().orElseThrow();
        KdsTickets.Ticket b = board.stream().filter(t -> t.courseId().equals(odd)).findFirst().orElseThrow();
        assertThat(a.lines()).extracting(KdsTickets.Line::name).containsExactly("Burger");
        assertThat(a.allergens()).extracting(KdsTickets.Allergen::code).containsExactly("SESAME");
        assertThat(a.stationsTotal()).isEqualTo(1);
        assertThat(b.lines()).extracting(KdsTickets.Line::name).containsExactly("Burger", "Salad");
        assertThat(b.allergens()).extracting(KdsTickets.Allergen::code).containsExactly("PEANUT", "SESAME");
        assertThat(b.stationsTotal()).isEqualTo(2);
        KdsTickets.Line burgerB = b.lines().get(0);
        assertThat(burgerB.options()).containsExactly(new KdsTickets.Option("No bun", "RED"));
        assertThat(burgerB.allergens()).extracting(KdsTickets.Allergen::code).containsExactly("SESAME");
        assertThat(burgerB.tasks()).extracting(KdsTickets.Task::station).containsExactly("Grill");
        assertThat(b.lines().get(1).options()).isEmpty();
        assertThat(b.lines().get(1).allergens()).extracting(KdsTickets.Allergen::code).containsExactly("PEANUT");
        assertThat(b.lines().get(1).tasks()).extracting(KdsTickets.Task::station).containsExactly("Cold");
    }

    /** Wraps {@code real} so each statement prepared or created on any of its connections adds one to {@code n}. */
    private static DataSource counting(DataSource real, AtomicInteger n) {
        return (DataSource) Proxy.newProxyInstance(DataSource.class.getClassLoader(), new Class<?>[] {DataSource.class},
                (proxy, method, args) -> {
                    Object result = call(method, real, args);
                    if (result instanceof Connection c && method.getName().equals("getConnection")) {
                        return Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[] {Connection.class},
                                (p2, m2, a2) -> {
                                    if (m2.getName().startsWith("prepare") || m2.getName().equals("createStatement")) {
                                        n.incrementAndGet();
                                    }
                                    return call(m2, c, a2);
                                });
                    }
                    return result;
                });
    }

    private static @Nullable Object call(Method method, Object target, @Nullable Object @Nullable [] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException e) {
            throw java.util.Objects.requireNonNullElse(e.getCause(), e);
        }
    }
}
