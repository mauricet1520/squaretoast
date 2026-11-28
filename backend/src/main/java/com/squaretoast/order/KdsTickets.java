package com.squaretoast.order;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** Kitchen tickets: one per fired course, with table, lines, modifiers and each line's station. */
@Component
public class KdsTickets {

    /** Courses the kitchen is working on or has ready; an upper bound keeps one board response small. */
    private static final int MAX_BOARD = 200;

    /** K3: this line's work at one station (WAITING, COOKING or DONE). */
    public record Task(UUID stationId, String station, String state) {}

    public record Line(UUID lineId, String name, int qty, @Nullable String station, List<String> modifiers, List<Task> tasks) {}

    /**
     * {@code state} uses the POS names (HOLD, FIRED, READY, SERVED); the database's PREPPING shows as FIRED.
     * {@code firedAt} is the server time (ISO-8601, UTC) the course first reached the kitchen; holding and firing
     * again keeps it. Null until the course is first fired. {@code stationsDone/Total}: stations with work on this
     * course, and how many have finished all of it (expo's "2 of 3").
     */
    public record Ticket(UUID courseId, UUID orderId, @Nullable String table, int courseNo, String state,
                         @Nullable String firedAt, List<Line> lines, int stationsDone, int stationsTotal) {}

    private record Head(UUID courseId, UUID orderId, @Nullable String table, int courseNo, String state,
                        @Nullable String firedAt) {}

    private static final String HEAD = """
            select c.id, c.order_id, c.course_no, c.state, c.fired_at, t.label
            from course c join orders o on o.id = c.order_id left join dining_table t on t.id = o.table_id
            """;

    private final JdbcClient db;

    KdsTickets(JdbcClient db) {
        this.db = db;
    }

    public Optional<Ticket> ticket(UUID courseId) {
        return db.sql(HEAD + "where c.id = ?")
                .params(courseId)
                .query((rs, n) -> head(rs))
                .optional()
                .map(this::withLines);
    }

    /** Fired and ready courses at {@code location}, in the order they were first fired. */
    public List<Ticket> board(UUID location) {
        return db.sql(HEAD + """
                where o.location_id = ? and o.status <> 'VOID' and c.state in ('FIRE', 'PREPPING', 'READY')
                order by (select min(x.seq) from course_transition x where x.course_id = c.id and x.to_state = 'FIRE')
                         nulls last, c.id
                limit ?""")
                .params(location, MAX_BOARD)
                .query((rs, n) -> head(rs))
                .list().stream().map(this::withLines).toList();
    }

    private static Head head(java.sql.ResultSet rs) throws java.sql.SQLException {
        OffsetDateTime fired = rs.getObject("fired_at", OffsetDateTime.class);
        return new Head(rs.getObject("id", UUID.class), rs.getObject("order_id", UUID.class), rs.getString("label"),
                rs.getInt("course_no"), rs.getString("state"), fired == null ? null : fired.toInstant().toString());
    }

    private Ticket withLines(Head h) {
        Map<UUID, List<String>> modifiers = new LinkedHashMap<>();
        db.sql("""
                select m.order_line_id, m.name_snapshot from order_line_modifier m join order_line l on l.id = m.order_line_id
                where l.course_id = ? order by m.name_snapshot, m.id""")
                .params(h.courseId())
                .query((rs, n) -> modifiers.computeIfAbsent(rs.getObject("order_line_id", UUID.class), k -> new ArrayList<>())
                        .add(rs.getString("name_snapshot")))
                .list();
        Map<UUID, List<Task>> tasks = new LinkedHashMap<>();
        Map<UUID, Boolean> stationDone = new LinkedHashMap<>(); // station -> all of its tasks on this course are DONE
        db.sql("""
                select t.order_line_id, t.station_id, s.name, t.state
                from kitchen_task t join kds_station s on s.id = t.station_id join order_line l on l.id = t.order_line_id
                where l.course_id = ? order by s.sort_no, s.name, s.id""")
                .params(h.courseId())
                .query((rs, n) -> {
                    UUID station = rs.getObject("station_id", UUID.class);
                    String state = rs.getString("state");
                    stationDone.merge(station, "DONE".equals(state), Boolean::logicalAnd);
                    return tasks.computeIfAbsent(rs.getObject("order_line_id", UUID.class), k -> new ArrayList<>())
                            .add(new Task(station, rs.getString("name"), state));
                })
                .list();
        int done = (int) stationDone.values().stream().filter(Boolean::booleanValue).count();
        List<Line> lines = db.sql("""
                select l.id, l.name_snapshot, l.qty, s.name as station
                from order_line l join menu_item m on m.id = l.menu_item_id left join kds_station s on s.id = m.kds_station_id
                where l.course_id = ? order by l.name_snapshot, l.id""")
                .params(h.courseId())
                .query((rs, n) -> {
                    UUID id = rs.getObject("id", UUID.class);
                    return new Line(id, rs.getString("name_snapshot"), rs.getInt("qty"), rs.getString("station"),
                            List.copyOf(modifiers.getOrDefault(id, List.of())), List.copyOf(tasks.getOrDefault(id, List.of())));
                })
                .list();
        return new Ticket(h.courseId(), h.orderId(), h.table(), h.courseNo(), posState(h.state()), h.firedAt(), lines,
                done, stationDone.size());
    }

    static String posState(String dbState) {
        return switch (dbState) {
            case "FIRE", "PREPPING" -> "FIRED";
            default -> dbState;
        };
    }
}
