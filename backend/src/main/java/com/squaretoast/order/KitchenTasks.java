package com.squaretoast.order;

import java.util.Arrays;
import java.util.Collection;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * K3: kitchen work, one task per (order line, station). Callers hold the course row lock, so two stations
 * changing the same course run one after the other. Every state change appends a {@code kitchen_task_event}.
 */
@Component
class KitchenTasks {

    private final JdbcClient db;

    KitchenTasks(JdbcClient db) {
        this.db = db;
    }

    /**
     * At order commit: a WAITING task for each line at each station its item goes to (the routing table, plus the
     * older single {@code menu_item.kds_station_id}). A line with no station gets none and shows on expo only.
     * Only stations at the order's own location get work, whatever a routing row says.
     */
    void create(UUID orderId) {
        db.sql("""
                insert into kitchen_task (id, order_line_id, station_id)
                select gen_random_uuid(), r.line_id, r.station_id from (
                    select l.id as line_id, m.kds_station_id as station_id
                    from order_line l join menu_item m on m.id = l.menu_item_id
                    where l.order_id = ? and m.kds_station_id is not null
                    union
                    select l.id, s.station_id
                    from order_line l join menu_item_station s on s.menu_item_id = l.menu_item_id
                    where l.order_id = ?) r
                join kds_station ks on ks.id = r.station_id
                join orders o on o.id = ? and o.location_id = ks.location_id
                on conflict (order_line_id, station_id) do nothing""")
                .params(orderId, orderId, orderId).update();
    }

    /** Moves the course's tasks now in one of {@code from} (at one station, or all) to {@code to}; returns how many. */
    int move(UUID courseId, @Nullable UUID station, Collection<String> from, String to, @Nullable UUID device) {
        return db.sql("""
                with moved as (
                    update kitchen_task k set state = :to, version = k.version + 1
                    from kitchen_task t join order_line l on l.id = t.order_line_id
                    where k.id = t.id and l.course_id = :course and t.state in (:from)
                      and (cast(:station as uuid) is null or t.station_id = cast(:station as uuid))
                    returning k.id, t.state as from_state)
                insert into kitchen_task_event (task_id, from_state, to_state, device_id)
                select id, from_state, :to, cast(:device as uuid) from moved""")
                .param("to", to).param("course", courseId).param("from", from)
                .param("station", station).param("device", device)
                .update();
    }

    int move(UUID courseId, String from, String to, @Nullable UUID device) {
        return move(courseId, null, Arrays.asList(from), to, device);
    }

    /** Tasks of the course not yet DONE. */
    long open(UUID courseId) {
        return db.sql("""
                select count(*) from kitchen_task t join order_line l on l.id = t.order_line_id
                where l.course_id = ? and t.state <> 'DONE'""")
                .params(courseId).query(Long.class).single();
    }
}
