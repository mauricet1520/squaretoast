package com.squaretoast.admin;

import com.squaretoast.device.DevicePrincipal;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/**
 * Slice B10: the POS time clock. Live punches need the B9 staff session and use the server's clock. Punches the POS
 * queued while offline come later on the device token alone, for someone who had a staff session on that device at
 * the time; they are never refused for timing, and one that does not fit is kept for a manager instead. Every punch
 * is logged by (device, client id), so a retry is the same punch. Punches for one person are serialized on their row.
 */
@RestController
class TimeClockController {

    enum Kind { IN, OUT, BREAK_START, BREAK_END }

    record LivePunch(@Nullable UUID clientId, @Nullable UUID jobId) {}

    record OfflinePunch(@Nullable UUID clientId, @Nullable UUID employeeId, @Nullable String kind, @Nullable UUID jobId,
                        @Nullable Instant deviceTime, @Nullable Instant queuedAt) {}

    record Punched(UUID timeEntryId, String kind, Instant at) {}

    record OfflineResult(boolean applied, boolean needsReview, @Nullable UUID timeEntryId) {}

    record JobName(UUID jobId, String name) {}

    record OpenEntry(UUID id, UUID jobId, String jobName, UUID locationId, Instant clockIn) {}

    record Status(UUID employeeId, @Nullable OpenEntry openEntry, boolean onBreak, List<JobName> jobs) {}

    private record Open(UUID id, UUID locationId, Instant clockIn) {}

    private record Stored(Kind kind, String hash, @Nullable UUID entry, Instant at, boolean applied, boolean review) {}

    private static final Duration SESSION_SLACK = Duration.ofMinutes(15);
    private static final Duration FUTURE_SLACK = Duration.ofMinutes(2);
    private static final Duration QUEUE_GAP = Duration.ofMinutes(5);
    private static final Duration MAX_OFFLINE_AGE = Duration.ofHours(12);

    private final JdbcClient db;
    private final StaffSessions sessions;
    private final TipPoolDays tipDays;

    TimeClockController(JdbcClient db, StaffSessions sessions, TipPoolDays tipDays) {
        this.db = db;
        this.sessions = sessions;
        this.tipDays = tipDays;
    }

    // ------------------------------------------------------------------------------------------------ live punches

    @GetMapping(path = "/device/time-clock", version = "1")
    ResponseEntity<Status> status(@RequestAttribute(DevicePrincipal.ATTRIBUTE) DevicePrincipal device,
                                  @RequestHeader(name = StaffSessionController.HEADER, required = false) @Nullable String token) {
        StaffSessions.Live s = sessions.live(device, token);
        if (s == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        }
        OpenEntry open = db.sql("""
                select t.id, a.job_id, j.name, t.location_id, t.clock_in from time_entry t
                join employee_job a on a.id = t.employee_job_id join job j on j.id = a.job_id
                where t.employee_id = ? and t.clock_out is null and t.voided_at is null""").params(s.employeeId())
                .query((rs, n) -> new OpenEntry(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getString(3),
                        rs.getObject(4, UUID.class), rs.getTimestamp(5).toInstant()))
                .optional().orElse(null);
        boolean onBreak = open != null && openBreak(open.id()) != null;
        return ResponseEntity.ok(new Status(s.employeeId(), open, onBreak, jobsHere(s.employeeId(), device.locationId())));
    }

    @PostMapping(path = "/device/time-clock/in", version = "1")
    @Transactional
    ResponseEntity<Punched> in(@RequestAttribute(DevicePrincipal.ATTRIBUTE) DevicePrincipal device,
                               @RequestHeader(name = StaffSessionController.HEADER, required = false) @Nullable String token,
                               @RequestBody LivePunch body) {
        return live(device, token, body, Kind.IN);
    }

    @PostMapping(path = "/device/time-clock/out", version = "1")
    @Transactional
    ResponseEntity<Punched> out(@RequestAttribute(DevicePrincipal.ATTRIBUTE) DevicePrincipal device,
                                @RequestHeader(name = StaffSessionController.HEADER, required = false) @Nullable String token,
                                @RequestBody LivePunch body) {
        return live(device, token, body, Kind.OUT);
    }

    @PostMapping(path = "/device/time-clock/break/start", version = "1")
    @Transactional
    ResponseEntity<Punched> breakStart(@RequestAttribute(DevicePrincipal.ATTRIBUTE) DevicePrincipal device,
                                       @RequestHeader(name = StaffSessionController.HEADER, required = false) @Nullable String token,
                                       @RequestBody LivePunch body) {
        return live(device, token, body, Kind.BREAK_START);
    }

    @PostMapping(path = "/device/time-clock/break/end", version = "1")
    @Transactional
    ResponseEntity<Punched> breakEnd(@RequestAttribute(DevicePrincipal.ATTRIBUTE) DevicePrincipal device,
                                     @RequestHeader(name = StaffSessionController.HEADER, required = false) @Nullable String token,
                                     @RequestBody LivePunch body) {
        return live(device, token, body, Kind.BREAK_END);
    }

    private ResponseEntity<Punched> live(DevicePrincipal device, @Nullable String token, LivePunch body, Kind kind) {
        StaffSessions.Live s = sessions.live(device, token);
        if (s == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        }
        UUID client = body.clientId();
        if (client == null) {
            throw AdminDenied.badRequest();
        }
        UUID person = s.employeeId();
        lockPerson(person);
        byte[] hash = StaffSessions.sha256("LIVE|" + person + "|" + kind + "|" + body.jobId());
        Stored prior = stored(device.deviceId(), client);
        if (prior != null) {
            if (prior.kind() != kind || !prior.hash().equals(HexFormat.of().formatHex(hash)) || prior.entry() == null) {
                throw AdminDenied.conflict();
            }
            return ResponseEntity.ok(new Punched(prior.entry(), kind.name(), prior.at()));
        }
        Instant now = db.sql("select now()").query(Timestamp.class).single().toInstant();
        Open open = openEntry(person);
        UUID entry;
        switch (kind) {
            case IN -> {
                if (open != null) {
                    throw AdminDenied.conflict(); // already clocked in, here or at another store
                }
                UUID assignment = assignmentHere(person, device.locationId(), body.jobId());
                if (assignment == null) {
                    throw AdminDenied.unprocessable(); // no such job here, or several and none chosen
                }
                entry = clockIn(person, assignment, device, now, "POS", false, null);
            }
            case OUT -> {
                if (open == null || !open.locationId().equals(device.locationId())) {
                    throw AdminDenied.conflict();
                }
                clockOut(open.id(), now);
                if (locked(device.locationId(), open.clockIn())) {
                    // the worker may still leave; a manager must look, since the period is closed
                    db.sql("update time_entry set needs_review = true, review_reason = 'pay period locked' where id = ?")
                            .params(open.id()).update();
                } else if (tipDays.closed(device.locationId(), open.clockIn(), now)) {
                    db.sql("update time_entry set needs_review = true, review_reason = 'tips closed for the day' where id = ?")
                            .params(open.id()).update();
                }
                entry = open.id();
            }
            case BREAK_START -> {
                if (open == null || !open.locationId().equals(device.locationId()) || openBreak(open.id()) != null) {
                    throw AdminDenied.conflict();
                }
                startBreak(open.id(), now);
                entry = open.id();
            }
            case BREAK_END -> {
                UUID br = open == null || !open.locationId().equals(device.locationId()) ? null : openBreak(open.id());
                if (open == null || br == null) {
                    throw AdminDenied.conflict();
                }
                db.sql("update time_break set ended_at = ? where id = ?").params(Timestamp.from(now), br).update();
                entry = open.id();
            }
            default -> throw new IllegalStateException(kind.name());
        }
        record(device, client, person, kind, "POS", hash, now, null, true, entry, false, null);
        return ResponseEntity.ok(new Punched(entry, kind.name(), now));
    }

    // ------------------------------------------------------------------------------------------------ offline replay

    @PostMapping(path = "/device/time-clock/offline", version = "1")
    @Transactional
    ResponseEntity<OfflineResult> offline(@RequestAttribute(DevicePrincipal.ATTRIBUTE) DevicePrincipal device,
                                          @RequestBody OfflinePunch body) {
        UUID client = body.clientId();
        UUID person = body.employeeId();
        Instant at = body.deviceTime();
        Instant queued = body.queuedAt();
        Kind kind = kind(body.kind());
        if (client == null || person == null || at == null || queued == null || kind == null) {
            throw AdminDenied.badRequest();
        }
        byte[] hash = StaffSessions.sha256("OFFLINE|" + kind + "|" + person + "|" + body.jobId() + "|" + at + "|" + queued);
        Stored prior = stored(device.deviceId(), client);
        if (prior != null) {
            if (prior.kind() != kind || !prior.hash().equals(HexFormat.of().formatHex(hash))) {
                throw AdminDenied.conflict();
            }
            return ResponseEntity.ok(new OfflineResult(prior.applied(), prior.review(), prior.entry()));
        }
        // only someone signed in on this device, at this store, around the punch time
        boolean hadSession = db.sql("""
                select count(*) from staff_session s join employee e on e.id = s.employee_id
                where s.employee_id = ? and s.device_id = ? and s.location_id = ?
                  and ? between s.created_at - ?::interval and least(s.revoked_at, s.expires_at) + ?::interval""")
                .params(person, device.deviceId(), device.locationId(), Timestamp.from(at), slack(), slack())
                .query(Long.class).single() > 0;
        if (!hadSession) {
            throw AdminDenied.conflict(); // final: the outbox drops it
        }
        lockPerson(person);
        Instant now = db.sql("select now()").query(Timestamp.class).single().toInstant();
        String reason = null;
        boolean applied = false;
        UUID entry = null;
        Open open = openEntry(person);
        if (at.isAfter(now.plus(FUTURE_SLACK))) {
            reason = "in the future";
        } else if (locked(device.locationId(), at) || (open != null && locked(device.locationId(), open.clockIn()))) {
            reason = "pay period locked"; // the same wall the manager edits hit
        } else if (tipDays.closed(device.locationId(), open == null ? at : open.clockIn(), at)) {
            reason = "tips closed for the day"; // its hours are frozen in a closed tip pool
        } else {
            switch (kind) {
                case IN -> {
                    UUID assignment = assignmentHere(person, device.locationId(), body.jobId());
                    if (open != null) {
                        reason = "already clocked in";
                    } else if (assignment == null) {
                        reason = "job unclear";
                    } else if (overlapsClosedEntry(person, at)) {
                        reason = "overlaps another entry";
                    } else {
                        entry = clockIn(person, assignment, device, at, "OFFLINE", false, null);
                        applied = true;
                    }
                }
                case OUT -> {
                    if (open == null || !open.locationId().equals(device.locationId()) || at.isBefore(open.clockIn())
                        || at.isBefore(latestBreakEdge(open.id()))) {
                        reason = "no open entry to close";
                    } else {
                        clockOut(open.id(), at);
                        entry = open.id();
                        applied = true;
                    }
                }
                case BREAK_START -> {
                    if (open == null || !open.locationId().equals(device.locationId()) || openBreak(open.id()) != null
                        || at.isBefore(open.clockIn()) || at.isBefore(latestBreakEdge(open.id()))) {
                        reason = "break does not fit";
                    } else {
                        startBreak(open.id(), at);
                        entry = open.id();
                        applied = true;
                    }
                }
                case BREAK_END -> {
                    UUID br = open == null ? null : openBreak(open.id());
                    if (open == null || br == null || at.isBefore(latestBreakEdge(open.id()))) {
                        reason = "no open break";
                    } else {
                        db.sql("update time_break set ended_at = ? where id = ?").params(Timestamp.from(at), br).update();
                        entry = open.id();
                        applied = true;
                    }
                }
                default -> throw new IllegalStateException(kind.name());
            }
        }
        if (reason == null && Duration.between(at, queued).abs().compareTo(QUEUE_GAP) > 0) {
            reason = "queued long after the punch time";
        }
        if (reason == null && Duration.between(at, now).compareTo(MAX_OFFLINE_AGE) > 0) {
            reason = "held offline longer than a shift"; // both device times are the client's word; age is the server's
        }
        boolean review = reason != null;
        if (applied && review && entry != null) {
            db.sql("update time_entry set needs_review = true, review_reason = ? where id = ?").params(Arrays.asList(reason, entry)).update();
        }
        record(device, client, person, kind, "OFFLINE", hash, at, queued, applied, entry, review, reason);
        return ResponseEntity.ok(new OfflineResult(applied, review, entry));
    }

    // ------------------------------------------------------------------------------------------------ helpers

    private static @Nullable Kind kind(@Nullable String raw) {
        if (raw == null) {
            return null;
        }
        try {
            return Kind.valueOf(raw);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static String slack() {
        return SESSION_SLACK.toMinutes() + " minutes";
    }

    /** On or before the business's lock date, in its own time zone. */
    private boolean locked(UUID store, Instant at) {
        return db.sql("""
                select count(*) from merchant m join location l on l.merchant_id = m.id
                where l.id = ? and m.time_locked_through is not null
                  and (?::timestamptz at time zone m.timezone)::date <= m.time_locked_through""")
                .params(store, Timestamp.from(at)).query(Long.class).single() > 0;
    }

    /** Serializes every punch for one person, so two cannot both see "not clocked in". */
    private void lockPerson(UUID person) {
        db.sql("select id from employee where id = ? for update").params(person).query(UUID.class).single();
    }

    private @Nullable Stored stored(UUID device, UUID client) {
        return db.sql("""
                select kind, body_hash, time_entry_id, at, applied, needs_review from punch where device_id = ? and client_id = ?""")
                .params(device, client)
                .query((rs, n) -> new Stored(Kind.valueOf(rs.getString(1)), HexFormat.of().formatHex(rs.getBytes(2)), rs.getObject(3, UUID.class),
                        rs.getTimestamp(4).toInstant(), rs.getBoolean(5), rs.getBoolean(6)))
                .optional().orElse(null);
    }

    private @Nullable Open openEntry(UUID person) {
        return db.sql("select id, location_id, clock_in from time_entry where employee_id = ? and clock_out is null and voided_at is null")
                .params(person).query((rs, n) -> new Open(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class),
                        rs.getTimestamp(3).toInstant()))
                .optional().orElse(null);
    }

    private @Nullable UUID openBreak(UUID entry) {
        return db.sql("select id from time_break where time_entry_id = ? and ended_at is null").params(entry)
                .query(UUID.class).optional().orElse(null);
    }

    /** The latest break start or end in this entry, or the clock-in; a later punch may not come before it. */
    private Instant latestBreakEdge(UUID entry) {
        return db.sql("""
                select greatest(t.clock_in, max(b.started_at), max(b.ended_at)) from time_entry t
                left join time_break b on b.time_entry_id = t.id where t.id = ? group by t.clock_in""")
                .params(entry).query(Timestamp.class).single().toInstant();
    }

    private boolean overlapsClosedEntry(UUID person, Instant at) {
        return db.sql("""
                select count(*) from time_entry where employee_id = ? and voided_at is null and clock_out is not null
                and clock_out > ?""").params(person, Timestamp.from(at))
                .query(Long.class).single() > 0;
    }

    /** The open assignment here for {@code job}, or the only one here when no job is named; else null. */
    private @Nullable UUID assignmentHere(UUID person, UUID store, @Nullable UUID job) {
        List<UUID> ids = db.sql("""
                select id from employee_job where employee_id = ? and location_id = ? and ended_at is null
                and (?::uuid is null or job_id = ?::uuid)""")
                .params(Arrays.asList(person, store, job, job)).query(UUID.class).list();
        return ids.size() == 1 ? ids.get(0) : null;
    }

    private List<JobName> jobsHere(UUID person, UUID store) {
        return db.sql("""
                select j.id, j.name from employee_job a join job j on j.id = a.job_id
                where a.employee_id = ? and a.location_id = ? and a.ended_at is null order by lower(j.name), j.id""")
                .params(person, store).query((rs, n) -> new JobName(rs.getObject(1, UUID.class), rs.getString(2))).list();
    }

    /** Opens an entry with the wage in force at {@code at} (or the latest one, for a punch older than the job's record). */
    private UUID clockIn(UUID person, UUID assignment, DevicePrincipal device, Instant at, String source, boolean review,
                         @Nullable String reason) {
        UUID id = UUID.randomUUID();
        Timestamp t = Timestamp.from(at);
        try {
            db.sql("""
                    insert into time_entry(id, employee_id, employee_job_id, location_id, device_id, clock_in, source, wage_cents,
                                           currency, tipped, min_wage_cents, overtime_exempt, needs_review, review_reason)
                    select ?, a.employee_id, a.id, a.location_id, ?, ?, ?, r.wage_cents, r.currency, j.tipped, p.min_wage_cents,
                           r.overtime_exempt, ?, ?
                    from employee_job a join job j on j.id = a.job_id join location l on l.id = a.location_id
                    join state_compliance_profile p on p.state_code = l.state_code
                    cross join lateral (
                        select wage_cents, currency, overtime_exempt from employee_job_rate where employee_job_id = a.id
                        order by (effective_from <= ?) desc, effective_from desc, id desc
                        limit 1) r
                    where a.id = ? and a.employee_id = ?""")
                    .params(Arrays.asList(id, device.deviceId(), t, source, review, reason, t, assignment, person)).update();
        } catch (DataIntegrityViolationException e) {
            throw AdminDenied.conflict(); // clocked in elsewhere a moment ago, or the job just ended
        }
        return id;
    }

    private void clockOut(UUID entry, Instant at) {
        Timestamp t = Timestamp.from(at);
        db.sql("update time_break set ended_at = ? where time_entry_id = ? and ended_at is null").params(t, entry).update();
        db.sql("update time_entry set clock_out = ?, version = version + 1 where id = ?").params(t, entry).update();
    }

    private void startBreak(UUID entry, Instant at) {
        db.sql("insert into time_break(id, time_entry_id, started_at) values (?, ?, ?)")
                .params(UUID.randomUUID(), entry, Timestamp.from(at)).update();
    }

    private void record(DevicePrincipal device, UUID client, UUID person, Kind kind, String source, byte[] hash, Instant at,
                        @Nullable Instant queued, boolean applied, @Nullable UUID entry, boolean review, @Nullable String reason) {
        try {
            db.sql("""
                    insert into punch(id, device_id, client_id, employee_id, location_id, kind, source, body_hash, at, queued_at,
                                      applied, time_entry_id, needs_review, review_reason)
                    values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""")
                    .params(Arrays.asList(UUID.randomUUID(), device.deviceId(), client, person, device.locationId(), kind.name(),
                            source, hash, Timestamp.from(at), queued == null ? null : Timestamp.from(queued), applied, entry, review,
                            reason))
                    .update();
        } catch (DataIntegrityViolationException e) {
            throw AdminDenied.conflict(); // the same client id raced in from another request
        }
    }
}
