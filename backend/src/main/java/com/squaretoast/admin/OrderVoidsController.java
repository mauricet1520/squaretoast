package com.squaretoast.admin;

import com.squaretoast.device.DevicePrincipal;
import com.squaretoast.menu.AvailabilityEvents;
import com.squaretoast.menu.MenuRepository;
import com.squaretoast.order.KdsTickets;
import com.squaretoast.realtime.RealtimePublisher;
import com.squaretoast.realtime.Topics;
import java.net.URI;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/**
 * Slice B13: the signed-in POS user voids some of a line, or the whole order, before any payment. A line counts as sent
 * once its course was ever fired. Voiding a sent line needs VOID at the store (the user, or a named approver by PIN)
 * and an answer to "was it made?". What was not made goes back to stock from the snapshot taken at commit. Void rows
 * never change; a line's live quantity is its qty less its voids. When nothing live is left, the order and its checks
 * become VOID.
 */
@RestController
class OrderVoidsController {

    static final int MAX_REASON = 200;

    record LineVoidRequest(@Nullable Integer qty, @Nullable String reason, @Nullable Boolean wasMade,
                           @Nullable UUID approverId, @Nullable String approverPin) {}

    record OrderVoidRequest(@Nullable String reason, @Nullable List<UUID> made, @Nullable UUID approverId,
                            @Nullable String approverPin) {}

    record Voided(UUID id) {}

    /** A line as it stands now: live = ordered less voided; cents is one unit's price with modifiers. */
    private record LiveLine(UUID id, @Nullable UUID course, int live, long unitCents) {}

    private final JdbcClient db;
    private final StaffSessions sessions;
    private final AuditLog audit;
    private final OrderGuard guard;
    private final MenuRepository menus;
    private final RealtimePublisher realtime;
    private final KdsTickets tickets;

    OrderVoidsController(JdbcClient db, StaffSessions sessions, AuditLog audit, OrderGuard guard, MenuRepository menus,
                         RealtimePublisher realtime, KdsTickets tickets) {
        this.db = db;
        this.sessions = sessions;
        this.audit = audit;
        this.guard = guard;
        this.menus = menus;
        this.realtime = realtime;
        this.tickets = tickets;
    }

    @PostMapping(path = "/device/orders/{orderId}/lines/{lineId}/void", version = "1")
    @Transactional
    ResponseEntity<?> voidLine(@RequestAttribute(DevicePrincipal.ATTRIBUTE) DevicePrincipal device, @PathVariable UUID orderId,
                               @PathVariable UUID lineId,
                               @RequestHeader(name = StaffSessionController.HEADER, required = false) @Nullable String token,
                               @RequestBody LineVoidRequest body) {
        StaffSessions.Live staff = sessions.live(device, token);
        if (staff == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        }
        OrderGuard.Order order = guard.lockOrder(orderId, device.locationId());
        LiveLine line = live(orderId).stream().filter(l -> l.id().equals(lineId)).findFirst().orElse(null);
        if (line == null && db.sql("select count(*) from order_line where id = ? and order_id = ?").params(lineId, orderId)
                .query(Long.class).single() == 0) {
            throw AdminDenied.notFound();
        }
        Integer qty = body.qty();
        String reason = CatalogItemsController.text(body.reason(), MAX_REASON);
        if (qty == null || qty < 1) {
            throw AdminDenied.badRequest();
        }
        requireOpen(order);
        guard.requireNoPayment(orderId);
        if (line == null || qty > line.live()) {
            throw AdminDenied.conflict();
        }

        boolean sent = sent(line);
        UUID approvedBy = null;
        boolean made = false;
        if (sent) {
            boolean own = guard.holds(staff.appUserId(), order.merchant(), device.locationId(), Permission.VOID);
            if (!own && (body.approverId() == null || body.approverPin() == null)) {
                return ResponseEntity.status(HttpStatus.FORBIDDEN).body(new OrderGuard.Problem("APPROVAL_REQUIRED"));
            }
            Boolean answer = body.wasMade();
            if (answer == null) {
                throw AdminDenied.badRequest(); // was it made? decides the restock
            }
            made = answer;
            if (own) {
                approvedBy = staff.employeeId();
            } else {
                ResponseEntity<?> refused = guard.approve(device, order.merchant(), staff.employeeId(), body.approverId(),
                        body.approverPin(), Permission.VOID);
                if (refused != null) {
                    return refused;
                }
                approvedBy = body.approverId();
            }
        } else if (Boolean.TRUE.equals(body.wasMade())) {
            throw AdminDenied.badRequest(); // nothing is made before the kitchen sees it
        }

        java.util.SortedMap<UUID, Long> restock = new java.util.TreeMap<>();
        UUID id = save(device, order, line, qty, reason, made, staff.employeeId(), approvedBy, restock, Map.of());
        after(device, order, restock, sent && line.course() != null ? Set.of(line.course()) : Set.of());
        return ResponseEntity.created(URI.create("/api/v1/device/orders/" + orderId + "/lines/" + lineId + "/voids/" + id))
                .body(new Voided(id));
    }

    record OfflineRequest(@Nullable UUID clientId, @Nullable UUID employeeId, @Nullable Integer qty, @Nullable String reason,
                          java.time.@Nullable Instant voidedAt) {}

    /**
     * B13c: a void the POS made offline, before the kitchen send, sent later on the device token alone. Only for someone
     * signed in on this POS at {@code voidedAt}. Once the server has seen the course fire (it may have synced first),
     * the void is refused with 409 and the POS asks for a manager. Replays of the same {@code clientId} give the same
     * answer; other content under that id is 409. 404 while the order has not synced.
     */
    @PostMapping(path = "/device/orders/{orderId}/lines/{lineId}/void/offline", version = "1")
    @Transactional
    ResponseEntity<Voided> offline(@RequestAttribute(DevicePrincipal.ATTRIBUTE) DevicePrincipal device, @PathVariable UUID orderId,
                                   @PathVariable UUID lineId, @RequestBody OfflineRequest body) {
        UUID client = body.clientId();
        UUID person = body.employeeId();
        Integer qty = body.qty();
        java.time.Instant at = body.voidedAt();
        if (client == null || person == null || qty == null || qty < 1 || at == null) {
            throw AdminDenied.badRequest();
        }
        String reason = CatalogItemsController.text(body.reason(), MAX_REASON);
        OrderGuard.Order order = guard.lockOrder(orderId, device.locationId());
        String hash = java.util.HexFormat.of().formatHex(StaffSessions.sha256(String.join("|", "VOID", orderId.toString(),
                lineId.toString(), person.toString(), qty.toString(), reason, at.toString())));
        record Prior(String hash, UUID id) {}
        Prior prior = db.sql("select hash, order_line_void_id from offline_order_line_void where device_id = ? and client_id = ?")
                .params(device.deviceId(), client).query((rs, n) -> new Prior(rs.getString(1), rs.getObject(2, UUID.class)))
                .optional().orElse(null);
        if (prior != null) {
            if (!prior.hash().equals(hash)) {
                throw AdminDenied.conflict();
            }
            return ResponseEntity.created(URI.create("/api/v1/device/orders/" + orderId + "/lines/" + lineId + "/voids/" + prior.id()))
                    .body(new Voided(prior.id()));
        }
        if (db.sql("select count(*) from order_line where id = ? and order_id = ?").params(lineId, orderId)
                .query(Long.class).single() == 0) {
            throw AdminDenied.notFound();
        }
        boolean hadSession = db.sql("""
                select count(*) from staff_session s
                where s.employee_id = ? and s.device_id = ? and s.location_id = ?
                  and ? between s.created_at - interval '5 minutes' and least(s.revoked_at, s.expires_at) + interval '5 minutes'""")
                .params(person, device.deviceId(), device.locationId(), java.sql.Timestamp.from(at)).query(Long.class).single() > 0;
        if (!hadSession) {
            throw AdminDenied.conflict(); // final: the outbox drops it
        }
        requireOpen(order);
        guard.requireNoPayment(orderId);
        LiveLine line = live(orderId).stream().filter(l -> l.id().equals(lineId)).findFirst().orElse(null);
        if (line == null || qty > line.live() || sent(line)) {
            throw AdminDenied.conflict(); // a sent line needs a manager's PIN, which cannot be checked offline
        }
        java.util.SortedMap<UUID, Long> restock = new java.util.TreeMap<>();
        UUID id = save(device, order, line, qty, reason, false, person, null, restock, Map.of("clientId", client, "voidedAt", at));
        db.sql("insert into offline_order_line_void(device_id, client_id, hash, order_line_void_id) values (?, ?, ?, ?)")
                .params(device.deviceId(), client, hash, id).update();
        after(device, order, restock, Set.of());
        return ResponseEntity.created(URI.create("/api/v1/device/orders/" + orderId + "/lines/" + lineId + "/voids/" + id))
                .body(new Voided(id));
    }

    /**
     * Voids every live line. {@code made} names the sent lines that were made; it is required when any line was sent,
     * and may list only sent lines.
     */
    @PostMapping(path = "/device/orders/{orderId}/void", version = "1")
    @Transactional
    ResponseEntity<?> voidOrder(@RequestAttribute(DevicePrincipal.ATTRIBUTE) DevicePrincipal device, @PathVariable UUID orderId,
                                @RequestHeader(name = StaffSessionController.HEADER, required = false) @Nullable String token,
                                @RequestBody OrderVoidRequest body) {
        StaffSessions.Live staff = sessions.live(device, token);
        if (staff == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        }
        OrderGuard.Order order = guard.lockOrder(orderId, device.locationId());
        String reason = CatalogItemsController.text(body.reason(), MAX_REASON);
        requireOpen(order);
        guard.requireNoPayment(orderId);

        List<LiveLine> lines = live(orderId);
        Set<UUID> sentLines = new HashSet<>();
        Set<UUID> sentCourses = new TreeSet<>();
        for (LiveLine l : lines) {
            if (sent(l)) {
                sentLines.add(l.id());
                sentCourses.add(java.util.Objects.requireNonNull(l.course()));
            }
        }
        UUID approvedBy = null;
        Set<UUID> made = new HashSet<>();
        if (!sentLines.isEmpty()) {
            boolean own = guard.holds(staff.appUserId(), order.merchant(), device.locationId(), Permission.VOID);
            if (!own && (body.approverId() == null || body.approverPin() == null)) {
                return ResponseEntity.status(HttpStatus.FORBIDDEN).body(new OrderGuard.Problem("APPROVAL_REQUIRED"));
            }
            List<UUID> said = body.made();
            if (said == null || said.contains(null) || !sentLines.containsAll(said)) {
                throw AdminDenied.badRequest();
            }
            made.addAll(said);
            if (own) {
                approvedBy = staff.employeeId();
            } else {
                ResponseEntity<?> refused = guard.approve(device, order.merchant(), staff.employeeId(), body.approverId(),
                        body.approverPin(), Permission.VOID);
                if (refused != null) {
                    return refused;
                }
                approvedBy = body.approverId();
            }
        } else if (!java.util.Objects.requireNonNullElse(body.made(), List.of()).isEmpty()) {
            throw AdminDenied.badRequest();
        }

        java.util.SortedMap<UUID, Long> restock = new java.util.TreeMap<>();
        for (LiveLine l : lines) {
            boolean sent = sentLines.contains(l.id());
            save(device, order, l, l.live(), reason, made.contains(l.id()), staff.employeeId(), sent ? approvedBy : null, restock, Map.of());
        }
        Map<String, Object> after = new LinkedHashMap<>();
        after.put("reason", reason);
        after.put("lines", lines.size());
        after.put("approvedBy", approvedBy);
        audit.record(new AuditLog.Entry(order.merchant(), device.locationId(), AuditLog.Actor.employee(staff.employeeId()), null,
                "ORDER_VOIDED", "orders", order.id(), null, after));
        after(device, order, restock, sentCourses);
        return ResponseEntity.noContent().build();
    }

    // ------------------------------------------------------------------ shared

    /** A void of an order already VOID or CLOSED is 409. */
    private static void requireOpen(OrderGuard.Order order) {
        if (!order.status().equals("OPEN") && !order.status().equals("COMMITTED")) {
            throw AdminDenied.conflict();
        }
    }

    /** Lines with something live left, in id order. */
    private List<LiveLine> live(UUID orderId) {
        return db.sql("""
                select l.id, l.course_id,
                       l.qty - coalesce((select sum(v.qty) from order_line_void v where v.line_id = l.id), 0) as live,
                       l.unit_price_cents + coalesce((select sum(m.price_delta_cents) from order_line_modifier m
                                                      where m.order_line_id = l.id), 0) as unit
                from order_line l where l.order_id = ? order by l.id""")
                .params(orderId)
                .query((rs, n) -> new LiveLine(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getInt(3), rs.getLong(4)))
                .list().stream().filter(l -> l.live() > 0).toList();
    }

    /**
     * Sent means the course was ever fired, even if it was un-fired since. The course row is locked first, so a fire
     * racing this void waits for it.
     */
    private boolean sent(LiveLine line) {
        UUID course = line.course();
        if (course == null) {
            return false;
        }
        db.sql("select id from course where id = ? for update").params(course).query(UUID.class).list();
        return db.sql("select count(*) from course_transition where course_id = ? and to_state = 'FIRE'")
                .params(course).query(Long.class).single() > 0;
    }

    /**
     * Stores one void row, adds what was not made to {@code restock} (committed orders only; applied once, in ascending
     * inventory id, by {@link #after}), audits it; returns the row's id.
     */
    private UUID save(DevicePrincipal device, OrderGuard.Order order, LiveLine line, int qty, String reason, boolean made,
                      UUID voidedBy, @Nullable UUID approvedBy, java.util.SortedMap<UUID, Long> restock, Map<String, Object> extra) {
        UUID id = UUID.randomUUID();
        db.sql("""
                insert into order_line_void(id, order_id, line_id, qty, reason, was_made, voided_by, approved_by)
                values (?, ?, ?, ?, ?, ?, ?, ?)""")
                .params(java.util.Arrays.asList(id, order.id(), line.id(), qty, reason, made, voidedBy, approvedBy)).update();
        if (!made && order.status().equals("COMMITTED")) {
            // only stock the commit took comes back, from its snapshot
            db.sql("select inventory_item_id, qty_per_unit from order_line_consumption where line_id = ?").params(line.id())
                    .query((rs, n) -> restock.merge(rs.getObject(1, UUID.class), Math.multiplyExact(rs.getLong(2), (long) qty), Math::addExact))
                    .list();
        }
        Map<String, Object> after = new LinkedHashMap<>();
        after.put("orderId", order.id());
        after.put("lineId", line.id());
        after.put("qty", qty);
        after.put("cents", Math.multiplyExact(line.unitCents(), (long) qty));
        after.put("reason", reason);
        after.put("wasMade", made);
        after.put("approvedBy", approvedBy);
        after.putAll(extra);
        audit.record(new AuditLog.Entry(order.merchant(), device.locationId(), AuditLog.Actor.employee(voidedBy), null,
                "LINE_VOIDED", "order_line_void", id, null, after));
        return id;
    }

    /** When no line has anything live left, the order and its checks are VOID (a payment start then refuses them). */
    private void markVoidIfEmpty(UUID orderId) {
        if (!live(orderId).isEmpty()) {
            return;
        }
        db.sql("update orders set status = 'VOID', version = version + 1 where id = ?").params(orderId).update();
        db.sql("update guest_check set status = 'VOID' where order_id = ? and status = 'OPEN'").params(orderId).update();
    }

    /**
     * Restocks in ascending inventory id, as a commit takes stock, so two of them never wait on each other; then
     * broadcasts the stock (lifting any 86) and the changed kitchen tickets (an emptied ticket goes out empty).
     */
    private void after(DevicePrincipal device, OrderGuard.Order order, java.util.SortedMap<UUID, Long> restock, Set<UUID> courses) {
        markVoidIfEmpty(order.id());
        UUID location = device.locationId();
        Set<UUID> restocked = new TreeSet<>();
        for (Map.Entry<UUID, Long> r : restock.entrySet()) {
            int updated = db.sql("""
                    update inventory_item set on_hand = on_hand + ?, version = version + 1
                    where id = ? and location_id = ? and tracked""")
                    .params(r.getValue(), r.getKey(), location).update();
            if (updated > 0) {
                restocked.add(r.getKey());
            }
        }
        if (!restocked.isEmpty()) {
            Set<UUID> changed = Set.copyOf(restocked);
            realtime.publish(location, AvailabilityEvents.TOPIC,
                    () -> AvailabilityEvents.payload(menus.load(location).orElseThrow(), changed));
        }
        for (UUID course : new ArrayList<>(courses)) {
            realtime.publish(location, Topics.COURSE, () -> tickets.ticket(course).orElseThrow());
        }
    }
}
