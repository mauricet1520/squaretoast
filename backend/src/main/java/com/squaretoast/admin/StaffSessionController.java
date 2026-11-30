package com.squaretoast.admin;

import com.squaretoast.device.DevicePrincipal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/**
 * Slice B9: staff sign in on an enrolled POS with their PIN alone. The PIN must belong to someone with an open job at
 * the device's own store; anything else is the same empty 401. Five wrong PINs from one device in 15 minutes lock
 * that device for 15 minutes (a wrong PIN names nobody, so the lock cannot be per person). Twenty wrong PINs across a
 * store in 15 minutes write an alert for managers but lock nobody out. The staff token is bound to the device, lasts
 * a 12-hour shift and is stored hashed. Permissions are worked out on every call from the linked back-office user's
 * grants at this store, capped to a POS-safe list: rights the back office puts behind MFA never come through a PIN.
 */
@RestController
class StaffSessionController {

    /** What a PIN may unlock on a POS. PRICE_EDIT, TIPS_MANAGE, STAFF_MANAGE and the rest stay behind MFA. */
    static final Set<Permission> POS_SAFE = EnumSet.of(Permission.VOID, Permission.DISCOUNT_APPLY_MANAGER, Permission.TIME_EDIT);

    static final String HEADER = "X-Staff-Token";
    private static final Pattern PIN = Pattern.compile("[0-9]{6}");
    private static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9_-]{43}");
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final int DEVICE_LIMIT = 5;
    private static final int STORE_ALERT = 20;

    record SignIn(@Nullable String pin) {}

    record JobName(UUID jobId, String name) {}

    record SessionView(UUID employeeId, String displayName, List<JobName> jobs, List<Permission> permissions,
                       @Nullable String token, Instant expiresAt) {}

    private record Found(UUID employeeId, String displayName, @Nullable UUID appUserId) {}

    private record Live(UUID id, UUID employeeId, String displayName, @Nullable UUID appUserId, Instant expiresAt) {}

    private final JdbcClient db;
    private final AdminAccess access;
    private final AuditLog audit;
    private final Pins pins;

    StaffSessionController(JdbcClient db, AdminAccess access, AuditLog audit, Pins pins) {
        this.db = db;
        this.access = access;
        this.audit = audit;
        this.pins = pins;
    }

    @PostMapping(path = "/device/staff-session", version = "1")
    @Transactional
    ResponseEntity<SessionView> signIn(@RequestAttribute(DevicePrincipal.ATTRIBUTE) DevicePrincipal device,
                                       @RequestBody SignIn body) {
        UUID merchant = merchantOf(device.locationId());
        // one attempt per device at a time, so parallel guesses cannot all slip in under the lock
        db.sql("select id from device where id = ? for update").params(device.deviceId()).query(UUID.class).single();
        purge(device.deviceId());
        long retry = lockedFor(device.deviceId());
        if (retry > 0) {
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS).header("Retry-After", Long.toString(retry)).build();
        }
        String pin = body.pin();
        Found found = null;
        if (pin != null && PIN.matcher(pin).matches()) {
            found = db.sql("""
                    select e.id, e.display_name, e.app_user_id from employee e
                    where e.merchant_id = ? and e.pin_hmac = ? and e.archived_at is null
                      and exists (select 1 from employee_job a where a.employee_id = e.id and a.location_id = ? and a.ended_at is null)""")
                    .params(merchant, pins.hmac(merchant, pin), device.locationId())
                    .query((rs, n) -> new Found(rs.getObject("id", UUID.class), rs.getString("display_name"),
                            rs.getObject("app_user_id", UUID.class)))
                    .optional().orElse(null);
        }
        if (found == null) {
            failed(merchant, device);
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        }
        db.sql("insert into staff_pin_attempt(device_id, location_id, ok) values (?, ?, true)")
                .params(device.deviceId(), device.locationId()).update();
        db.sql("update staff_session set revoked_at = now() where employee_id = ? and device_id = ? and revoked_at is null")
                .params(found.employeeId(), device.deviceId()).update();

        byte[] raw = new byte[32];
        RANDOM.nextBytes(raw);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
        Instant expires = db.sql("""
                insert into staff_session(id, employee_id, device_id, location_id, token_hash, expires_at)
                values (?, ?, ?, ?, ?, now() + interval '12 hours') returning expires_at""")
                .params(UUID.randomUUID(), found.employeeId(), device.deviceId(), device.locationId(), sha256(token))
                .query((rs, n) -> rs.getTimestamp("expires_at").toInstant()).single();
        SessionView v = new SessionView(found.employeeId(), found.displayName(), jobs(found.employeeId(), device.locationId()),
                permissions(found.appUserId(), merchant, device.locationId()), token, expires);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(v);
    }

    @GetMapping(path = "/device/staff-session", version = "1")
    ResponseEntity<SessionView> whoAmI(@RequestAttribute(DevicePrincipal.ATTRIBUTE) DevicePrincipal device,
                                       @RequestHeader(name = HEADER, required = false) @Nullable String token) {
        Live s = live(device, token);
        if (s == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        }
        UUID merchant = merchantOf(device.locationId());
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(new SessionView(s.employeeId(), s.displayName(),
                jobs(s.employeeId(), device.locationId()), permissions(s.appUserId(), merchant, device.locationId()), null,
                s.expiresAt()));
    }

    @DeleteMapping(path = "/device/staff-session", version = "1")
    ResponseEntity<Void> signOut(@RequestAttribute(DevicePrincipal.ATTRIBUTE) DevicePrincipal device,
                                 @RequestHeader(name = HEADER, required = false) @Nullable String token) {
        Live s = live(device, token);
        if (s == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        }
        db.sql("update staff_session set revoked_at = now() where id = ?").params(s.id()).update();
        return ResponseEntity.noContent().build();
    }

    /** The live session for this token on this device: not revoked or expired, person not archived, still has a job here. */
    private @Nullable Live live(DevicePrincipal device, @Nullable String token) {
        if (token == null || !TOKEN.matcher(token).matches()) {
            return null;
        }
        return db.sql("""
                select s.id, s.employee_id, e.display_name, e.app_user_id, s.expires_at from staff_session s
                join employee e on e.id = s.employee_id
                where s.token_hash = ? and s.device_id = ? and s.location_id = ? and s.revoked_at is null and s.expires_at > now()
                  and e.archived_at is null
                  and exists (select 1 from employee_job a where a.employee_id = e.id and a.location_id = s.location_id
                              and a.ended_at is null)""")
                .params(sha256(token), device.deviceId(), device.locationId())
                .query((rs, n) -> new Live(rs.getObject("id", UUID.class), rs.getObject("employee_id", UUID.class),
                        rs.getString("display_name"), rs.getObject("app_user_id", UUID.class),
                        rs.getTimestamp("expires_at").toInstant()))
                .optional().orElse(null);
    }

    /** Drops this device's attempts and dead sessions older than 30 days; they no longer drive any lock or answer. */
    private void purge(UUID device) {
        db.sql("delete from staff_pin_attempt where device_id = ? and at < now() - interval '30 days'").params(device).update();
        db.sql("delete from staff_session where device_id = ? and expires_at < now() - interval '30 days'").params(device).update();
    }

    /** Records a wrong PIN; audits the device lock when this one causes it, and a store-wide burst once per window. */
    private void failed(UUID merchant, DevicePrincipal device) {
        db.sql("insert into staff_pin_attempt(device_id, location_id, ok) values (?, ?, false)")
                .params(device.deviceId(), device.locationId()).update();
        if (lockedFor(device.deviceId()) > 0) {
            audit.record(new AuditLog.Entry(merchant, device.locationId(), AuditLog.Actor.device(device.deviceId()), null,
                    "STAFF_PIN_LOCKED", "device", device.deviceId(), null, Map.of("minutes", 15)));
        }
        long burst = db.sql("""
                select count(*) from staff_pin_attempt where location_id = ? and not ok and at > now() - interval '15 minutes'""")
                .params(device.locationId()).query(Long.class).single();
        boolean alerted = db.sql("""
                select count(*) from audit_event where action = 'STAFF_PIN_ALERT' and location_id = ?
                and at > now() - interval '15 minutes'""").params(device.locationId()).query(Long.class).single() > 0;
        if (burst >= STORE_ALERT && !alerted) {
            audit.record(new AuditLog.Entry(merchant, device.locationId(), AuditLog.Actor.device(device.deviceId()), null,
                    "STAFF_PIN_ALERT", "location", device.locationId(), null, Map.of("wrongPins", burst)));
        }
    }

    /**
     * Seconds left on the device's lock, or 0. Locked when the last 5 wrong PINs since the last good one fell within
     * 15 minutes and the newest is under 15 minutes old. Attempts while locked are not recorded, so the lock runs 15
     * minutes from the fifth wrong PIN.
     */
    private long lockedFor(UUID device) {
        Long left = db.sql("""
                with f as (
                    select at from staff_pin_attempt
                    where device_id = ? and not ok and at > now() - interval '30 minutes'
                      and at > coalesce((select max(at) from staff_pin_attempt where device_id = ? and ok), '-infinity')
                    order by at desc limit ?)
                select case when count(*) = ? and max(at) - min(at) <= interval '15 minutes'
                                 and max(at) + interval '15 minutes' > now()
                            then greatest(1, ceil(extract(epoch from max(at) + interval '15 minutes' - now())))::bigint
                            else 0 end
                from f""").params(device, device, DEVICE_LIMIT, DEVICE_LIMIT).query(Long.class).single();
        return left == null ? 0 : left;
    }

    private List<JobName> jobs(UUID employee, UUID store) {
        return db.sql("""
                select j.id, j.name from employee_job a join job j on j.id = a.job_id
                where a.employee_id = ? and a.location_id = ? and a.ended_at is null order by lower(j.name), j.id""")
                .params(employee, store).query((rs, n) -> new JobName(rs.getObject("id", UUID.class), rs.getString("name")))
                .list();
    }

    /** The linked user's rights at this store, now, capped to {@link #POS_SAFE}. A disabled user gives none. */
    private List<Permission> permissions(@Nullable UUID user, UUID merchant, UUID store) {
        if (user == null || db.sql("select count(*) from app_user where id = ? and merchant_id = ? and disabled_at is null")
                .params(user, merchant).query(Long.class).single() == 0) {
            return List.of();
        }
        Set<Permission> held = PermissionResolver.atScope(access.grants(user), merchant, ScopeKind.LOCATION, store,
                access.groupsOf(store));
        held.retainAll(POS_SAFE);
        return List.copyOf(held);
    }

    private UUID merchantOf(UUID location) {
        return db.sql("select merchant_id from location where id = ?").params(location).query(UUID.class).single();
    }

    private static byte[] sha256(String s) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
