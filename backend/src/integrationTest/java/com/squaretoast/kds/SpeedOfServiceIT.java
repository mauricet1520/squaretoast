package com.squaretoast.kds;

import static org.assertj.core.api.Assertions.assertThat;

import com.squaretoast.domain.kitchen.SpeedStats;
import com.squaretoast.testsupport.DeviceFixture;
import com.squaretoast.testsupport.DeviceFixture.Device;
import com.squaretoast.testsupport.DeviceFixture.Line;
import com.squaretoast.testsupport.MenuFixture;
import java.net.http.HttpResponse;
import java.sql.Timestamp;
import java.time.Instant;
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

/**
 * K10 (docs/plans/kds-ops.md): speed of service from the kitchen's own history (course transitions and task events):
 * fire to ready, ready to served, late count, by daypart (location's local time) and channel, and cook time per station.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
class SpeedOfServiceIT {

    @Container @ServiceConnection
    static final PostgreSQLContainer PG = new PostgreSQLContainer("postgres:17-alpine");

    /** 2026-11-10 in America/New_York (UTC-5): the fixture location's day. */
    private static final Instant DAY = Instant.parse("2026-11-10T05:00:00Z");
    private static final Instant LUNCH = Instant.parse("2026-11-10T17:30:00Z");   // 12:30 local
    private static final Instant DINNER = Instant.parse("2026-11-11T00:00:00Z");  // 19:00 local

    @Autowired DataSource dataSource;
    @Autowired SpeedOfService speed;
    @LocalServerPort int port;

    DeviceFixture d;
    MenuFixture m;
    UUID loc;
    UUID burger;
    Device pos;

    @BeforeEach
    void seed() {
        d = new DeviceFixture(dataSource, port);
        m = new MenuFixture(dataSource, port);
        loc = m.location();
        burger = m.menuItem(loc, "Burger", 1500);
        d.assignStation(burger, d.station(loc, "Grill"));
        pos = d.enrolledDevice(loc);
    }

    /** A one-course order with one burger; returns the course. */
    private UUID order(Device device, UUID location, UUID item) {
        UUID order = UUID.randomUUID();
        UUID course = UUID.randomUUID();
        HttpResponse<String> r = d.sync(device.token(), List.of(d.orderPlaced(UUID.randomUUID(), order, location,
                Map.of(1, course), List.of(new Line(item, 1, 1, 1, 1500)))));
        assertThat(DeviceFixture.results(r).values()).allMatch(v -> v.get(0).equals("APPLIED"));
        return course;
    }

    private void transition(UUID course, String from, String to, Instant at) {
        m.exec("insert into course_transition(course_id, from_state, to_state, at) values (?, ?, ?, ?)",
                course, from, to, Timestamp.from(at));
        m.exec("update course set state = ? where id = ?", to, course);
    }

    /** History as the kitchen would write it: fired, cooked for {@code cookS}, ready, maybe served. */
    private void history(UUID course, Instant fire, long cookS, long readyS, @Nullable Long servedS) {
        m.exec("update course set fired_at = ? where id = ?", Timestamp.from(fire), course);
        transition(course, "HOLD", "FIRE", fire);
        UUID task = (UUID) d.row("select t.id from kitchen_task t join order_line l on l.id = t.order_line_id where l.course_id = ?",
                course).values().iterator().next();
        m.exec("insert into kitchen_task_event(task_id, from_state, to_state, at) values (?, 'WAITING', 'COOKING', ?)", task, Timestamp.from(fire));
        // A station bump, as KitchenTasks writes it (audit: expo or course bumps are not station cook time).
        m.exec("insert into kitchen_task_event(task_id, from_state, to_state, at, by_station) values (?, 'COOKING', 'DONE', ?, true)",
                task, Timestamp.from(fire.plusSeconds(cookS)));
        m.exec("update kitchen_task set state = 'DONE' where id = ?", task);
        transition(course, "FIRE", "READY", fire.plusSeconds(readyS));
        if (servedS != null) {
            transition(course, "READY", "SERVED", fire.plusSeconds(servedS));
        }
    }

    /** The entry, failing the test (not NullAway) when it is missing. */
    private static SpeedStats key(Map<String, SpeedStats> m, String k) {
        assertThat(m).containsKey(k);
        return java.util.Objects.requireNonNull(m.get(k));
    }

    private SpeedReport report() {
        return speed.report(loc, DAY, DAY.plusSeconds(86_400));
    }

    private void seedDay() {
        history(order(pos, loc, burger), LUNCH, 200, 300, 420L);  // lunch, dine-in, 5 min, served 2 min later
        history(order(pos, loc, burger), DINNER, 400, 600, null); // dinner, dine-in, 10 min
        UUID takeout = order(pos, loc, burger);                   // dinner, takeout, recalled once, 20 min in the end
        m.exec("update orders set fulfillment_channel = 'TAKEOUT' where id = (select order_id from course where id = ?)", takeout);
        history(takeout, DINNER.plusSeconds(60), 800, 900, null);
        transition(takeout, "READY", "FIRE", DINNER.plusSeconds(60 + 950));
        transition(takeout, "FIRE", "READY", DINNER.plusSeconds(60 + 1200));
    }

    @Test
    void fireToReadyUsesTheLastReadyAfterARecall() {
        seedDay();
        SpeedStats s = report().fireToReady();
        assertThat(s.count()).isEqualTo(3);
        assertThat(s.avgSeconds()).isEqualTo(700);
        assertThat(s.p50Seconds()).isEqualTo(600);
        assertThat(s.p90Seconds()).isEqualTo(1200);
        assertThat(s.late()).isEqualTo(1); // the default late time, 15 minutes
    }

    @Test
    void readyToServedCountsOnlyServedTickets() {
        seedDay();
        SpeedStats s = report().readyToServed();
        assertThat(s.count()).isEqualTo(1);
        assertThat(s.avgSeconds()).isEqualTo(120);
    }

    @Test
    void byDaypartOnTheLocationsClockAndByChannel() {
        seedDay();
        SpeedReport r = report();
        assertThat(key(r.byDaypart(), "LUNCH").count()).isEqualTo(1);
        assertThat(key(r.byDaypart(), "DINNER").count()).isEqualTo(2);
        assertThat(r.byDaypart()).doesNotContainKey("BREAKFAST");
        assertThat(key(r.byChannel(), "DINE_IN").count()).isEqualTo(2);
        assertThat(key(r.byChannel(), "TAKEOUT").count()).isEqualTo(1);
        assertThat(key(r.byChannel(), "TAKEOUT").avgSeconds()).isEqualTo(1200);
    }

    @Test
    void cookTimePerStationFromTheTaskEvents() {
        seedDay();
        List<SpeedReport.StationSpeed> stations = report().stations();
        assertThat(stations).hasSize(1);
        assertThat(stations.get(0).station()).isEqualTo("Grill");
        assertThat(stations.get(0).cook().count()).isEqualTo(3);
        assertThat(stations.get(0).cook().avgSeconds()).isEqualTo(467); // (200 + 400 + 800) / 3
    }

    @Test
    void theLocationsOwnLateTimeIsUsed() {
        seedDay();
        m.exec("insert into kds_alert_policy(location_id, station_id, warn_after_s, late_after_s) values (?, null, 300, 600)", loc);
        assertThat(report().fireToReady().late()).isEqualTo(2);
    }

    // ---- Audit (K10) ----

    @Test
    void aVoidedTicketIsLeftOut() {
        seedDay();
        UUID voided = order(pos, loc, burger);
        history(voided, LUNCH, 100, 200, null);
        m.exec("update orders set status = 'VOID' where id = (select order_id from course where id = ?)", voided);
        assertThat(report().fireToReady().count()).isEqualTo(3);
        assertThat(report().stations().get(0).cook().count()).isEqualTo(3);
    }

    @Test
    void anItemFinishedByExpoOrTheCourseIsNotStationCookTime() {
        seedDay();
        UUID expo = order(pos, loc, burger);
        m.exec("update course set fired_at = ? where id = ?", Timestamp.from(LUNCH), expo);
        transition(expo, "HOLD", "FIRE", LUNCH);
        UUID task = (UUID) d.row("select t.id from kitchen_task t join order_line l on l.id = t.order_line_id where l.course_id = ?",
                expo).values().iterator().next();
        m.exec("insert into kitchen_task_event(task_id, from_state, to_state, at) values (?, 'WAITING', 'COOKING', ?)", task, Timestamp.from(LUNCH));
        m.exec("insert into kitchen_task_event(task_id, from_state, to_state, at) values (?, 'COOKING', 'DONE', ?)",
                task, Timestamp.from(LUNCH.plusSeconds(5000))); // expo bumped the whole course: not by the station
        m.exec("update kitchen_task set state = 'DONE' where id = ?", task);
        transition(expo, "FIRE", "READY", LUNCH.plusSeconds(5000));

        assertThat(report().fireToReady().count()).isEqualTo(4); // the ticket still counts
        assertThat(report().stations().get(0).cook().count()).isEqualTo(3); // the station's time does not
    }

    @Test
    void aStationsOwnLateTimeIsUsedForItsCookTime() {
        seedDay();
        UUID grill = (UUID) d.row("select id from kds_station where location_id = ? and name = 'Grill'", loc).values().iterator().next();
        m.exec("insert into kds_alert_policy(location_id, station_id, warn_after_s, late_after_s) values (?, ?, 200, 400)", loc, grill);
        assertThat(report().stations().get(0).cook().late()).isEqualTo(2); // 400 and 800; 200 is not late
        assertThat(report().fireToReady().late()).isEqualTo(1);           // tickets keep the location's 15 minutes
    }

    @Test
    void openTicketsOtherDaysAndOtherLocationsAreLeftOut() {
        seedDay();
        UUID open = order(pos, loc, burger); // fired, still cooking
        m.exec("update course set fired_at = ?, state = 'FIRE' where id = ?", Timestamp.from(LUNCH), open);
        history(order(pos, loc, burger), DAY.plusSeconds(3 * 86_400), 60, 120, null); // another day

        UUID other = m.location();
        UUID soup = m.menuItem(other, "Soup", 700);
        d.assignStation(soup, d.station(other, "Line"));
        history(order(d.enrolledDevice(other), other, soup), LUNCH, 60, 120, null);

        assertThat(report().fireToReady().count()).isEqualTo(3);
        assertThat(report().stations().get(0).cook().count()).isEqualTo(3);
    }
}
