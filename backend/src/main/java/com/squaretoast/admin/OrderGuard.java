package com.squaretoast.admin;

import com.squaretoast.device.DevicePrincipal;
import com.squaretoast.payment.PaymentService;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * What discounts (B12) and voids (B13) share: the order and check locks a payment also takes, the "no money moved yet"
 * rule, and a named approver's PIN with its lock (5 wrong PINs within 15 minutes lock that person's approvals for 15
 * minutes, whatever they were approving).
 */
@Component
class OrderGuard {

    private static final int LOCK_AFTER = 5;
    private static final long LOCK_SECONDS = 15 * 60;
    private static final Pattern PIN = Pattern.compile("[0-9]{6}");

    record Problem(String error) {}

    record Order(UUID id, UUID merchant, ZoneId zone, Instant openedAt, String status) {}

    private final JdbcClient db;
    private final Pins pins;
    private final AdminAccess access;
    private final AuditLog audit;
    private final PaymentService payments;

    OrderGuard(JdbcClient db, Pins pins, AdminAccess access, AuditLog audit, PaymentService payments) {
        this.db = db;
        this.pins = pins;
        this.access = access;
        this.audit = audit;
        this.payments = payments;
    }

    /**
     * Locks the order, then its checks (the row a payment start locks), so a change and a payment never interleave.
     * 404 for an order at another store.
     */
    Order lockOrder(UUID orderId, UUID store) {
        Order order = db.sql("""
                select o.id, l.merchant_id, l.timezone, o.opened_at, o.status from orders o join location l on l.id = o.location_id
                where o.id = ? and o.location_id = ? for update of o""")
                .params(orderId, store)
                .query((rs, n) -> new Order(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), ZoneId.of(rs.getString(3)),
                        rs.getTimestamp(4).toInstant(), rs.getString(5)))
                .optional().orElseThrow(AdminDenied::notFound);
        // the same locks, in the same order, as a payment start or an offline claim on each check: advisory, then the row
        for (UUID check : db.sql("select id from guest_check where order_id = ? order by id").params(orderId).query(UUID.class).list()) {
            payments.lockTarget(check);
        }
        db.sql("select id from guest_check where order_id = ? order by id for update").params(orderId).query(UUID.class).list();
        return order;
    }

    /** 409 once money has moved on the order: a payment not FAILED or CANCELED, or an offline claim. */
    void requireNoPayment(UUID orderId) {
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

    /** Whether the signed-in user holds {@code permission} at the device's store. */
    boolean holds(@Nullable UUID appUser, UUID merchant, UUID store, Permission permission) {
        return access.posPermissions(appUser, merchant, store).contains(permission);
    }

    /**
     * Checks the named approver's PIN and that they hold {@code permission}; null when approved, else the refusal to
     * send. Refusals are returned, not thrown, so the attempt is kept.
     */
    @Nullable ResponseEntity<?> approve(DevicePrincipal device, UUID merchant, UUID applier, @Nullable UUID approver,
                                        @Nullable String pin, Permission permission) {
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
        if (!holds(person.appUser(), merchant, device.locationId(), permission)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(new Problem("APPROVER_NOT_ALLOWED"));
        }
        return null;
    }

    /** Seconds left on the approver's lock: 5 wrong PINs within 15 minutes since their last right one. */
    private long lockedFor(UUID approver) {
        List<Instant> wrong = db.sql("""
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
}
