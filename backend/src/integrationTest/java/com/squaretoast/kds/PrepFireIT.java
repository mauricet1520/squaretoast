package com.squaretoast.kds;

import static com.squaretoast.testsupport.DeviceFixture.body;
import static org.assertj.core.api.Assertions.assertThat;

import com.squaretoast.order.KitchenRelease;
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
 * K8 (docs/plans/kds-ops.md §10.8): fire by prep time. When a course fires, each item starts so that all of them
 * finish together: {@code fire_at = first fire + (longest prep - own prep)}. An item with no prep time starts at once.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
class PrepFireIT {

    @Container @ServiceConnection
    static final PostgreSQLContainer PG = new PostgreSQLContainer("postgres:17-alpine");

    @Autowired DataSource dataSource;
    @Autowired KitchenRelease release;
    @LocalServerPort int port;

    DeviceFixture d;
    MenuFixture m;
    UUID loc;
    UUID steak;
    UUID salad;
    UUID bread;
    Device pos;
    Device kds;
    UUID order;
    UUID mains;

    @BeforeEach
    void seed() {
        d = new DeviceFixture(dataSource, port);
        m = new MenuFixture(dataSource, port);
        loc = m.location();
        steak = m.menuItem(loc, "Steak", 3000);
        salad = m.menuItem(loc, "Salad", 900);
        bread = m.menuItem(loc, "Bread", 300);
        UUID grill = d.station(loc, "Grill");
        UUID cold = d.station(loc, "Cold");
        d.assignStation(steak, grill);
        d.assignStation(salad, cold);
        d.assignStation(bread, cold);
        m.exec("update menu_item set prep_s = 600 where id = ?", steak);
        m.exec("update menu_item set prep_s = 240 where id = ?", salad); // bread: no prep time, starts at once
        d.table(loc, "T7");
        pos = d.enrolledDevice(loc);
        kds = d.enrolledDevice(loc);
        order = UUID.randomUUID();
        mains = UUID.randomUUID();
        HttpResponse<String> r = d.sync(pos.token(), List.of(d.orderPlaced(UUID.randomUUID(), order, loc, Map.of(1, mains),
                List.of(new Line(steak, 1, 1, 1, 3000), new Line(salad, 1, 1, 1, 900), new Line(bread, 1, 1, 1, 300)))));
        assertThat(DeviceFixture.results(r).values()).allMatch(v -> v.get(0).equals("APPLIED"));
    }

    private Object one(String sql, Object... params) {
        return d.row(sql, params).values().iterator().next();
    }

    private String state(UUID item) {
        return (String) one("""
                select t.state from kitchen_task t join order_line l on l.id = t.order_line_id
                where l.course_id = ? and l.menu_item_id = ?""", mains, item);
    }

    /** Seconds from the course's first fire to the item's start. */
    private long offset(UUID item) {
        return ((Number) one("""
                select extract(epoch from t.fire_at - c.fired_at) from kitchen_task t join order_line l on l.id = t.order_line_id
                join course c on c.id = l.course_id where l.course_id = ? and l.menu_item_id = ?""", mains, item)).longValue();
    }

    private Instant firedAt() {
        return ((java.sql.Timestamp) one("select fired_at from course where id = ?", mains)).toInstant();
    }

    @Test
    void theLongestItemAndItemsWithNoPrepTimeStartAtOnceTheRestWait() {
        d.transition(kds.token(), mains, "FIRE", "HOLD");

        assertThat(state(steak)).isEqualTo("COOKING");
        assertThat(state(bread)).isEqualTo("COOKING");
        assertThat(state(salad)).isEqualTo("WAITING");
        assertThat(offset(steak)).isZero();
        assertThat(offset(bread)).isZero();
        assertThat(offset(salad)).isEqualTo(360); // a 4-minute item on a 10-minute course starts 6 minutes in
    }

    @Test
    void aWaitingItemStartsWhenItsTimeComesAndScreensHearIt() throws Exception {
        d.transition(kds.token(), mains, "FIRE", "HOLD");
        Instant fired = firedAt();
        try (SseClient stream = SseClient.open(d.kdsStreamUrl(d.streamTicket(kds.token()), null), null)) {
            release.releaseDue(fired.plusSeconds(359));
            assertThat(state(salad)).isEqualTo("WAITING");

            release.releaseDue(fired.plusSeconds(360));
            assertThat(state(salad)).isEqualTo("COOKING");
            JsonNode ticket = stream.next(Duration.ofSeconds(5)).data();
            assertThat(ticket.get("courseId").asString()).isEqualTo(mains.toString());
            assertThat(ticket.toString()).doesNotContain("WAITING");
        }
        assertThat(d.count("""
                select count(*) from kitchen_task_event e join kitchen_task t on t.id = e.task_id join order_line l
                on l.id = t.order_line_id where l.menu_item_id = ? and e.from_state = 'WAITING' and e.to_state = 'COOKING'""",
                salad)).isEqualTo(1);
    }

    @Test
    void aHeldCourseNeverReleasesAndFiringAgainKeepsTheStartTimes() {
        d.transition(kds.token(), mains, "FIRE", "HOLD");
        long before = offset(salad);
        d.transition(kds.token(), mains, "UNFIRE", "FIRED");
        release.releaseDue(Instant.now().plus(Duration.ofHours(1)));
        assertThat(List.of(state(steak), state(salad), state(bread))).containsOnly("WAITING");

        d.transition(kds.token(), mains, "FIRE", "HOLD");
        assertThat(offset(salad)).isEqualTo(before);
        assertThat(state(steak)).isEqualTo("COOKING");
        assertThat(state(salad)).isEqualTo("WAITING");
    }

    @Test
    void aRecallDoesNotResetTheStartTimes() {
        d.transition(kds.token(), mains, "FIRE", "HOLD");
        d.transition(kds.token(), mains, "BUMP", "FIRED"); // expo finishes the whole course, waiting items too
        assertThat(List.of(state(steak), state(salad), state(bread))).containsOnly("DONE");
        d.transition(kds.token(), mains, "RECALL", "READY");
        assertThat(offset(salad)).isEqualTo(360);
        assertThat(List.of(state(steak), state(salad), state(bread))).containsOnly("COOKING"); // audit: recall restarts all
    }

    @Test
    void theTicketSaysWhenAWaitingItemStarts() {
        d.transition(kds.token(), mains, "FIRE", "HOLD");
        Instant fired = firedAt();
        JsonNode lines = body(d.board(kds.token())).get("tickets").get(0).get("lines");
        assertThat(lines).hasSize(3); // audit: the loop below must have something to check
        for (JsonNode l : lines) {
            JsonNode task = l.get("tasks").get(0);
            if (l.get("name").asString().equals("Salad")) {
                assertThat(Instant.parse(task.get("startsAt").asString())).isEqualTo(fired.plusSeconds(360));
            } else {
                assertThat(task.get("startsAt").isNull()).as(l.get("name").asString()).isTrue();
            }
        }
    }

    @Test
    void theReleaseJobRunsOnItsOwnWithinASecondOrSo() throws Exception {
        m.exec("update menu_item set prep_s = 2 where id = ?", steak);
        m.exec("update menu_item set prep_s = 0 where id = ?", salad);
        try (SseClient stream = SseClient.open(d.kdsStreamUrl(d.streamTicket(kds.token()), null), null)) {
            d.transition(kds.token(), mains, "FIRE", "HOLD");
            assertThat(state(salad)).isEqualTo("WAITING");
            stream.next(Duration.ofSeconds(5)); // the fire itself
            JsonNode released = stream.next(Duration.ofSeconds(5)).data();
            assertThat(released.toString()).doesNotContain("WAITING");
            Instant due = firedAt().plusSeconds(2);
            assertThat(Duration.between(due, Instant.now())).isLessThan(Duration.ofSeconds(3));
        }
        assertThat(state(salad)).isEqualTo("COOKING");
        // audit: and never early, on the database clock that set fire_at
        assertThat(d.count("""
                select count(*) from kitchen_task_event e join kitchen_task t on t.id = e.task_id
                join order_line l on l.id = t.order_line_id
                where l.menu_item_id = ? and e.to_state = 'COOKING' and e.at < t.fire_at""", salad)).isZero();
    }
}
