package com.squaretoast.kds;

import com.squaretoast.domain.kitchen.KitchenLoad;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * K9: a location's kitchen load from the database. Open work is every line on a fired course with a station task not
 * yet done, counted by quantity once however many stations it goes to. Held courses are not load yet.
 */
@Component
class KitchenLoadService {

    /** The wire shape: {@code delayUntil} as ISO-8601 UTC, null when the kitchen has room now. */
    record LoadView(int openItems, int openOrders, int quoteMinutes, boolean acceptNow, @Nullable String delayUntil) {
        static LoadView of(KitchenLoad l) {
            Instant until = l.delayUntil();
            return new LoadView(l.openItems(), l.openOrders(), l.quoteMinutes(), l.acceptNow(), until == null ? null : until.toString());
        }
    }

    private record Capacity(@Nullable Integer items, @Nullable Integer orders, int baseQuote) {}

    private static final Capacity NONE = new Capacity(null, null, 15);

    private final JdbcClient db;

    KitchenLoadService(JdbcClient db) {
        this.db = db;
    }

    KitchenLoad load(UUID location) {
        int[] open = db.sql("""
                select coalesce(sum(x.qty), 0), count(distinct x.order_id) from (
                    select distinct l.id, l.qty, l.order_id
                    from kitchen_task t join order_line l on l.id = t.order_line_id
                    join course c on c.id = l.course_id join orders o on o.id = l.order_id
                    where o.location_id = ? and o.status <> 'VOID' and c.state in ('FIRE', 'PREPPING') and t.state <> 'DONE') x""")
                .params(location)
                .query((rs, n) -> new int[] {rs.getInt(1), rs.getInt(2)})
                .single();
        Capacity cap = db.sql("select items_per_15m, orders_per_15m, base_quote_min from kitchen_capacity where location_id = ?")
                .params(location)
                .query((rs, n) -> new Capacity(rs.getObject(1, Integer.class), rs.getObject(2, Integer.class), rs.getInt(3)))
                .optional().orElse(NONE);
        return KitchenLoad.of(open[0], open[1], cap.items(), cap.orders(), cap.baseQuote(), Instant.now());
    }

    /** Locations with fired work still open: the ones whose load can be anything but idle. */
    List<UUID> busyLocations() {
        return db.sql("""
                select distinct o.location_id
                from kitchen_task t join order_line l on l.id = t.order_line_id
                join course c on c.id = l.course_id join orders o on o.id = l.order_id
                where o.status <> 'VOID' and c.state in ('FIRE', 'PREPPING') and t.state <> 'DONE'""")
                .query(UUID.class).list();
    }
}
