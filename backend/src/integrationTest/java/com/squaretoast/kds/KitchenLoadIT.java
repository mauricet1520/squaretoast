package com.squaretoast.kds;

import static com.squaretoast.testsupport.DeviceFixture.body;
import static org.assertj.core.api.Assertions.assertThat;

import com.squaretoast.testsupport.DeviceFixture;
import com.squaretoast.testsupport.DeviceFixture.Device;
import com.squaretoast.testsupport.DeviceFixture.Line;
import com.squaretoast.testsupport.MenuFixture;
import com.squaretoast.testsupport.SseClient;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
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

/**
 * K9 (docs/plans/kds-ops.md): the kitchen's load (items and orders being cooked now) and the quote it gives online
 * orders, from {@code kitchen_capacity}. Internal: device token only, never on the public stream.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
class KitchenLoadIT {

    @Container @ServiceConnection
    static final PostgreSQLContainer PG = new PostgreSQLContainer("postgres:17-alpine");

    private static final Duration WAIT = Duration.ofSeconds(5);

    @Autowired DataSource dataSource;
    @Autowired KitchenLoadPublisher publisher;
    @LocalServerPort int port;

    DeviceFixture d;
    MenuFixture m;
    UUID loc;
    UUID burger;
    UUID fries;
    Device pos;
    Device kds;
    UUID order;
    UUID mains;
    UUID sides;

    @BeforeEach
    void seed() {
        d = new DeviceFixture(dataSource, port);
        m = new MenuFixture(dataSource, port);
        loc = m.location();
        burger = m.menuItem(loc, "Burger", 1500);
        fries = m.menuItem(loc, "Fries", 500);
        UUID grill = d.station(loc, "Grill");
        d.assignStation(burger, grill);
        d.assignStation(fries, grill);
        d.table(loc, "T4");
        pos = d.enrolledDevice(loc);
        kds = d.enrolledDevice(loc);
        order = UUID.randomUUID();
        mains = UUID.randomUUID();
        sides = UUID.randomUUID();
        // mains: 2 burgers + 1 fries (3 items); sides: 4 fries, left on hold
        place(pos, order, loc, Map.of(1, mains, 2, sides),
                List.of(new Line(burger, 1, 1, 2, 1500), new Line(fries, 1, 1, 1, 500), new Line(fries, 1, 2, 4, 500)));
    }

    private void place(Device device, UUID orderId, UUID location, Map<Integer, UUID> courses, List<Line> lines) {
        HttpResponse<String> r = d.sync(device.token(), List.of(d.orderPlaced(UUID.randomUUID(), orderId, location, courses, lines)));
        assertThat(DeviceFixture.results(r).values()).allMatch(v -> v.get(0).equals("APPLIED"));
    }

    private JsonNode load() {
        HttpResponse<String> r = d.kitchenLoad(kds.token());
        assertThat(r.statusCode()).isEqualTo(200);
        return body(r);
    }

    @Test
    void anIdleKitchenAcceptsAtTheDefaultQuote() {
        JsonNode l = load();
        assertThat(l.get("openItems").asInt()).isZero();
        assertThat(l.get("openOrders").asInt()).isZero();
        assertThat(l.get("acceptNow").asBoolean()).isTrue();
        assertThat(l.get("quoteMinutes").asInt()).isEqualTo(15);
        assertThat(l.get("delayUntil").isNull()).isTrue();
    }

    @Test
    void onlyFiredWorkCountsAndItemsCountByQuantity() {
        d.transition(kds.token(), mains, "FIRE", "HOLD");
        JsonNode l = load();
        assertThat(l.get("openItems").asInt()).isEqualTo(3); // the held 4 fries are not cooking yet
        assertThat(l.get("openOrders").asInt()).isEqualTo(1);

        d.transition(kds.token(), mains, "BUMP", "FIRED"); // done food is not load
        assertThat(load().get("openItems").asInt()).isZero();
    }

    @Test
    void aFullBucketDelaysNewOrdersAndRaisesTheQuote() {
        m.exec("insert into kitchen_capacity(location_id, items_per_15m, orders_per_15m, base_quote_min) values (?, 3, null, 20)", loc);
        d.transition(kds.token(), mains, "FIRE", "HOLD");
        Instant before = Instant.now();
        JsonNode l = load();
        assertThat(l.get("acceptNow").asBoolean()).isFalse();
        assertThat(l.get("quoteMinutes").asInt()).isEqualTo(35);
        Instant until = Instant.parse(l.get("delayUntil").asString());
        assertThat(until).isBetween(before.plus(Duration.ofMinutes(15)).minusSeconds(2), Instant.now().plus(Duration.ofMinutes(15)).plusSeconds(2));
    }

    @Test
    void anotherLocationsKitchenIsNotCounted() {
        UUID other = m.location();
        UUID soup = m.menuItem(other, "Soup", 700);
        d.assignStation(soup, d.station(other, "Line"));
        Device otherPos = d.enrolledDevice(other);
        UUID otherOrder = UUID.randomUUID();
        UUID otherCourse = UUID.randomUUID();
        place(otherPos, otherOrder, other, Map.of(1, otherCourse), List.of(new Line(soup, 1, 1, 9, 700)));
        d.transition(otherPos.token(), otherCourse, "FIRE", "HOLD");

        assertThat(load().get("openItems").asInt()).isZero();
    }

    // ---- Audit (K9) ----

    @Test
    void aVoidedOrderIsNotLoad() {
        d.transition(kds.token(), mains, "FIRE", "HOLD");
        m.exec("update orders set status = 'VOID' where id = ?", order);
        assertThat(load().get("openItems").asInt()).isZero();
    }

    @Test
    void aLineGoingToTwoStationsCountsOnce() {
        UUID second = UUID.randomUUID();
        UUID course = UUID.randomUUID();
        d.route(burger, d.station(loc, "Pass"));
        place(pos, second, loc, Map.of(1, course), List.of(new Line(burger, 1, 1, 2, 1500)));
        d.transition(kds.token(), course, "FIRE", "HOLD");
        assertThat(load().get("openItems").asInt()).isEqualTo(2);
    }

    @Test
    void aKitchenThatGoesIdleIsToldOnceThenForgotten() throws Exception {
        publisher.publishChanged();
        try (SseClient stream = SseClient.open(d.kdsStreamUrl(d.streamTicket(kds.token()), null), null)) {
            d.transition(kds.token(), mains, "FIRE", "HOLD");
            stream.next(WAIT);
            publisher.publishChanged();
            assertThat(stream.next(WAIT).data().get("openItems").asInt()).isEqualTo(3);

            d.transition(kds.token(), mains, "BUMP", "FIRED");
            stream.next(WAIT); // the course event
            publisher.publishChanged();
            SseClient.Event idle = stream.next(WAIT);
            assertThat(idle.name()).isEqualTo("kitchen");
            assertThat(idle.data().get("openItems").asInt()).isZero();

            publisher.publishChanged();
            assertThat(stream.poll(Duration.ofMillis(300))).isNull();
        }
    }

    @Test
    void theLoadNeedsADeviceToken() {
        assertThat(d.kitchenLoad(null).statusCode()).isEqualTo(401);
    }

    @Test
    void kitchenScreensHearTheLoadWhenItChangesAndOnlyThen() throws Exception {
        publisher.publishChanged(); // settle: whatever this location had before the test
        try (SseClient stream = SseClient.open(d.kdsStreamUrl(d.streamTicket(kds.token()), null), null)) {
            d.transition(kds.token(), mains, "FIRE", "HOLD");
            assertThat(stream.next(WAIT).name()).isEqualTo("course");

            publisher.publishChanged();
            SseClient.Event e = stream.next(WAIT);
            assertThat(e.name()).isEqualTo("kitchen");
            assertThat(e.data().get("openItems").asInt()).isEqualTo(3);

            publisher.publishChanged(); // nothing changed: nothing sent
            assertThat(stream.poll(Duration.ofMillis(300))).isNull();
        }
    }

    @Test
    void theLoadNeverReachesThePublicStream() throws Exception {
        try (SseClient pub = SseClient.connect(m.baseUrl(), loc, null)) {
            d.transition(kds.token(), mains, "FIRE", "HOLD");
            publisher.publishChanged();
            assertThat(pub.poll(Duration.ofMillis(500))).isNull();
        }
    }
}
