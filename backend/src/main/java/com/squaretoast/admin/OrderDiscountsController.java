package com.squaretoast.admin;

import com.squaretoast.device.DevicePrincipal;
import com.squaretoast.domain.discount.DiscountSchedule;
import java.net.URI;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/**
 * Slice B12b: the signed-in POS user applies a discount rule to an order, or removes one. A rule that needs approval,
 * and every comp, needs someone holding DISCOUNT_APPLY_MANAGER at the store: the user themself, or a named approver
 * who types their own PIN now. Five wrong PINs for one approver in 15 minutes lock that person's approvals for 15
 * minutes. The value is frozen when applied. Once the order has a payment that is not FAILED or CANCELED, or an
 * offline claim, its discounts no longer change (that is a refund, B13). Each change is audited with who and who
 * approved.
 */
@RestController
class OrderDiscountsController {

    static final int MAX_REASON = 200;
    private static final int LOCK_AFTER = 5;
    private static final long LOCK_SECONDS = 15 * 60;
    private static final Pattern PIN = Pattern.compile("[0-9]{6}");

    record ApplyRequest(@Nullable UUID discountId, @Nullable UUID lineId, @Nullable Long value, @Nullable String reason,
                        @Nullable UUID approverId, @Nullable String approverPin) {}

    record Applied(UUID id) {}

    record Problem(String error) {}

    private record Order(UUID id, UUID merchant, ZoneId zone, Instant openedAt) {}

    record OfflineRequest(@Nullable UUID clientId, @Nullable UUID employeeId, @Nullable UUID discountId, @Nullable UUID lineId,
                          @Nullable Long value, @Nullable String reason, @Nullable Instant appliedAt) {}

    private record Prepared(Rule rule, @Nullable UUID line, boolean percent, long value, @Nullable String reason) {}

    private record Rule(UUID id, ScopeKind ownerKind, UUID ownerId, String name, String kind, @Nullable Long pctPpm,
                        @Nullable Long amountCents, @Nullable Long maxPctPpm, @Nullable Long maxAmountCents,
                        @Nullable String currency, String appliesTo, boolean comp, boolean needsApproval,
                        @Nullable Integer days, @Nullable LocalTime start, @Nullable LocalTime end, boolean archived) {}

    private final JdbcClient db;
    private final StaffSessions sessions;
    private final Pins pins;
    private final AdminAccess access;
    private final AuditLog audit;
    private final com.squaretoast.payment.PaymentService payments;

    OrderDiscountsController(JdbcClient db, StaffSessions sessions, Pins pins, AdminAccess access, AuditLog audit,
                             com.squaretoast.payment.PaymentService payments) {
        this.db = db;
        this.sessions = sessions;
        this.pins = pins;
        this.access = access;
        this.audit = audit;
        this.payments = payments;
    }

    @PostMapping(path = "/device/orders/{orderId}/discounts", version = "1")
    @Transactional
    ResponseEntity<?> apply(@RequestAttribute(DevicePrincipal.ATTRIBUTE) DevicePrincipal device, @PathVariable UUID orderId,
                            @RequestHeader(name = StaffSessionController.HEADER, required = false) @Nullable String token,
                            @RequestBody ApplyRequest body) {
        StaffSessions.Live staff = sessions.live(device, token);
        if (staff == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        }
        UUID discountId = body.discountId();
        if (discountId == null) {
            throw AdminDenied.badRequest();
        }
        Order order = lockOrder(orderId, device.locationId());
        Prepared p = prepare(device, order, discountId, body.lineId(), body.value(), body.reason(), Instant.now());
        Rule rule = p.rule();

        UUID approvedBy = null;
        if (rule.needsApproval() || rule.comp()) {
            if (access.posPermissions(staff.appUserId(), order.merchant(), device.locationId())
                    .contains(Permission.DISCOUNT_APPLY_MANAGER)) {
                approvedBy = staff.employeeId();
            } else {
                ResponseEntity<?> refused = approve(device, order.merchant(), staff.employeeId(), body);
                if (refused != null) {
                    return refused;
                }
                approvedBy = body.approverId();
            }
        }
        UUID id = save(device, order, p, staff.employeeId(), approvedBy);
        return ResponseEntity.created(URI.create("/api/v1/device/orders/" + orderId + "/discounts/" + id)).body(new Applied(id));
    }

    /**
     * B12c: a discount the POS applied while offline, sent later on the device token alone. Only a rule that needs no
     * approval (and is not a comp); only for someone signed in on this POS at {@code appliedAt}. The schedule is judged
     * at {@code appliedAt} when it lies between the order's opening and now, else at server time. Replays of the same
     * {@code clientId} give the same answer; other content under that id is 409. 404 while the order has not synced.
     */
    @PostMapping(path = "/device/orders/{orderId}/discounts/offline", version = "1")
    @Transactional
    ResponseEntity<Applied> offline(@RequestAttribute(DevicePrincipal.ATTRIBUTE) DevicePrincipal device,
                                    @PathVariable UUID orderId, @RequestBody OfflineRequest body) {
        UUID client = body.clientId();
        UUID person = body.employeeId();
        UUID discountId = body.discountId();
        Instant at = body.appliedAt();
        if (client == null || person == null || discountId == null || at == null) {
            throw AdminDenied.badRequest();
        }
        Order order = lockOrder(orderId, device.locationId());
        String hash = java.util.HexFormat.of().formatHex(StaffSessions.sha256(String.join("|", "DISCOUNT", orderId.toString(),
                person.toString(), discountId.toString(), String.valueOf(body.lineId()), String.valueOf(body.value()),
                String.valueOf(body.reason()), at.toString())));
        record Prior(String hash, UUID discount) {}
        Prior prior = db.sql("select hash, order_discount_id from offline_order_discount where device_id = ? and client_id = ?")
                .params(device.deviceId(), client).query((rs, n) -> new Prior(rs.getString(1), rs.getObject(2, UUID.class)))
                .optional().orElse(null);
        if (prior != null) {
            if (!prior.hash().equals(hash)) {
                throw AdminDenied.conflict();
            }
            return ResponseEntity.created(URI.create("/api/v1/device/orders/" + orderId + "/discounts/" + prior.discount()))
                    .body(new Applied(prior.discount()));
        }
        boolean hadSession = db.sql("""
                select count(*) from staff_session s
                where s.employee_id = ? and s.device_id = ? and s.location_id = ?
                  and ? between s.created_at - interval '5 minutes' and least(s.revoked_at, s.expires_at) + interval '5 minutes'""")
                .params(person, device.deviceId(), device.locationId(), java.sql.Timestamp.from(at)).query(Long.class).single() > 0;
        if (!hadSession) {
            throw AdminDenied.conflict(); // final: the outbox drops it
        }
        // the device's clock is believed only between the order's opening and now
        Instant now = Instant.now();
        Instant judged = at.isBefore(order.openedAt()) || at.isAfter(now) ? now : at;
        Prepared p = prepare(device, order, discountId, body.lineId(), body.value(), body.reason(), judged);
        if (p.rule().needsApproval() || p.rule().comp()) {
            throw AdminDenied.conflict(); // a PIN cannot be checked offline
        }
        UUID id = save(device, order, p, person, null);
        db.sql("insert into offline_order_discount(device_id, client_id, hash, order_discount_id) values (?, ?, ?, ?)")
                .params(device.deviceId(), client, hash, id).update();
        return ResponseEntity.created(URI.create("/api/v1/device/orders/" + orderId + "/discounts/" + id)).body(new Applied(id));
    }

    /** The checks shared by online and offline: the rule, its schedule at {@code at}, the line, the value, no payment. */
    private Prepared prepare(DevicePrincipal device, Order order, UUID discountId, @Nullable UUID line, @Nullable Long typed,
                             @Nullable String rawReason, Instant at) {
        UUID orderId = order.id();
        Rule rule = db.sql(SELECT + " where id = ? and merchant_id = ?").params(discountId, order.merchant())
                .query(OrderDiscountsController::rule).optional()
                .filter(r -> covers(r, device.locationId()))
                .orElseThrow(AdminDenied::notFound);
        if (rule.archived() || !open(rule, order.zone(), at)) {
            throw AdminDenied.conflict();
        }
        String currency = db.sql("select currency from location where id = ?").params(device.locationId()).query(String.class).single();
        if (rule.currency() != null && !currency.equals(rule.currency())) {
            throw AdminDenied.conflict();
        }

        if (rule.appliesTo().equals("ITEM") != (line != null)) {
            throw AdminDenied.badRequest();
        }
        if (line != null) {
            UUID menuItem = db.sql("select menu_item_id from order_line where id = ? and order_id = ?").params(line, orderId)
                    .query(UUID.class).optional().orElseThrow(AdminDenied::notFound);
            if (!itemCovered(rule.id(), menuItem, device.locationId())) {
                throw AdminDenied.conflict();
            }
        }

        // the frozen value: the rule's own, or the value typed for an open rule, within its cap
        boolean percent = rule.kind().equals("PCT") || rule.kind().equals("OPEN_PCT");
        long value;
        if (rule.kind().startsWith("OPEN_")) {
            if (typed == null) {
                throw AdminDenied.badRequest();
            }
            Long cap = percent ? rule.maxPctPpm() : rule.maxAmountCents();
            if (typed < 1 || cap == null || typed > cap) {
                throw AdminDenied.unprocessable();
            }
            value = typed;
        } else {
            if (typed != null) {
                throw AdminDenied.badRequest();
            }
            Long fixed = percent ? rule.pctPpm() : rule.amountCents();
            value = fixed == null ? 0 : fixed;
        }
        String reason = rawReason == null ? null : CatalogItemsController.text(rawReason, MAX_REASON);
        if (rule.comp() && reason == null) {
            throw AdminDenied.badRequest();
        }
        requireNoPayment(orderId);
        return new Prepared(rule, line, percent, value, reason);
    }

    /** Stores the frozen discount and audits it; returns its id. */
    private UUID save(DevicePrincipal device, Order order, Prepared p, UUID appliedBy, @Nullable UUID approvedBy) {
        UUID id = UUID.randomUUID();
        Rule rule = p.rule();
        db.sql("""
                insert into order_discount(id, order_id, line_id, discount_id, name_snapshot, kind, pct_ppm, amount_cents,
                                           comp, reason, applied_by, approved_by)
                values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""")
                .params(Arrays.asList(id, order.id(), p.line(), rule.id(), rule.name(), p.percent() ? "PCT" : "AMOUNT",
                        p.percent() ? p.value() : null, p.percent() ? null : p.value(), rule.comp(), p.reason(), appliedBy,
                        approvedBy))
                .update();
        Map<String, Object> after = new LinkedHashMap<>();
        after.put("orderId", order.id());
        after.put("lineId", p.line());
        after.put("discountId", rule.id());
        after.put("name", rule.name());
        after.put(p.percent() ? "pctPpm" : "amountCents", p.value());
        after.put("comp", rule.comp());
        after.put("reason", p.reason());
        after.put("approvedBy", approvedBy);
        audit.record(new AuditLog.Entry(order.merchant(), device.locationId(), AuditLog.Actor.employee(appliedBy), null,
                "DISCOUNT_APPLIED", "order_discount", id, null, after));
        return id;
    }

    @DeleteMapping(path = "/device/orders/{orderId}/discounts/{id}", version = "1")
    @Transactional
    ResponseEntity<Void> remove(@RequestAttribute(DevicePrincipal.ATTRIBUTE) DevicePrincipal device, @PathVariable UUID orderId,
                                @PathVariable UUID id,
                                @RequestHeader(name = StaffSessionController.HEADER, required = false) @Nullable String token) {
        StaffSessions.Live staff = sessions.live(device, token);
        if (staff == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        }
        Order order = lockOrder(orderId, device.locationId());
        record Row(UUID appliedBy, boolean removed) {}
        Row row = db.sql("select applied_by, removed_at is not null from order_discount where id = ? and order_id = ?")
                .params(id, orderId).query((rs, n) -> new Row(rs.getObject(1, UUID.class), rs.getBoolean(2))).optional()
                .orElseThrow(AdminDenied::notFound);
        if (row.removed()) {
            return ResponseEntity.noContent().build();
        }
        requireNoPayment(orderId);
        if (!row.appliedBy().equals(staff.employeeId()) && !access.posPermissions(staff.appUserId(), order.merchant(),
                device.locationId()).contains(Permission.DISCOUNT_APPLY_MANAGER)) {
            throw AdminDenied.forbidden();
        }
        db.sql("update order_discount set removed_at = clock_timestamp(), removed_by = ? where id = ?")
                .params(staff.employeeId(), id).update();
        audit.record(new AuditLog.Entry(order.merchant(), device.locationId(), AuditLog.Actor.employee(staff.employeeId()), null,
                "DISCOUNT_REMOVED", "order_discount", id, null, Map.of("orderId", orderId)));
        return ResponseEntity.noContent().build();
    }

    // ------------------------------------------------------------------ approval

    /**
     * Checks the named approver's PIN and rights; null when approved, else the refusal to send. Refusals are returned,
     * not thrown, so the attempt is kept.
     */
    private @Nullable ResponseEntity<?> approve(DevicePrincipal device, UUID merchant, UUID applier, ApplyRequest body) {
        UUID approver = body.approverId();
        String pin = body.approverPin();
        if (approver == null || pin == null) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(new Problem("APPROVAL_REQUIRED"));
        }
        if (approver.equals(applier)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(new Problem("APPROVER_NOT_ALLOWED"));
        }
        // one attempt per approver at a time, so parallel guesses cannot all slip in under the lock
        record Person(@Nullable UUID appUser) {}
        Person person = db.sql("""
                select e.app_user_id from employee e
                where e.id = ? and e.merchant_id = ? and e.archived_at is null
                  and exists (select 1 from employee_job a where a.employee_id = e.id and a.location_id = ? and a.ended_at is null)
                for update of e""")
                .params(approver, merchant, device.locationId())
                .query((rs, n) -> new Person(rs.getObject(1, UUID.class))).optional().orElse(null);
        if (person == null) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(new Problem("APPROVER_NOT_ALLOWED"));
        }
        db.sql("delete from staff_approval_attempt where employee_id = ? and at < now() - interval '30 days'").params(approver).update();
        long retry = lockedFor(approver);
        if (retry > 0) {
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS).header("Retry-After", Long.toString(retry)).build();
        }
        // the stored HMAC is compared in the database, as at sign-in; a malformed PIN is simply wrong
        boolean ok = PIN.matcher(pin).matches() && db.sql("select count(*) from employee where id = ? and pin_hmac = ?")
                .params(approver, pins.hmac(merchant, pin)).query(Long.class).single() > 0;
        db.sql("insert into staff_approval_attempt(employee_id, device_id, ok) values (?, ?, ?)")
                .params(approver, device.deviceId(), ok).update();
        if (!ok) {
            if (lockedFor(approver) > 0) {
                audit.record(new AuditLog.Entry(merchant, device.locationId(), AuditLog.Actor.device(device.deviceId()), null,
                        "STAFF_APPROVAL_LOCKED", "employee", approver, null, null));
            }
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(new Problem("APPROVER_PIN_WRONG"));
        }
        if (!access.posPermissions(person.appUser(), merchant, device.locationId()).contains(Permission.DISCOUNT_APPLY_MANAGER)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(new Problem("APPROVER_NOT_ALLOWED"));
        }
        return null;
    }

    /** Seconds left on the approver's lock: 5 wrong PINs within 15 minutes since their last right one. */
    private long lockedFor(UUID approver) {
        java.util.List<Instant> wrong = db.sql("""
                select at from staff_approval_attempt
                where employee_id = ? and not ok and at > now() - interval '15 minutes'
                  and at > coalesce((select max(at) from staff_approval_attempt where employee_id = ? and ok), '-infinity')
                order by at desc""")
                .params(approver, approver).query((rs, n) -> rs.getTimestamp(1).toInstant()).list();
        if (wrong.size() < LOCK_AFTER) {
            return 0;
        }
        Instant until = wrong.get(0).plusSeconds(LOCK_SECONDS);
        return Math.max(1, until.getEpochSecond() - Instant.now().getEpochSecond());
    }

    // ------------------------------------------------------------------ checks

    /**
     * Locks the order, then its checks (the row a payment start locks), so a discount and a payment never interleave.
     * 404 for an order at another store.
     */
    private Order lockOrder(UUID orderId, UUID store) {
        Order order = db.sql("""
                select o.id, l.merchant_id, l.timezone, o.opened_at from orders o join location l on l.id = o.location_id
                where o.id = ? and o.location_id = ? for update of o""")
                .params(orderId, store)
                .query((rs, n) -> new Order(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), ZoneId.of(rs.getString(3)),
                        rs.getTimestamp(4).toInstant()))
                .optional().orElseThrow(AdminDenied::notFound);
        // the same locks, in the same order, as a payment start or an offline claim on each check: advisory, then the row
        for (UUID check : db.sql("select id from guest_check where order_id = ? order by id").params(orderId).query(UUID.class).list()) {
            payments.lockTarget(check);
        }
        db.sql("select id from guest_check where order_id = ? order by id for update").params(orderId).query(UUID.class).list();
        return order;
    }

    /** 409 once money has moved on the order: a payment not FAILED or CANCELED, or an offline claim. */
    private void requireNoPayment(UUID orderId) {
        long paid = db.sql("""
                select count(*) from payment p join guest_check g on g.id = coalesce(p.check_id, p.claim_check_id)
                where g.order_id = ? and p.status not in ('FAILED', 'CANCELED')""").params(orderId).query(Long.class).single();
        long claimed = db.sql("""
                select count(*) from offline_check_claim c join guest_check g on g.id = c.check_id where g.order_id = ?""")
                .params(orderId).query(Long.class).single();
        if (paid + claimed > 0) {
            throw AdminDenied.conflict();
        }
    }

    private boolean covers(Rule r, UUID store) {
        return switch (r.ownerKind()) {
            case MERCHANT -> true; // the rule was already found inside the store's business
            case GROUP -> access.groupsOf(store).contains(r.ownerId());
            case LOCATION -> r.ownerId().equals(store);
        };
    }

    private static boolean open(Rule r, ZoneId zone, Instant at) {
        Integer days = r.days();
        LocalTime start = r.start();
        LocalTime end = r.end();
        if (days == null || start == null || end == null) {
            return true;
        }
        Set<DayOfWeek> on = EnumSet.noneOf(DayOfWeek.class);
        for (DayOfWeek d : DayOfWeek.values()) {
            if ((days & (1 << (d.getValue() - 1))) != 0) {
                on.add(d);
            }
        }
        return new DiscountSchedule(on, start, end).isOpen(at, zone);
    }

    /** An item rule listing no items covers every item; otherwise the line's item must be one published from them. */
    private boolean itemCovered(UUID rule, UUID menuItem, UUID store) {
        long listed = db.sql("select count(*) from discount_item where discount_id = ?").params(rule).query(Long.class).single();
        return listed == 0 || db.sql("""
                select count(*) from discount_item d
                join catalog_publication p on p.catalog_kind = 'ITEM' and p.catalog_id = d.catalog_item_id and p.location_id = ?
                where d.discount_id = ? and p.store_row_id = ?""")
                .params(store, rule, menuItem).query(Long.class).single() > 0;
    }

    private static final String SELECT = """
            select id, owner_scope_kind, owner_scope_id, name, kind, pct_ppm, amount_cents, max_pct_ppm, max_amount_cents,
                   currency, applies_to, comp, needs_approval, schedule_days, schedule_start, schedule_end,
                   archived_at is not null as archived
            from discount""";

    private static Rule rule(java.sql.ResultSet rs, int n) throws java.sql.SQLException {
        return new Rule(rs.getObject("id", UUID.class), ScopeKind.valueOf(rs.getString("owner_scope_kind")),
                rs.getObject("owner_scope_id", UUID.class), rs.getString("name"), rs.getString("kind"),
                rs.getObject("pct_ppm", Long.class), rs.getObject("amount_cents", Long.class), rs.getObject("max_pct_ppm", Long.class),
                rs.getObject("max_amount_cents", Long.class), rs.getString("currency"), rs.getString("applies_to"),
                rs.getBoolean("comp"), rs.getBoolean("needs_approval"), rs.getObject("schedule_days", Integer.class),
                rs.getObject("schedule_start", LocalTime.class), rs.getObject("schedule_end", LocalTime.class),
                rs.getBoolean("archived"));
    }
}
