package com.squaretoast.order;

import com.squaretoast.domain.order.CourseAction;
import com.squaretoast.domain.order.CourseState;
import com.squaretoast.domain.order.CourseStateMachine;
import com.squaretoast.domain.order.IllegalCourseTransitionException;
import com.squaretoast.payment.ClaimReconciler;
import com.squaretoast.realtime.RealtimePublisher;
import com.squaretoast.realtime.Topics;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeSet;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Applies POS orders and course changes. Runs inside the caller's transaction so a rejection rolls back
 * everything, including the inventory taken by {@link OrderCommitService}.
 */
@Service
public class DeviceOrderService {

    /**
     * A line as the device sent it. The device's prices are never used: the line and each option are priced and
     * named from the menu. K4: {@code note} is the cook's note (trimmed; blank means none; at most
     * {@value #MAX_NOTE} characters) and {@code allergens} are seeded allergen codes.
     */
    public record PlacedLine(UUID lineId, UUID courseId, int course, int seat, UUID menuItemId, int quantity,
                             List<UUID> optionIds, @Nullable String note, List<String> allergens) {}

    static final int MAX_NOTE = 140;

    private static final java.util.Set<String> PRIORITIES = java.util.Set.of("NORMAL", "RUSH", "VIP");

    private record MenuLine(long priceCents, String taxCategory, String temp, String name) {}

    private record MenuOption(long deltaCents, String name) {}

    private final JdbcClient db;
    private final OrderCommitService commits;
    private final RealtimePublisher realtime;
    private final KdsTickets tickets;
    private final ClaimReconciler claims;
    private final KitchenTasks kitchen;

    DeviceOrderService(JdbcClient db, OrderCommitService commits, RealtimePublisher realtime, KdsTickets tickets,
                       ClaimReconciler claims, KitchenTasks kitchen) {
        this.kitchen = kitchen;
        this.db = db;
        this.commits = commits;
        this.realtime = realtime;
        this.tickets = tickets;
        this.claims = claims;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void placeOrder(UUID device, UUID location, UUID orderId, @Nullable String tableLabel, List<PlacedLine> lines,
                           @Nullable UUID posCheckId, @Nullable Long placedAtMillis, @Nullable String priority) {
        String kitchenPriority = priority == null ? "NORMAL" : priority;
        if (lines.isEmpty() || !PRIORITIES.contains(kitchenPriority)) {
            throw new OrderRejected("INVALID_MUTATION");
        }
        if (lines.size() > OrderLimits.MAX_LINES || lines.stream().anyMatch(l -> l.quantity() > OrderLimits.MAX_QTY
                || l.optionIds().size() > OrderLimits.MAX_OPTIONS_PER_LINE
                || l.optionIds().stream().distinct().count() != l.optionIds().size() // a repeat would charge twice
                || Objects.requireNonNullElse(kitchenNote(l.note()), "").length() > MAX_NOTE)) {
            throw new OrderRejected("INVALID_LINE");
        }
        Map<Integer, UUID> courses = new LinkedHashMap<>();
        TreeSet<Integer> seats = new TreeSet<>();
        for (PlacedLine l : lines) {
            if (l.quantity() <= 0 || l.seat() < 1 || l.course() < 1) {
                throw new OrderRejected("INVALID_MUTATION");
            }
            UUID prior = courses.putIfAbsent(l.course(), l.courseId());
            if (prior != null && !prior.equals(l.courseId())) {
                throw new OrderRejected("INVALID_MUTATION");
            }
            seats.add(l.seat());
        }
        if (db.sql("select count(*) from orders where id = ?").params(orderId).query(Long.class).single() > 0) {
            throw new OrderRejected("ORDER_EXISTS");
        }
        UUID table = tableLabel == null ? null : db.sql("select id from dining_table where location_id = ? and label = ?")
                .params(location, tableLabel).query(UUID.class).optional().orElse(null);

        // Plan 19.6: tax by the local date of sale. The device's clock is trusted only within the last 72 hours.
        db.sql("""
                insert into orders(id, location_id, table_id, fulfillment_channel, origin_device_id, sold_on, priority)
                select cast(? as uuid), cast(? as uuid), cast(? as uuid), 'DINE_IN', cast(? as uuid), cast(greatest(now() - interval '72 hours',
                           least(now(), coalesce(to_timestamp(cast(? as bigint) / 1000.0), now()))) at time zone l.timezone as date), ?
                from location l where l.id = ?""")
                .params(java.util.Arrays.asList(orderId, location, table, device, placedAtMillis, kitchenPriority, location))
                .update();
        Map<Integer, UUID> seatIds = new LinkedHashMap<>();
        for (int seat : seats) {
            UUID id = UUID.randomUUID();
            seatIds.put(seat, id);
            db.sql("insert into seat(id, order_id, seat_no) values (?, ?, ?)").params(id, orderId, seat).update();
        }
        for (Map.Entry<Integer, UUID> c : courses.entrySet()) {
            db.sql("insert into course(id, order_id, course_no) values (?, ?, ?)").params(c.getValue(), orderId, c.getKey()).update();
        }
        UUID check = posCheckId == null ? UUID.randomUUID() : posCheckId;
        if (posCheckId != null) {
            // The POS's own check id, so an offline claim for it and this check share one balance. It must be new,
            // and an existing claim with this id must belong to this location.
            boolean taken = db.sql("select count(*) from guest_check where id = ?").params(posCheckId).query(Long.class).single() > 0
                    || db.sql("select count(*) from offline_check_claim where check_id = ? and location_id <> ?")
                            .params(posCheckId, location).query(Long.class).single() > 0;
            if (taken) {
                throw new OrderRejected("INVALID_MUTATION");
            }
        }
        // Same per-check lock as claim payments, so a claim stored concurrently is either seen here or sees this check.
        db.sql("select pg_advisory_xact_lock(hashtextextended(cast(? as text), 1))").params("payment:" + check)
                .query((rs, n) -> n).list(); // the key PaymentService.lockTarget uses
        db.sql("insert into guest_check(id, order_id, label) values (?, ?, 'Check 1')").params(check, orderId).update();
        for (PlacedLine l : lines) {
            MenuLine m = db.sql("select price_cents, tax_category, temp, name from menu_item where id = ? and location_id = ?")
                    .params(l.menuItemId(), location)
                    .query((rs, n) -> new MenuLine(rs.getLong("price_cents"), rs.getString("tax_category"),
                            rs.getString("temp"), rs.getString("name")))
                    .optional().orElseThrow(() -> new OrderRejected("ITEM_NOT_AT_LOCATION"));
            db.sql("""
                    insert into order_line(id, order_id, seat_id, course_id, menu_item_id, qty, unit_price_cents,
                                           tax_category, temp, name_snapshot, kitchen_note)
                    values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""")
                    .params(java.util.Arrays.asList(l.lineId(), orderId, Objects.requireNonNull(seatIds.get(l.seat())),
                            l.courseId(), l.menuItemId(), l.quantity(), m.priceCents(), m.taxCategory(), m.temp(), m.name(),
                            kitchenNote(l.note())))
                    .update();
            for (String code : new TreeSet<>(l.allergens())) {
                int known = db.sql("""
                        insert into order_line_allergen(order_line_id, allergen_code)
                        select ?, code from allergen where code = ?""").params(l.lineId(), code).update();
                if (known == 0) {
                    throw new OrderRejected("INVALID_LINE"); // only the seeded allergens; anything else goes in the note
                }
            }
            for (UUID optionId : l.optionIds()) {
                // Only an option in a group linked to this item, at this location; named and priced by the server.
                MenuOption o = db.sql("""
                        select o.price_delta_cents, o.name from modifier_option o
                        join modifier_group g on g.id = o.modifier_group_id
                        join menu_item_modifier_group mg on mg.modifier_group_id = g.id
                        where o.id = ? and mg.menu_item_id = ? and g.location_id = ?""")
                        .params(optionId, l.menuItemId(), location)
                        .query((rs, n) -> new MenuOption(rs.getLong("price_delta_cents"), rs.getString("name")))
                        .optional().orElseThrow(() -> new OrderRejected("INVALID_LINE"));
                db.sql("""
                        insert into order_line_modifier(id, order_line_id, modifier_option_id, price_delta_cents, name_snapshot)
                        values (?, ?, ?, ?, ?)""")
                        .params(UUID.randomUUID(), l.lineId(), optionId, o.deltaCents(), o.name()).update();
            }
            db.sql("insert into check_allocation(check_id, order_line_id, numerator, denominator) values (?, ?, 1, 1)")
                    .params(check, l.lineId()).update();
        }
        claims.checkSynced(check, location); // after the lines: the check's total is known only now (S14-7)
        try {
            commits.commit(orderId); // inventory is taken here, at commit, not at kitchen print
        } catch (CommitException.Conflict e) {
            throw new OrderRejected(e.conflict);
        } catch (CommitException.Rejected e) {
            throw new OrderRejected(e.error);
        } catch (CommitException.NotFound e) {
            throw new OrderRejected("INVALID_MUTATION");
        }
    }

    /**
     * Applies {@code action} to the course's current server state. {@code expectedFrom} is the state the device
     * saw; if the server has moved on, the device's view is stale and nothing changes.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void transitionCourse(UUID device, UUID location, UUID orderId, UUID courseId, CourseAction action,
                                 CourseState expectedFrom) {
        record Row(UUID order, UUID location, String state) {}
        Row row = db.sql("""
                select c.order_id, o.location_id, c.state from course c join orders o on o.id = c.order_id
                where c.id = ? for update of c""")
                .params(courseId)
                .query((rs, n) -> new Row(rs.getObject("order_id", UUID.class), rs.getObject("location_id", UUID.class),
                        rs.getString("state")))
                .optional().orElseThrow(() -> new OrderRejected("INVALID_MUTATION"));
        if (!row.location().equals(location)) {
            throw new OrderRejected("FORBIDDEN_LOCATION");
        }
        if (!row.order().equals(orderId)) {
            throw new OrderRejected("INVALID_MUTATION");
        }
        CourseState current = fromDb(row.state());
        if (current != expectedFrom) {
            throw new OrderRejected("STALE_STATE");
        }
        CourseState next;
        try {
            next = CourseStateMachine.next(current, action);
        } catch (IllegalCourseTransitionException e) {
            throw new OrderRejected("ILLEGAL_TRANSITION");
        }
        // fired_at is the first fire only: holding and firing again must not restart the kitchen's timer.
        db.sql("""
                update course set state = ?, version = version + 1,
                       fired_at = case when ? = 'FIRE' then coalesce(fired_at, now()) else fired_at end
                where id = ?""").params(toDb(next), toDb(next), courseId).update();
        db.sql("insert into course_transition(course_id, from_state, to_state, actor_id) values (?, ?, ?, ?)")
                .params(courseId, row.state(), toDb(next), device).update();
        moveTasks(courseId, current, next, device);
        // Every transition, from the KDS or a POS sync, reaches kitchen screens with the whole ticket.
        realtime.publish(location, Topics.COURSE, () -> tickets.ticket(courseId).orElseThrow());
    }

    /** K3: the course drives its stations. Fire starts them, hold pauses them, an expo bump finishes them all. */
    private void moveTasks(UUID courseId, CourseState from, CourseState to, UUID device) {
        switch (to) {
            // K8: a fresh fire starts only what is due now; KitchenRelease starts the rest on time. A recall restarts all.
            case FIRED -> {
                if (from == CourseState.READY) {
                    kitchen.move(courseId, "DONE", "COOKING", device);
                } else {
                    kitchen.fire(courseId, device);
                }
            }
            case HOLD -> kitchen.move(courseId, "COOKING", "WAITING", device);
            case READY -> kitchen.move(courseId, null, List.of("WAITING", "COOKING"), "DONE", device);
            case SERVED -> { } // already done
        }
    }

    /**
     * K3: one station bumps (or recalls) its part of a course. The last station to finish makes the course READY;
     * a recall on a READY course sends it back to the line. Holds the course row lock throughout, so two stations
     * bumping at once still make it READY exactly once. Reasons: NOT_FOUND (course or station not at this
     * location), NOTHING_TO_MOVE (no task of that station in the needed state).
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void stationTask(UUID device, UUID location, UUID courseId, UUID stationId, boolean bump) {
        String state = db.sql("""
                select c.state from course c join orders o on o.id = c.order_id
                where c.id = ? and o.location_id = ? for update of c""")
                .params(courseId, location).query(String.class).optional()
                .orElseThrow(() -> new OrderRejected("NOT_FOUND"));
        boolean stationHere = db.sql("select count(*) from kds_station where id = ? and location_id = ?")
                .params(stationId, location).query(Long.class).single() > 0;
        if (!stationHere) {
            throw new OrderRejected("NOT_FOUND");
        }
        CourseState current = fromDb(state);
        if (current != CourseState.FIRED && current != CourseState.READY) {
            throw new OrderRejected("NOTHING_TO_MOVE"); // held or served: the course, not a station, decides
        }
        int moved = bump
                ? kitchen.move(courseId, stationId, List.of("COOKING"), "DONE", device)
                : kitchen.move(courseId, stationId, List.of("DONE"), "COOKING", device);
        if (moved == 0) {
            throw new OrderRejected("NOTHING_TO_MOVE");
        }
        if (bump && current == CourseState.FIRED && kitchen.open(courseId) == 0) {
            setCourse(courseId, state, "READY", device, "ALL_STATIONS_DONE");
        } else if (!bump && current == CourseState.READY) {
            setCourse(courseId, state, toDb(CourseState.FIRED), device, "STATION_RECALL");
        }
        realtime.publish(location, Topics.COURSE, () -> tickets.ticket(courseId).orElseThrow());
    }

    private void setCourse(UUID courseId, String from, String to, UUID device, String reason) {
        db.sql("update course set state = ?, version = version + 1 where id = ?").params(to, courseId).update();
        db.sql("insert into course_transition(course_id, from_state, to_state, actor_id, reason) values (?, ?, ?, ?, ?)")
                .params(courseId, from, to, device, reason).update();
    }

    private static @Nullable String kitchenNote(@Nullable String note) {
        if (note == null) {
            return null;
        }
        String s = note.strip();
        return s.isEmpty() ? null : s;
    }

    /** The database keeps the KDS-only PREPPING state; to the POS it is still fired. */
    private static CourseState fromDb(String state) {
        return switch (state) {
            case "HOLD" -> CourseState.HOLD;
            case "FIRE", "PREPPING" -> CourseState.FIRED;
            case "READY" -> CourseState.READY;
            case "SERVED" -> CourseState.SERVED;
            default -> throw new IllegalStateException("unknown course state " + Objects.toString(state));
        };
    }

    private static String toDb(CourseState state) {
        return state == CourseState.FIRED ? "FIRE" : state.name();
    }
}
