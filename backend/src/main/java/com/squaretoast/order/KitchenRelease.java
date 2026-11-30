package com.squaretoast.order;

import com.squaretoast.realtime.RealtimePublisher;
import com.squaretoast.realtime.Topics;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * K8: starts kitchen tasks whose prep-time start has come. Runs every second; each course is released in its own
 * transaction under the course row lock, the same lock a transition or station bump takes, and a course another
 * worker holds is skipped and picked up on the next tick. Only fired courses release: a held course waits.
 */
@Component
public class KitchenRelease {

    private record Due(UUID course, UUID location) {}

    private final JdbcClient db;
    private final KitchenTasks kitchen;
    private final KdsTickets tickets;
    private final RealtimePublisher realtime;
    private final TransactionTemplate tx;

    KitchenRelease(JdbcClient db, KitchenTasks kitchen, KdsTickets tickets, RealtimePublisher realtime,
                   PlatformTransactionManager txm) {
        this.db = db;
        this.kitchen = kitchen;
        this.tickets = tickets;
        this.realtime = realtime;
        this.tx = new TransactionTemplate(txm);
    }

    @Scheduled(fixedDelay = 1000, initialDelay = 1000)
    void tick() {
        releaseDue(Instant.now());
    }

    /** Starts every task due by {@code at} on a fired course; returns how many courses changed. */
    public int releaseDue(Instant at) {
        OffsetDateTime when = OffsetDateTime.ofInstant(at, ZoneOffset.UTC);
        List<Due> due = db.sql("""
                select distinct l.course_id, o.location_id
                from kitchen_task t join order_line l on l.id = t.order_line_id
                join course c on c.id = l.course_id join orders o on o.id = c.order_id
                where t.state = 'WAITING' and t.fire_at <= ? and c.state in ('FIRE', 'PREPPING')""")
                .params(when)
                .query((rs, n) -> new Due(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class)))
                .list();
        int changed = 0;
        for (Due d : due) {
            Boolean released = tx.execute(s -> {
                String state = db.sql("select state from course where id = ? for update skip locked")
                        .params(d.course()).query(String.class).optional().orElse(null);
                boolean fired = "FIRE".equals(state) || "PREPPING".equals(state); // PREPPING shows as FIRED
                if (!fired || kitchen.start(d.course(), at, null) == 0) {
                    return false;
                }
                realtime.publish(d.location(), Topics.COURSE, () -> tickets.ticket(d.course()).orElseThrow());
                return true;
            });
            if (Boolean.TRUE.equals(released)) {
                changed++;
            }
        }
        return changed;
    }
}
