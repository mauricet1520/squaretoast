package com.squaretoast.kds;

import static com.squaretoast.testsupport.DeviceFixture.body;
import static org.assertj.core.api.Assertions.assertThat;

import com.squaretoast.testsupport.DeviceFixture;
import com.squaretoast.testsupport.DeviceFixture.Device;
import com.squaretoast.testsupport.DeviceFixture.Line;
import com.squaretoast.testsupport.MenuFixture;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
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

/** K3 (docs/plans/kds-ops.md §10.3): stations, expo and station bump. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
class KitchenTaskIT {

    @Container @ServiceConnection
    static final PostgreSQLContainer PG = new PostgreSQLContainer("postgres:17-alpine");

    @Autowired DataSource dataSource;
    @LocalServerPort int port;

    DeviceFixture d;
    MenuFixture m;
    UUID loc;
    UUID burger;
    UUID fries;
    UUID grill;
    UUID pass;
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
        fries = m.menuItem(loc, "Fries", 500); // no station: expo only
        grill = d.station(loc, "Grill");
        pass = d.station(loc, "Pass");
        d.assignStation(burger, grill); // the old single-station column still routes
        d.route(burger, pass);          // and an item can go to a second station
        d.table(loc, "T4");
        pos = d.enrolledDevice(loc);
        kds = d.enrolledDevice(loc);
        order = UUID.randomUUID();
        mains = UUID.randomUUID();
        sides = UUID.randomUUID();
        HttpResponse<String> r = d.sync(pos.token(), List.of(d.orderPlaced(UUID.randomUUID(), order, loc,
                Map.of(1, mains, 2, sides), List.of(new Line(burger, 1, 1, 2, 1500), new Line(fries, 1, 2, 1, 500)))));
        assertThat(DeviceFixture.results(r).values()).allMatch(v -> v.get(0).equals("APPLIED"));
    }

    private List<String> taskStates(UUID course) {
        return d.row("""
                select string_agg(s.name || ':' || t.state, ',' order by s.name) from kitchen_task t
                join kds_station s on s.id = t.station_id join order_line l on l.id = t.order_line_id where l.course_id = ?""", course)
                .values().stream().map(v -> v == null ? "" : (String) v).toList();
    }

    private long count(String sql, Object... params) {
        return d.count(sql, params);
    }

    @Test
    void commitMakesOneWaitingTaskPerLineAndRoutedStationAndNoneForUnroutedLines() {
        assertThat(taskStates(mains)).containsExactly("Grill:WAITING,Pass:WAITING");
        assertThat(count("select count(*) from kitchen_task t join order_line l on l.id = t.order_line_id where l.course_id = ?", sides))
                .isZero();
    }

    @Test
    void firingStartsTheTasksAndHoldingPausesThem() {
        d.transition(kds.token(), mains, "FIRE", "HOLD");
        assertThat(taskStates(mains)).containsExactly("Grill:COOKING,Pass:COOKING");
        d.transition(kds.token(), mains, "UNFIRE", "FIRED");
        assertThat(taskStates(mains)).containsExactly("Grill:WAITING,Pass:WAITING");
        assertThat(count("select count(*) from kitchen_task_event e join kitchen_task t on t.id = e.task_id "
                + "join order_line l on l.id = t.order_line_id where l.course_id = ?", mains)).isEqualTo(4);
    }

    @Test
    void theCourseIsReadyWhenTheLastStationBumps() {
        d.transition(kds.token(), mains, "FIRE", "HOLD");

        HttpResponse<String> first = d.stationBump(kds.token(), mains, grill);
        assertThat(first.statusCode()).isEqualTo(200);
        JsonNode t = body(first);
        assertThat(t.get("state").asString()).isEqualTo("FIRED");
        assertThat(t.get("stationsDone").asInt()).isEqualTo(1);
        assertThat(t.get("stationsTotal").asInt()).isEqualTo(2);
        JsonNode tasks = t.get("lines").get(0).get("tasks");
        assertThat(tasks).hasSize(2);
        assertThat(tasks.get(0).get("station").asString()).isEqualTo("Grill");
        assertThat(tasks.get(0).get("stationId").asString()).isEqualTo(grill.toString());
        assertThat(tasks.get(0).get("state").asString()).isEqualTo("DONE");
        assertThat(tasks.get(1).get("state").asString()).isEqualTo("COOKING");

        JsonNode last = body(d.stationBump(kds.token(), mains, pass));
        assertThat(last.get("state").asString()).isEqualTo("READY");
        assertThat(last.get("stationsDone").asInt()).isEqualTo(2);
        assertThat(count("select count(*) from course_transition where course_id = ? and to_state = 'READY'", mains)).isEqualTo(1);
    }

    @Test
    void twoStationsBumpingAtOnceMakeTheCourseReadyExactlyOnce() throws Exception {
        d.transition(kds.token(), mains, "FIRE", "HOLD");
        CountDownLatch go = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            List<Future<Integer>> results = new ArrayList<>();
            for (UUID station : List.of(grill, pass)) {
                results.add(pool.submit(() -> {
                    go.await();
                    return d.stationBump(kds.token(), mains, station).statusCode();
                }));
            }
            go.countDown();
            for (Future<Integer> f : results) {
                assertThat(f.get()).isEqualTo(200);
            }
        } finally {
            pool.shutdownNow();
        }
        assertThat(count("select count(*) from course_transition where course_id = ? and to_state = 'READY'", mains)).isEqualTo(1);
        assertThat(taskStates(mains)).containsExactly("Grill:DONE,Pass:DONE");
    }

    @Test
    void aStationRecallSendsAReadyCourseBackToTheLine() {
        d.transition(kds.token(), mains, "FIRE", "HOLD");
        d.stationBump(kds.token(), mains, grill);
        d.stationBump(kds.token(), mains, pass);

        JsonNode back = body(d.stationRecall(kds.token(), mains, grill));
        assertThat(back.get("state").asString()).isEqualTo("FIRED");
        assertThat(taskStates(mains)).containsExactly("Grill:COOKING,Pass:DONE");
    }

    @Test
    void anExpoBumpFinishesEveryStation() {
        d.transition(kds.token(), mains, "FIRE", "HOLD");
        assertThat(d.transition(kds.token(), mains, "BUMP", "FIRED").statusCode()).isEqualTo(200);
        assertThat(taskStates(mains)).containsExactly("Grill:DONE,Pass:DONE");
    }

    @Test
    void bumpingWithNothingCookingIsAConflict() {
        assertThat(d.stationBump(kds.token(), mains, grill).statusCode()).isEqualTo(409); // still held
        d.transition(kds.token(), mains, "FIRE", "HOLD");
        d.stationBump(kds.token(), mains, grill);
        assertThat(d.stationBump(kds.token(), mains, grill).statusCode()).isEqualTo(409); // already done
        assertThat(d.stationRecall(kds.token(), mains, pass).statusCode()).isEqualTo(409); // nothing done to recall
    }

    @Test
    void aStationOfAnotherLocationNeverGetsWorkFromThisKitchen() {
        UUID foreign = d.station(m.location(), "Grill");
        d.route(burger, foreign); // a bad routing row, e.g. from a menu copied between locations
        UUID order2 = UUID.randomUUID();
        UUID mains2 = UUID.randomUUID();
        HttpResponse<String> r = d.sync(pos.token(), List.of(d.orderPlaced(UUID.randomUUID(), order2, loc,
                Map.of(1, mains2), List.of(new Line(burger, 1, 1, 1, 1500)))));
        assertThat(DeviceFixture.results(r).values()).allMatch(v -> v.get(0).equals("APPLIED"));
        assertThat(count("select count(*) from kitchen_task where station_id = ?", foreign)).isZero();
        assertThat(taskStates(mains2)).containsExactly("Grill:WAITING,Pass:WAITING");
    }

    @Test
    void aRecallOnAServedCourseIsRefusedAndChangesNothing() {
        d.transition(kds.token(), mains, "FIRE", "HOLD");
        d.stationBump(kds.token(), mains, grill);
        d.stationBump(kds.token(), mains, pass);
        assertThat(d.transition(kds.token(), mains, "SERVE", "READY").statusCode()).isEqualTo(200);

        assertThat(d.stationRecall(kds.token(), mains, grill).statusCode()).isEqualTo(409);
        assertThat(taskStates(mains)).containsExactly("Grill:DONE,Pass:DONE");
    }

    @Test
    void anotherLocationCannotBumpAndStationsMustBelongToTheLocation() {
        d.transition(kds.token(), mains, "FIRE", "HOLD");
        UUID other = m.location();
        Device stranger = d.enrolledDevice(other);
        UUID foreignStation = d.station(other, "Grill");
        assertThat(d.stationBump(stranger.token(), mains, grill).statusCode()).isEqualTo(404);
        assertThat(d.stationBump(kds.token(), mains, foreignStation).statusCode()).isEqualTo(404);
        assertThat(d.stationBump(null, mains, grill).statusCode()).isEqualTo(401);
        assertThat(taskStates(mains)).containsExactly("Grill:COOKING,Pass:COOKING");
    }
}
