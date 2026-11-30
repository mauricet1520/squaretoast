package com.squaretoast.order;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** Kitchen tickets: one per fired course, with table, lines, modifiers and each line's station. */
@Component
public class KdsTickets {

    /** Courses the kitchen is working on or has ready; an upper bound keeps one board response small. */
    private static final int MAX_BOARD = 200;

    /**
     * K3: this line's work at one station (WAITING, COOKING or DONE). K8: {@code startsAt} (ISO-8601, UTC) is when a
     * WAITING task starts by prep time once its course is fired; null for other states or before the first fire.
     */
    public record Task(UUID stationId, String station, String state, @Nullable String startsAt) {}

    /** K4: one of the seeded allergens. */
    public record Allergen(String code, String label) {}

    /** K4: a chosen modifier and how the kitchen screen marks it: NONE, BOLD, RED or BLUE. */
    public record Option(String name, String highlight) {}

    /** {@code modifiers} (names only) stays for older screens; {@code options} carries the highlight too. */
    public record Line(UUID lineId, String name, int qty, @Nullable String station, List<String> modifiers, List<Task> tasks,
                       @Nullable String note, List<Allergen> allergens, List<Option> options) {}

    /**
     * {@code state} uses the POS names (HOLD, FIRED, READY, SERVED); the database's PREPPING shows as FIRED.
     * {@code firedAt} is the server time (ISO-8601, UTC) the course first reached the kitchen; holding and firing
     * again keeps it. Null until the course is first fired. {@code stationsDone/Total}: stations with work on this
     * course, and how many have finished all of it (expo's "2 of 3"). {@code priority} is NORMAL, RUSH or VIP;
     * {@code allergens} is every line's, so a station screen sees the table's allergies on lines it does not cook.
     */
    public record Ticket(UUID courseId, UUID orderId, @Nullable String table, int courseNo, String state,
                         @Nullable String firedAt, List<Line> lines, int stationsDone, int stationsTotal,
                         String priority, List<Allergen> allergens) {}

    private record Head(UUID courseId, UUID orderId, @Nullable String table, int courseNo, String state,
                        @Nullable String firedAt, String priority) {}

    private static final String HEAD = """
            select c.id, c.order_id, c.course_no, c.state, c.fired_at, t.label, o.priority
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
        List<Head> heads = db.sql(HEAD + """
                where o.location_id = ? and o.status <> 'VOID' and c.state in ('FIRE', 'PREPPING', 'READY')
                order by (select min(x.seq) from course_transition x where x.course_id = c.id and x.to_state = 'FIRE')
                         nulls last, c.id
                limit ?""")
                .params(location, MAX_BOARD)
                .query((rs, n) -> head(rs))
                .list();
        return withLines(heads);
    }

    /**
     * K5b: held courses at {@code location}, for the all-day count of what is coming. Only open, accepted orders: a
     * guest order waiting for staff is not kitchen work yet, and a closed check's leftover hold is not coming.
     * Oldest order first, then course number.
     */
    public List<Ticket> held(UUID location) {
        List<Head> heads = db.sql(HEAD + """
                where o.location_id = ? and o.status = 'COMMITTED' and c.state = 'HOLD'
                order by o.committed_at nulls last, o.id, c.course_no, c.id
                limit ?""")
                .params(location, MAX_BOARD)
                .query((rs, n) -> head(rs))
                .list();
        return withLines(heads);
    }

    /** K5b: every course of one order as tickets, in 5 queries, so a new order's courses reach kitchen screens. */
    public List<Ticket> forOrder(UUID orderId) {
        return withLines(db.sql(HEAD + "where c.order_id = ? order by c.course_no, c.id")
                .params(orderId)
                .query((rs, n) -> head(rs))
                .list());
    }

    private static Head head(java.sql.ResultSet rs) throws java.sql.SQLException {
        OffsetDateTime fired = rs.getObject("fired_at", OffsetDateTime.class);
        return new Head(rs.getObject("id", UUID.class), rs.getObject("order_id", UUID.class), rs.getString("label"),
                rs.getInt("course_no"), rs.getString("state"), fired == null ? null : fired.toInstant().toString(),
                rs.getString("priority"));
    }

    private Ticket withLines(Head h) {
        return withLines(List.of(h)).get(0);
    }

    /**
     * Builds every ticket with one query each for options, allergens, tasks and lines, whatever the number of
     * courses, so a 200-ticket board costs 5 queries, not 801. Rows are grouped by line or course in Java.
     */
    private List<Ticket> withLines(List<Head> heads) {
        if (heads.isEmpty()) {
            return List.of();
        }
        String[] courses = heads.stream().map(h -> h.courseId().toString()).toArray(String[]::new);
        Map<UUID, List<Option>> options = new HashMap<>();
        db.sql("""
                select m.order_line_id, m.name_snapshot, coalesce(o.kds_highlight, 'NONE') as kds_highlight
                from order_line_modifier m join order_line l on l.id = m.order_line_id
                left join modifier_option o on o.id = m.modifier_option_id
                where l.course_id = any(?::uuid[]) order by m.name_snapshot, m.id""")
                .params((Object) courses)
                .query((rs, n) -> options.computeIfAbsent(rs.getObject("order_line_id", UUID.class), k -> new ArrayList<>())
                        .add(new Option(rs.getString("name_snapshot"), rs.getString("kds_highlight"))))
                .list();
        Map<UUID, List<Allergen>> allergens = new HashMap<>();
        Map<UUID, SortedMap<String, Allergen>> courseAllergens = new HashMap<>();
        db.sql("""
                select l.course_id, x.order_line_id, a.code, a.label
                from order_line_allergen x join allergen a on a.code = x.allergen_code
                join order_line l on l.id = x.order_line_id where l.course_id = any(?::uuid[]) order by a.code""")
                .params((Object) courses)
                .query((rs, n) -> {
                    Allergen a = new Allergen(rs.getString("code"), rs.getString("label"));
                    courseAllergens.computeIfAbsent(rs.getObject("course_id", UUID.class), k -> new TreeMap<>()).put(a.code(), a);
                    return allergens.computeIfAbsent(rs.getObject("order_line_id", UUID.class), k -> new ArrayList<>()).add(a);
                })
                .list();
        Map<UUID, List<Task>> tasks = new HashMap<>();
        // course -> station -> all of that station's tasks on the course are DONE
        Map<UUID, Map<UUID, Boolean>> stationDone = new HashMap<>();
        db.sql("""
                select l.course_id, t.order_line_id, t.station_id, s.name, t.state, t.fire_at
                from kitchen_task t join kds_station s on s.id = t.station_id join order_line l on l.id = t.order_line_id
                where l.course_id = any(?::uuid[]) order by s.sort_no, s.name, s.id""")
                .params((Object) courses)
                .query((rs, n) -> {
                    UUID station = rs.getObject("station_id", UUID.class);
                    String state = rs.getString("state");
                    OffsetDateTime fireAt = rs.getObject("fire_at", OffsetDateTime.class);
                    String startsAt = "WAITING".equals(state) && fireAt != null ? fireAt.toInstant().toString() : null;
                    stationDone.computeIfAbsent(rs.getObject("course_id", UUID.class), k -> new LinkedHashMap<>())
                            .merge(station, "DONE".equals(state), Boolean::logicalAnd);
                    return tasks.computeIfAbsent(rs.getObject("order_line_id", UUID.class), k -> new ArrayList<>())
                            .add(new Task(station, rs.getString("name"), state, startsAt));
                })
                .list();
        Map<UUID, List<Line>> lines = new HashMap<>();
        db.sql("""
                select l.course_id, l.id, l.name_snapshot, l.qty, s.name as station, l.kitchen_note
                from order_line l join menu_item m on m.id = l.menu_item_id left join kds_station s on s.id = m.kds_station_id
                where l.course_id = any(?::uuid[]) order by l.name_snapshot, l.id""")
                .params((Object) courses)
                .query((rs, n) -> {
                    UUID id = rs.getObject("id", UUID.class);
                    List<Option> opts = List.copyOf(options.getOrDefault(id, List.of()));
                    return lines.computeIfAbsent(rs.getObject("course_id", UUID.class), k -> new ArrayList<>())
                            .add(new Line(id, rs.getString("name_snapshot"), rs.getInt("qty"), rs.getString("station"),
                                    opts.stream().map(Option::name).toList(), List.copyOf(tasks.getOrDefault(id, List.of())),
                                    rs.getString("kitchen_note"), List.copyOf(allergens.getOrDefault(id, List.of())), opts));
                })
                .list();
        List<Ticket> out = new ArrayList<>(heads.size());
        for (Head h : heads) {
            Map<UUID, Boolean> done = stationDone.getOrDefault(h.courseId(), Map.of());
            SortedMap<String, Allergen> all = courseAllergens.getOrDefault(h.courseId(), new TreeMap<>());
            out.add(new Ticket(h.courseId(), h.orderId(), h.table(), h.courseNo(), posState(h.state()), h.firedAt(),
                    List.copyOf(lines.getOrDefault(h.courseId(), List.of())),
                    (int) done.values().stream().filter(Boolean::booleanValue).count(), done.size(), h.priority(),
                    List.copyOf(all.values())));
        }
        return out;
    }

    static String posState(String dbState) {
        return switch (dbState) {
            case "FIRE", "PREPPING" -> "FIRED";
            default -> dbState;
        };
    }
}
