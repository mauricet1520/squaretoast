package com.squaretoast.kds;

import com.squaretoast.domain.kitchen.Daypart;
import com.squaretoast.domain.kitchen.SpeedStats;
import com.squaretoast.kds.SpeedReport.StationSpeed;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * K10: speed of service from the kitchen's own append-only history ({@code course_transition},
 * {@code kitchen_task_event}). Tickets are counted by when they first fired, in {@code [from, to)}.
 * <ul>
 *   <li>fire to ready: first fire to the last READY (a recall and re-bump counts the full time); tickets not yet
 *       ready are left out;</li>
 *   <li>ready to served: that last READY before the first SERVED, to that SERVED;</li>
 *   <li>late: at or past the location's late time (K1 policy, 15 minutes by default), as on the screen.</li>
 * </ul>
 * Not an HTTP endpoint yet: the back-office report needs a manager login (admin auth, B9). Offline hub events join
 * this history once the hub syncs them (K2b).
 */
@Component
public class SpeedOfService {

    private record Ticket(long fireToReady, LocalTime localFire, String channel) {}

    private final JdbcClient db;

    SpeedOfService(JdbcClient db) {
        this.db = db;
    }

    public SpeedReport report(UUID location, Instant from, Instant to) {
        Timestamp f = Timestamp.from(from);
        Timestamp t = Timestamp.from(to);
        long late = db.sql("select late_after_s from kds_alert_policy where location_id = ? and station_id is null")
                .params(location).query(Long.class).optional().orElse((long) KdsController.DEFAULT_LATE_S);

        List<Ticket> tickets = db.sql("""
                select floor(extract(epoch from r.ready_at - c.fired_at))::bigint as secs,
                       (c.fired_at at time zone l.timezone)::time as local_fire, o.fulfillment_channel
                from course c join orders o on o.id = c.order_id join location l on l.id = o.location_id
                join lateral (select max(x.at) as ready_at from course_transition x
                              where x.course_id = c.id and x.to_state = 'READY') r on true
                where o.location_id = ? and o.status <> 'VOID' and c.fired_at >= ? and c.fired_at < ?
                  and c.state in ('READY', 'SERVED') and r.ready_at is not null""")
                .params(location, f, t)
                .query((rs, n) -> new Ticket(Math.max(0, rs.getLong("secs")), rs.getObject("local_fire", LocalTime.class),
                        rs.getString("fulfillment_channel")))
                .list();

        List<Long> served = db.sql("""
                select floor(extract(epoch from s.served_at - r.ready_at))::bigint
                from course c join orders o on o.id = c.order_id
                join lateral (select min(x.at) as served_at from course_transition x
                              where x.course_id = c.id and x.to_state = 'SERVED') s on true
                join lateral (select max(x.at) as ready_at from course_transition x
                              where x.course_id = c.id and x.to_state = 'READY' and x.at <= s.served_at) r on true
                where o.location_id = ? and o.status <> 'VOID' and c.fired_at >= ? and c.fired_at < ?
                  and s.served_at is not null and r.ready_at is not null""")
                .params(location, f, t)
                .query((rs, n) -> Math.max(0L, rs.getLong(1)))
                .list();

        Map<String, List<Long>> cook = new TreeMap<>();
        // Only work the station finished itself: the task's last DONE must be a station bump, not expo or the course.
        db.sql("""
                select s.name, floor(extract(epoch from dn.at - ck.at))::bigint
                from kitchen_task k join kds_station s on s.id = k.station_id join order_line l on l.id = k.order_line_id
                join course c on c.id = l.course_id join orders o on o.id = c.order_id
                join lateral (select min(e.at) as at from kitchen_task_event e
                              where e.task_id = k.id and e.to_state = 'COOKING') ck on true
                join lateral (select e.at, e.by_station from kitchen_task_event e
                              where e.task_id = k.id and e.to_state = 'DONE' order by e.at desc, e.seq desc limit 1) dn on true
                where o.location_id = ? and o.status <> 'VOID' and c.fired_at >= ? and c.fired_at < ?
                  and k.state = 'DONE' and dn.by_station and ck.at is not null""")
                .params(location, f, t)
                .query((rs, n) -> cook.computeIfAbsent(rs.getString(1), k -> new ArrayList<>()).add(Math.max(0L, rs.getLong(2))))
                .list();

        Map<Daypart, List<Long>> dayparts = new EnumMap<>(Daypart.class);
        Map<String, List<Long>> channels = new TreeMap<>();
        for (Ticket k : tickets) {
            dayparts.computeIfAbsent(Daypart.of(k.localFire()), x -> new ArrayList<>()).add(k.fireToReady());
            channels.computeIfAbsent(k.channel(), x -> new ArrayList<>()).add(k.fireToReady());
        }
        Map<String, SpeedStats> byDaypart = new LinkedHashMap<>();
        dayparts.forEach((p, v) -> byDaypart.put(p.name(), SpeedStats.of(v, late)));
        Map<String, SpeedStats> byChannel = new LinkedHashMap<>();
        channels.forEach((c, v) -> byChannel.put(c, SpeedStats.of(v, late)));
        // Each station's own late time (K1), as its screen uses; the location's otherwise.
        Map<String, Long> stationLate = new TreeMap<>();
        db.sql("""
                select s.name, p.late_after_s from kds_alert_policy p join kds_station s on s.id = p.station_id
                where p.location_id = ? and s.location_id = p.location_id""")
                .params(location)
                .query((rs, n) -> {
                    stationLate.put(rs.getString(1), rs.getLong(2));
                    return n;
                })
                .list();
        List<StationSpeed> stations = cook.entrySet().stream()
                .map(e -> new StationSpeed(e.getKey(), SpeedStats.of(e.getValue(), stationLate.getOrDefault(e.getKey(), late))))
                .toList();

        return new SpeedReport(SpeedStats.of(tickets.stream().map(Ticket::fireToReady).toList(), late),
                SpeedStats.of(served, late), byDaypart, byChannel, stations);
    }
}
