package com.squaretoast.admin;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.squaretoast.domain.labor.RegularRateCalculator;
import java.net.URI;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Slice B10: managers read and fix time, and preview a week's hours and pay.
 * <ul>
 *   <li>Reading needs TIME_EDIT or REPORTS_LABOR at the store; wages show only with WAGE_EDIT. A store the caller has
 *       no grant over is 404, as everywhere.</li>
 *   <li>Adding, changing or voiding an entry needs TIME_EDIT at its store and a reason, and is audited. Nobody edits
 *       their own time, nor the time of someone whose back-office user holds rights the editor lacks at that store.
 *       Entries on or before the business's lock date are closed (409).</li>
 *   <li>The week preview follows the business's fixed workweek in its own time zone. Hours at every store add up, short
 *       breaks are paid whatever the device said, and pay uses {@link RegularRateCalculator}.</li>
 * </ul>
 */
@RestController
class TimeEntriesController {

    private static final Duration SHORT_BREAK = Duration.ofMinutes(20);
    private static final Duration MEAL_BREAK = Duration.ofMinutes(30);
    private static final Duration LONG_OPEN = Duration.ofHours(16);
    private static final Duration FUTURE_SLACK = Duration.ofMinutes(2);

    record NewEntry(@Nullable UUID employeeId, @Nullable UUID jobId, @Nullable UUID locationId, @Nullable Instant clockIn,
                    @Nullable Instant clockOut, @Nullable String reason) {}

    record EntryPatch(@Nullable UUID jobId, @Nullable Instant clockIn, @Nullable Instant clockOut, @Nullable String reason) {}

    record Reason(@Nullable String reason) {}

    record TimeSettings(@Nullable LocalDate timeLockedThrough) {}

    record Created(UUID id, long version) {}

    record BreakView(Instant startedAt, @Nullable Instant endedAt, boolean paid) {}

    record EntryView(UUID id, UUID employeeId, String displayName, UUID jobId, String jobName, UUID locationId, Instant clockIn,
                     @Nullable Instant clockOut, String source, boolean needsReview, @Nullable String reviewReason,
                     boolean voided, @JsonInclude(JsonInclude.Include.NON_NULL) @Nullable Long wageCents, long workedSeconds,
                     List<BreakView> breaks, long version) {}

    record PunchView(UUID id, UUID employeeId, String displayName, String kind, Instant at, boolean applied,
                     @Nullable String reviewReason) {}

    record PersonWeek(UUID employeeId, String displayName, long workedSeconds, long overtimeSeconds, boolean exempt,
                      @JsonInclude(JsonInclude.Include.NON_NULL) @Nullable Long regularRateCents,
                      @JsonInclude(JsonInclude.Include.NON_NULL) @Nullable Long totalCents) {}

    record Week(LocalDate weekStart, String timezone, String currency, List<PersonWeek> people) {}

    private record Row(UUID id, UUID employeeId, String displayName, UUID assignmentId, UUID jobId, String jobName,
                       UUID locationId, Instant clockIn, @Nullable Instant clockOut, String source, boolean needsReview,
                       @Nullable String reviewReason, boolean voided, long wageCents, String currency, boolean tipped,
                       long minWageCents, boolean exempt, long version) {}

    private record Brk(UUID entryId, Instant startedAt, @Nullable Instant endedAt, boolean declaredUnpaid) {

        boolean unpaid() {
            return endedAt != null && declaredUnpaid && Duration.between(startedAt, endedAt).compareTo(MEAL_BREAK) >= 0;
        }

        boolean doubtful() {
            if (endedAt == null) {
                return false;
            }
            Duration d = Duration.between(startedAt, endedAt);
            return d.compareTo(SHORT_BREAK) > 0 && d.compareTo(MEAL_BREAK) < 0;
        }
    }

    private static final String ROW = """
            select t.id, t.employee_id, e.display_name, t.employee_job_id, a.job_id, j.name as job_name, t.location_id,
                   t.clock_in, t.clock_out, t.source, t.needs_review, t.review_reason, t.voided_at is not null as voided,
                   t.wage_cents, t.currency, t.tipped, t.min_wage_cents, t.overtime_exempt, t.version
            from time_entry t join employee e on e.id = t.employee_id join employee_job a on a.id = t.employee_job_id
            join job j on j.id = a.job_id""";

    private final JdbcClient db;
    private final AdminAccess access;
    private final AuditLog audit;

    TimeEntriesController(JdbcClient db, AdminAccess access, AuditLog audit) {
        this.db = db;
        this.access = access;
        this.audit = audit;
    }

    /** One request's view of the caller's grants. */
    private final class Caller {
        final AdminPrincipal admin;
        final List<PermissionResolver.Grant> grants;
        private final Map<UUID, Set<Permission>> byStore = new HashMap<>();

        Caller(AdminPrincipal admin) {
            this.admin = admin;
            this.grants = access.grants(admin.userId());
        }

        Set<Permission> at(UUID store) {
            return byStore.computeIfAbsent(store, s -> access.at(grants, admin, ScopeKind.LOCATION, s));
        }

        /** 404 for a store of another business, or one no grant of the caller's covers. */
        void requireVisible(UUID store) {
            access.requireOwnScope(admin, ScopeKind.LOCATION, store);
            Set<UUID> groups = access.groupsOf(store);
            boolean covered = grants.stream().anyMatch(g -> switch (g.kind()) {
                case MERCHANT -> g.scopeId().equals(admin.merchantId());
                case GROUP -> groups.contains(g.scopeId());
                case LOCATION -> g.scopeId().equals(store);
            });
            if (!covered) {
                throw AdminDenied.notFound();
            }
        }

        void require(UUID store, Permission p) {
            if (!at(store).contains(p)) {
                throw AdminDenied.forbidden();
            }
        }
    }

    // ------------------------------------------------------------------------------------------------ reading

    @GetMapping(path = "/admin/time-entries", version = "1")
    List<EntryView> list(@RequestAttribute(AdminPrincipal.ATTRIBUTE) AdminPrincipal admin, @RequestParam UUID location,
                         @RequestParam String from, @RequestParam String to,
                         @RequestParam(required = false) @Nullable UUID employee,
                         @RequestParam(required = false) @Nullable Boolean needsReview) {
        Caller c = new Caller(admin);
        c.requireVisible(location);
        Set<Permission> held = c.at(location);
        if (!held.contains(Permission.TIME_EDIT) && !held.contains(Permission.REPORTS_LABOR)) {
            throw AdminDenied.forbidden();
        }
        ZoneId zone = zone(admin.merchantId());
        Instant start = date(from).atStartOfDay(zone).toInstant();
        Instant end = date(to).plusDays(1).atStartOfDay(zone).toInstant();
        List<Row> rows = db.sql(ROW + " where t.location_id = ? and t.clock_in >= ? and t.clock_in < ? order by t.clock_in, t.id")
                .params(location, Timestamp.from(start), Timestamp.from(end)).query((rs, n) -> row(rs)).list();
        Map<UUID, List<Brk>> breaks = breaksOf(rows.stream().map(Row::id).toList());
        boolean wages = held.contains(Permission.WAGE_EDIT);
        Instant now = now();
        List<EntryView> out = new ArrayList<>();
        for (Row r : rows) {
            if (employee != null && !employee.equals(r.employeeId())) {
                continue;
            }
            List<Brk> bs = breaks.getOrDefault(r.id(), List.of());
            String reason = r.reviewReason();
            boolean review = r.needsReview();
            if (r.clockOut() == null && !r.voided() && Duration.between(r.clockIn(), now).compareTo(LONG_OPEN) > 0) {
                review = true;
                reason = "open over 16 hours";
            } else if (bs.stream().anyMatch(Brk::doubtful)) {
                review = true;
                reason = reason == null ? "break between 20 and 30 minutes" : reason;
            }
            if (needsReview != null && needsReview != review) {
                continue;
            }
            Instant until = r.clockOut() == null ? now : r.clockOut();
            long worked = Math.max(0, paidSeconds(r.clockIn(), until, bs));
            out.add(new EntryView(r.id(), r.employeeId(), r.displayName(), r.jobId(), r.jobName(), r.locationId(), r.clockIn(),
                    r.clockOut(), r.source(), review, reason, r.voided(), wages ? r.wageCents() : null, worked,
                    bs.stream().map(b -> new BreakView(b.startedAt(), b.endedAt(), !b.unpaid())).toList(), r.version()));
        }
        return out;
    }

    // ------------------------------------------------------------------------------------------------ editing

    @PostMapping(path = "/admin/time-entries", version = "1")
    @Transactional
    ResponseEntity<Created> add(@RequestAttribute(AdminPrincipal.ATTRIBUTE) AdminPrincipal admin, @RequestBody NewEntry body) {
        Caller c = new Caller(admin);
        UUID store = body.locationId();
        UUID person = body.employeeId();
        UUID job = body.jobId();
        Instant in = body.clockIn();
        Instant out = body.clockOut();
        if (store == null || person == null || job == null) {
            throw AdminDenied.unprocessable();
        }
        c.requireVisible(store);
        UUID linkedUser = personOf(admin, person);
        c.require(store, Permission.TIME_EDIT);
        String reason = reason(body.reason());
        mayEditTimeOf(c, linkedUser, store);
        if (in == null || out == null) {
            throw AdminDenied.unprocessable();
        }
        requireTimes(in, out);
        UUID assignment = assignment(person, store, job, out);
        lockPerson(person);
        requireUnlocked(admin.merchantId(), in);
        requireNoOverlap(person, null, in, out);
        UUID id = UUID.randomUUID();
        try {
            db.sql("""
                    insert into time_entry(id, employee_id, employee_job_id, location_id, clock_in, clock_out, source, wage_cents,
                                           currency, tipped, min_wage_cents, overtime_exempt)
                    select ?, a.employee_id, a.id, a.location_id, ?, ?, 'ADMIN', r.wage_cents, r.currency, j.tipped,
                           p.min_wage_cents, r.overtime_exempt
                    from employee_job a join job j on j.id = a.job_id join location l on l.id = a.location_id
                    join state_compliance_profile p on p.state_code = l.state_code
                    cross join lateral (%s) r
                    where a.id = ?""".formatted(RATE_AT))
                    .params(id, Timestamp.from(in), Timestamp.from(out), Timestamp.from(in), assignment).update();
        } catch (DataIntegrityViolationException e) {
            throw AdminDenied.conflict();
        }
        Map<String, Object> after = fields(rowOf(admin, id));
        after.put("reason", reason);
        audit.record(new AuditLog.Entry(admin.merchantId(), store, AuditLog.Actor.user(admin.userId()), null, "TIME_ENTRY_ADDED",
                "time_entry", id, null, after));
        return ResponseEntity.created(URI.create("/api/v1/admin/time-entries/" + id)).eTag("0").body(new Created(id, 0));
    }

    @PatchMapping(path = "/admin/time-entries/{id}", version = "1")
    @Transactional
    ResponseEntity<Created> patch(@RequestAttribute(AdminPrincipal.ATTRIBUTE) AdminPrincipal admin, @PathVariable UUID id,
                                  @RequestHeader(name = "If-Match", required = false) @Nullable String ifMatch,
                                  @RequestBody EntryPatch body) {
        Caller c = new Caller(admin);
        Row before = editable(c, id);
        if (ifMatch == null) {
            throw AdminDenied.preconditionRequired();
        }
        c.require(before.locationId(), Permission.TIME_EDIT);
        String reason = reason(body.reason());
        mayEditTimeOf(c, linkedUserOf(before.employeeId()), before.locationId());
        if (before.voided()) {
            throw AdminDenied.conflict();
        }
        if (CatalogItemsController.version(ifMatch) != before.version()) {
            throw AdminDenied.preconditionFailed();
        }
        requireUnlocked(admin.merchantId(), before.clockIn());
        Instant in = body.clockIn() == null ? before.clockIn() : body.clockIn();
        Instant out = body.clockOut() == null ? before.clockOut() : body.clockOut();
        if (out != null) {
            requireTimes(in, out);
        } else if (in.isAfter(now().plus(FUTURE_SLACK))) {
            throw AdminDenied.unprocessable();
        }
        UUID assignment = body.jobId() == null ? before.assignmentId()
                : assignment(before.employeeId(), before.locationId(), body.jobId(), out);
        lockPerson(before.employeeId());
        requireUnlocked(admin.merchantId(), in);
        requireNoOverlap(before.employeeId(), id, in, out);
        if (db.sql("""
                select count(*) from time_break where time_entry_id = ?
                and (started_at < ? or coalesce(ended_at, started_at) > coalesce(?::timestamptz, 'infinity'))""")
                .params(Arrays.asList(id, Timestamp.from(in), out == null ? null : Timestamp.from(out))).query(Long.class).single() > 0) {
            throw AdminDenied.conflict(); // a break would fall outside the entry; fix the times so they still hold it
        }
        try {
            db.sql("""
                    update time_entry t set employee_job_id = a.id, clock_in = ?, clock_out = ?, wage_cents = r.wage_cents,
                           currency = r.currency, tipped = j.tipped, min_wage_cents = p.min_wage_cents,
                           overtime_exempt = r.overtime_exempt, version = t.version + 1
                    from employee_job a join job j on j.id = a.job_id join location l on l.id = a.location_id
                    join state_compliance_profile p on p.state_code = l.state_code
                    cross join lateral (%s) r
                    where a.id = ? and t.id = ?""".formatted(RATE_AT))
                    .params(Arrays.asList(Timestamp.from(in), out == null ? null : Timestamp.from(out), Timestamp.from(in),
                            assignment, id)).update();
        } catch (DataIntegrityViolationException e) {
            throw AdminDenied.conflict();
        }
        Row after = rowOf(admin, id);
        Map<String, Object> was = fields(before);
        Map<String, Object> now = fields(after);
        now.put("reason", reason);
        audit.record(new AuditLog.Entry(admin.merchantId(), before.locationId(), AuditLog.Actor.user(admin.userId()), null,
                "TIME_ENTRY_CHANGED", "time_entry", id, was, now));
        return ResponseEntity.ok().eTag(Long.toString(after.version())).body(new Created(id, after.version()));
    }

    @PostMapping(path = "/admin/time-entries/{id}/void", version = "1")
    @Transactional
    ResponseEntity<Void> voidEntry(@RequestAttribute(AdminPrincipal.ATTRIBUTE) AdminPrincipal admin, @PathVariable UUID id,
                                   @RequestBody Reason body) {
        Caller c = new Caller(admin);
        Row before = editable(c, id);
        c.require(before.locationId(), Permission.TIME_EDIT);
        String reason = reason(body.reason());
        mayEditTimeOf(c, linkedUserOf(before.employeeId()), before.locationId());
        if (before.voided()) {
            throw AdminDenied.conflict();
        }
        requireUnlocked(admin.merchantId(), before.clockIn());
        db.sql("update time_entry set voided_at = now(), void_reason = ?, version = version + 1 where id = ?")
                .params(reason, id).update();
        audit.record(new AuditLog.Entry(admin.merchantId(), before.locationId(), AuditLog.Actor.user(admin.userId()), null,
                "TIME_ENTRY_VOIDED", "time_entry", id, Map.of("voided", false), Map.of("voided", true, "reason", reason)));
        return ResponseEntity.ok().build();
    }

    @PatchMapping(path = "/admin/time-settings", version = "1")
    @Transactional
    ResponseEntity<TimeSettings> settings(@RequestAttribute(AdminPrincipal.ATTRIBUTE) AdminPrincipal admin,
                                          @RequestBody TimeSettings body) {
        if (!access.at(admin, ScopeKind.MERCHANT, admin.merchantId()).contains(Permission.TIME_EDIT)) {
            throw AdminDenied.forbidden();
        }
        LocalDate was = db.sql("select time_locked_through from merchant where id = ? for update").params(admin.merchantId())
                .query((rs, n) -> rs.getObject(1, LocalDate.class)).optional().orElse(null);
        db.sql("update merchant set time_locked_through = ? where id = ?")
                .params(Arrays.asList(body.timeLockedThrough(), admin.merchantId())).update();
        Map<String, Object> before = new LinkedHashMap<>();
        before.put("timeLockedThrough", was == null ? null : was.toString());
        Map<String, Object> after = new LinkedHashMap<>();
        after.put("timeLockedThrough", body.timeLockedThrough() == null ? null : body.timeLockedThrough().toString());
        audit.record(new AuditLog.Entry(admin.merchantId(), null, AuditLog.Actor.user(admin.userId()), null, "TIME_LOCK_CHANGED",
                "merchant", admin.merchantId(), before, after));
        return ResponseEntity.ok(body);
    }

    // ------------------------------------------------------------------------------------------------ punch review

    @GetMapping(path = "/admin/punches", version = "1")
    List<PunchView> punches(@RequestAttribute(AdminPrincipal.ATTRIBUTE) AdminPrincipal admin, @RequestParam UUID location) {
        Caller c = new Caller(admin);
        c.requireVisible(location);
        c.require(location, Permission.TIME_EDIT);
        return db.sql("""
                select p.id, p.employee_id, e.display_name, p.kind, p.at, p.applied, p.review_reason from punch p
                join employee e on e.id = p.employee_id
                where p.location_id = ? and p.needs_review and p.resolved_at is null order by p.at, p.id""")
                .params(location).query((rs, n) -> new PunchView(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class),
                        rs.getString(3), rs.getString(4), rs.getTimestamp(5).toInstant(), rs.getBoolean(6), rs.getString(7)))
                .list();
    }

    @PostMapping(path = "/admin/punches/{id}/resolve", version = "1")
    @Transactional
    ResponseEntity<Void> resolve(@RequestAttribute(AdminPrincipal.ATTRIBUTE) AdminPrincipal admin, @PathVariable UUID id,
                                 @RequestBody Reason body) {
        Caller c = new Caller(admin);
        UUID store = db.sql("""
                select p.location_id from punch p join location l on l.id = p.location_id
                where p.id = ? and l.merchant_id = ? for update of p""").params(id, admin.merchantId())
                .query(UUID.class).optional().orElseThrow(AdminDenied::notFound);
        c.requireVisible(store);
        c.require(store, Permission.TIME_EDIT);
        String reason = reason(body.reason());
        if (db.sql("update punch set resolved_at = now() where id = ? and resolved_at is null").params(id).update() == 0) {
            throw AdminDenied.conflict();
        }
        audit.record(new AuditLog.Entry(admin.merchantId(), store, AuditLog.Actor.user(admin.userId()), null, "PUNCH_RESOLVED",
                "punch", id, Map.of("resolved", false), Map.of("resolved", true, "reason", reason)));
        return ResponseEntity.ok().build();
    }

    // ------------------------------------------------------------------------------------------------ week preview

    @GetMapping(path = "/admin/labor/week", version = "1")
    Week week(@RequestAttribute(AdminPrincipal.ATTRIBUTE) AdminPrincipal admin, @RequestParam UUID location,
              @RequestParam String weekStart) {
        Caller c = new Caller(admin);
        c.requireVisible(location);
        c.require(location, Permission.REPORTS_LABOR);
        LocalDate first = date(weekStart);
        int startDow = db.sql("select workweek_start_dow from merchant where id = ?").params(admin.merchantId())
                .query(Integer.class).single();
        if (first.getDayOfWeek().getValue() % 7 != startDow) {
            throw AdminDenied.unprocessable();
        }
        ZoneId zone = zone(admin.merchantId());
        Instant start = first.atStartOfDay(zone).toInstant();
        Instant end = first.plusDays(7).atStartOfDay(zone).toInstant();
        Timestamp s = Timestamp.from(start);
        Timestamp e = Timestamp.from(end);
        List<Row> rows = db.sql(ROW + " " + """
                 where t.voided_at is null and t.clock_in < ? and coalesce(t.clock_out, 'infinity') > ?
                   and e.merchant_id = ?
                   and t.employee_id in (select employee_id from time_entry where location_id = ? and voided_at is null
                                         and clock_in < ? and coalesce(clock_out, 'infinity') > ?)
                 order by e.display_name, t.employee_id, t.clock_in""")
                .params(e, s, admin.merchantId(), location, e, s).query((rs, n) -> row(rs)).list();
        if (rows.stream().anyMatch(r -> r.clockOut() == null)) {
            throw AdminDenied.conflict(); // someone is still clocked in this week: close the entry first
        }
        Map<UUID, List<Brk>> breaks = breaksOf(rows.stream().map(Row::id).toList());
        Map<UUID, List<Row>> byPerson = new LinkedHashMap<>();
        rows.forEach(r -> byPerson.computeIfAbsent(r.employeeId(), k -> new ArrayList<>()).add(r));
        List<PersonWeek> people = new ArrayList<>();
        for (List<Row> mine : byPerson.values()) {
            long all = 0;
            List<RegularRateCalculator.Worked> worked = new ArrayList<>();
            Set<UUID> stores = new HashSet<>();
            for (Row r : mine) {
                Instant from = r.clockIn().isAfter(start) ? r.clockIn() : start;
                Instant out = r.clockOut();
                Instant until = out == null || out.isAfter(end) ? end : out;
                long secs = Math.max(0, paidSeconds(from, until, breaks.getOrDefault(r.id(), List.of())));
                all += secs;
                stores.add(r.locationId());
                if (!r.exempt()) {
                    // a tipped worker paid at or above the minimum takes no tip credit: their wage is the regular rate
                    boolean credit = r.tipped() && r.wageCents() < r.minWageCents();
                    worked.add(new RegularRateCalculator.Worked(secs, r.wageCents(), credit,
                            credit ? r.minWageCents() : r.wageCents()));
                }
            }
            Row any = mine.get(0);
            if (worked.isEmpty()) {
                people.add(new PersonWeek(any.employeeId(), any.displayName(), all, 0, true, null, null));
                continue;
            }
            RegularRateCalculator.WeekPay pay = RegularRateCalculator.week(worked);
            boolean seesPay = stores.stream().allMatch(st -> c.at(st).contains(Permission.WAGE_EDIT));
            people.add(new PersonWeek(any.employeeId(), any.displayName(), all, pay.overtimeSeconds(), worked.size() < mine.size(),
                    seesPay ? pay.regularRateCents() : null, seesPay ? pay.totalCents() : null));
        }
        List<String> currencies = rows.stream().map(Row::currency).distinct().toList();
        if (currencies.size() > 1) {
            throw AdminDenied.unprocessable(); // never add wages in two currencies
        }
        String currency = currencies.isEmpty()
                ? db.sql("select currency from location where id = ?").params(location).query(String.class).single()
                : currencies.get(0);
        return new Week(first, zone.getId(), currency, people);
    }

    // ------------------------------------------------------------------------------------------------ helpers

    /** The rate row in force at a time (or the latest one, for time before the job's first recorded rate, such as a shift added for someone just set up). */
    private static final String RATE_AT = """
            select wage_cents, currency, overtime_exempt from employee_job_rate where employee_job_id = a.id
            order by (effective_from <= ?) desc, effective_from desc, id desc
            limit 1""";

    private Instant now() {
        return db.sql("select now()").query(Timestamp.class).single().toInstant();
    }

    private ZoneId zone(UUID merchant) {
        return ZoneId.of(db.sql("select timezone from merchant where id = ?").params(merchant).query(String.class).single());
    }

    private static LocalDate date(String raw) {
        try {
            return LocalDate.parse(raw);
        } catch (DateTimeParseException e) {
            throw AdminDenied.badRequest();
        }
    }

    private static String reason(@Nullable String raw) {
        String r = raw == null ? "" : raw.strip();
        if (r.isEmpty() || r.length() > 200) {
            throw AdminDenied.unprocessable();
        }
        return r;
    }

    /** In before out, and neither in the future. */
    private void requireTimes(Instant in, Instant out) {
        Instant limit = now().plus(FUTURE_SLACK);
        if (out.isBefore(in) || in.isAfter(limit) || out.isAfter(limit)) {
            throw AdminDenied.unprocessable();
        }
    }

    /** The person's assignment at this store for this job, not ended before {@code out}; 422 otherwise. */
    private UUID assignment(UUID person, UUID store, UUID job, @Nullable Instant out) {
        return db.sql("""
                select id from employee_job where employee_id = ? and location_id = ? and job_id = ?
                and (ended_at is null or ended_at >= coalesce(?::timestamptz, now()))
                order by ended_at is null desc, ended_at desc limit 1""")
                .params(Arrays.asList(person, store, job, out == null ? null : Timestamp.from(out)))
                .query(UUID.class).optional().orElseThrow(AdminDenied::unprocessable);
    }

    private void lockPerson(UUID person) {
        db.sql("select id from employee where id = ? for update").params(person).query(UUID.class).single();
    }

    private void requireUnlocked(UUID merchant, Instant at) {
        if (db.sql("""
                select count(*) from merchant where id = ? and time_locked_through is not null
                and (?::timestamptz at time zone timezone)::date <= time_locked_through""")
                .params(merchant, Timestamp.from(at)).query(Long.class).single() > 0) {
            throw AdminDenied.conflict();
        }
    }

    private void requireNoOverlap(UUID person, @Nullable UUID self, Instant in, @Nullable Instant out) {
        if (db.sql("""
                select count(*) from time_entry where employee_id = ? and voided_at is null and id is distinct from ?::uuid
                and tstzrange(clock_in, coalesce(clock_out, 'infinity')) && tstzrange(?, coalesce(?::timestamptz, 'infinity'))""")
                .params(Arrays.asList(person, self, Timestamp.from(in), out == null ? null : Timestamp.from(out)))
                .query(Long.class).single() > 0) {
            throw AdminDenied.conflict();
        }
    }

    /** The person's linked back-office user, or null; 404 for someone outside the caller's business. */
    private @Nullable UUID personOf(AdminPrincipal admin, UUID person) {
        List<UUID> found = db.sql("select app_user_id from employee where id = ? and merchant_id = ? and archived_at is null")
                .params(person, admin.merchantId()).query((rs, n) -> rs.getObject(1, UUID.class)).list();
        if (found.isEmpty()) {
            throw AdminDenied.notFound();
        }
        return found.get(0);
    }

    private @Nullable UUID linkedUserOf(UUID person) {
        return db.sql("select app_user_id from employee where id = ?").params(person)
                .query((rs, n) -> rs.getObject(1, UUID.class)).list().stream().filter(java.util.Objects::nonNull).findFirst()
                .orElse(null);
    }

    /** Nobody edits their own time, nor the time of someone whose user holds rights the editor lacks at this store. */
    private void mayEditTimeOf(Caller c, @Nullable UUID linkedUser, UUID store) {
        if (c.admin.userId().equals(linkedUser)) {
            throw AdminDenied.forbidden();
        }
        if (linkedUser != null && !c.at(store).containsAll(access.at(access.grants(linkedUser), c.admin, ScopeKind.LOCATION, store))) {
            throw AdminDenied.forbidden();
        }
    }

    /** An entry of the caller's business at a store the caller can see; 404 otherwise. Locks the person, then the row. */
    private Row editable(Caller c, UUID id) {
        UUID person = db.sql("select t.employee_id from time_entry t join employee e on e.id = t.employee_id"
                        + " where t.id = ? and e.merchant_id = ?").params(id, c.admin.merchantId())
                .query(UUID.class).optional().orElseThrow(AdminDenied::notFound);
        lockPerson(person); // person first, then the entry: the order every punch takes, so the two never deadlock
        Row r = db.sql(ROW + " where t.id = ? and e.merchant_id = ? for update of t").params(id, c.admin.merchantId())
                .query((rs, n) -> row(rs)).optional().orElseThrow(AdminDenied::notFound);
        c.requireVisible(r.locationId());
        return r;
    }

    private Row rowOf(AdminPrincipal admin, UUID id) {
        return db.sql(ROW + " where t.id = ? and e.merchant_id = ?").params(id, admin.merchantId()).query((rs, n) -> row(rs)).single();
    }

    private Map<UUID, List<Brk>> breaksOf(List<UUID> entries) {
        Map<UUID, List<Brk>> out = new HashMap<>();
        if (entries.isEmpty()) {
            return out;
        }
        db.sql("select time_entry_id, started_at, ended_at, declared_unpaid from time_break where time_entry_id = any(?::uuid[])"
                        + " order by started_at")
                .params((Object) entries.stream().map(UUID::toString).toArray(String[]::new))
                .query((rs, n) -> {
                    Timestamp end = rs.getTimestamp(3);
                    return new Brk(rs.getObject(1, UUID.class), rs.getTimestamp(2).toInstant(), end == null ? null : end.toInstant(),
                            rs.getBoolean(4));
                })
                .list().forEach(b -> out.computeIfAbsent(b.entryId(), k -> new ArrayList<>()).add(b));
        return out;
    }

    /** Seconds from {@code from} to {@code until}, less the unpaid breaks inside that span. */
    private static long paidSeconds(Instant from, Instant until, List<Brk> breaks) {
        long secs = Duration.between(from, until).toSeconds();
        for (Brk b : breaks) {
            Instant end = b.endedAt();
            if (end == null || !b.unpaid()) {
                continue;
            }
            Instant s = b.startedAt().isAfter(from) ? b.startedAt() : from;
            Instant e = end.isBefore(until) ? end : until;
            if (e.isAfter(s)) {
                secs -= Duration.between(s, e).toSeconds();
            }
        }
        return secs;
    }

    private static Map<String, Object> fields(Row r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("employeeId", r.employeeId().toString());
        m.put("jobId", r.jobId().toString());
        m.put("locationId", r.locationId().toString());
        m.put("clockIn", r.clockIn().toString());
        Instant out = r.clockOut();
        m.put("clockOut", out == null ? null : out.toString());
        return m;
    }

    private static Row row(java.sql.ResultSet rs) throws java.sql.SQLException {
        Timestamp out = rs.getTimestamp("clock_out");
        return new Row(rs.getObject("id", UUID.class), rs.getObject("employee_id", UUID.class), rs.getString("display_name"),
                rs.getObject("employee_job_id", UUID.class), rs.getObject("job_id", UUID.class), rs.getString("job_name"),
                rs.getObject("location_id", UUID.class), rs.getTimestamp("clock_in").toInstant(),
                out == null ? null : out.toInstant(), rs.getString("source"), rs.getBoolean("needs_review"),
                rs.getString("review_reason"), rs.getBoolean("voided"), rs.getLong("wage_cents"), rs.getString("currency"), rs.getBoolean("tipped"),
                rs.getLong("min_wage_cents"), rs.getBoolean("overtime_exempt"), rs.getLong("version"));
    }
}
