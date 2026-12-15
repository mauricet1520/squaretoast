package com.squaretoast.admin;

import java.net.URI;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.CacheControl;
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
 * Slice B9: people and their job assignments. You see a person when you hold STAFF_MANAGE at a store where they have
 * an open job (MERCHANT scope sees everyone); their jobs at other stores show only as a count. Wages need WAGE_EDIT at
 * the store. Owner equity, active management and the back-office link need MERCHANT scope. A PIN reset needs you to
 * hold, at every store where the PIN works, every right of the person's linked user, so nobody signs in as a boss.
 */
@RestController
class EmployeesController {

    record FirstJob(@Nullable UUID jobId, @Nullable UUID locationId, @Nullable Long wageCents) {}

    record CreateBody(@Nullable String displayName, @Nullable Integer ownerEquityBps, @Nullable Boolean ownerActiveMgmt,
                      @Nullable UUID appUserId, @Nullable FirstJob job) {}

    record PatchBody(@Nullable String displayName, @Nullable Integer ownerEquityBps, @Nullable Boolean ownerActiveMgmt,
                     @Nullable UUID appUserId) {}

    record AssignmentPatch(@Nullable UUID jobId, @Nullable Long wageCents, @Nullable Boolean overtimeExempt) {}

    record Created(UUID id, long version) {}

    record PinIssued(String pin) {}

    /** {@code wageCents} is null when the caller lacks WAGE_EDIT at that store. */
    record JobView(UUID id, UUID jobId, String jobName, UUID locationId,
                   @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                   @Nullable Long wageCents, String currency,
                   boolean wageNeedsReview, long version) {}

    record EmployeeView(UUID id, String displayName, int ownerEquityBps, boolean ownerActiveMgmt, @Nullable UUID appUserId,
                        boolean hasPin, long version, List<JobView> jobs, int otherStores) {}

    private record Person(UUID id, String displayName, int ownerEquityBps, boolean ownerActiveMgmt, @Nullable UUID appUserId,
                          boolean hasPin, boolean archived, long version) {}

    private record Assignment(UUID id, UUID employeeId, UUID jobId, String jobName, boolean tipped, UUID locationId,
                              long wageCents, String currency, boolean wageNeedsReview, boolean ended, long version) {}

    private record JobRow(UUID id, boolean tipped, long defaultWageCents, String defaultWageCurrency, boolean archived) {}

    /** What the caller holds, worked out once per request. */
    private final class Caller {
        final AdminPrincipal admin;
        final List<PermissionResolver.Grant> grants;
        final boolean merchantWide;
        private final Map<UUID, Set<Permission>> byStore = new HashMap<>();

        Caller(AdminPrincipal admin) {
            this.admin = admin;
            this.grants = access.grants(admin.userId());
            this.merchantWide = access.at(grants, admin, ScopeKind.MERCHANT, admin.merchantId()).contains(Permission.STAFF_MANAGE);
        }

        Set<Permission> at(UUID store) {
            return byStore.computeIfAbsent(store, s -> access.at(grants, admin, ScopeKind.LOCATION, s));
        }

        boolean manages(UUID store) {
            return at(store).contains(Permission.STAFF_MANAGE);
        }

        boolean seesWages(UUID store) {
            return manages(store) && at(store).contains(Permission.WAGE_EDIT);
        }

        boolean managesAnything() {
            return grants.stream().anyMatch(g -> g.permissions().contains(Permission.STAFF_MANAGE));
        }

        AuditLog.Actor actor() {
            return AuditLog.Actor.user(admin.userId());
        }
    }

    private static final String PERSON = """
            select id, display_name, owner_equity_bps, owner_active_mgmt, app_user_id, pin_hmac is not null as has_pin,
                   archived_at is not null as archived, version from employee""";

    private static final String ASSIGNMENT = """
            select a.id, a.employee_id, a.job_id, j.name as job_name, j.tipped, a.location_id, a.wage_cents, a.currency,
                   a.wage_needs_review, a.ended_at is not null as ended, a.version
            from employee_job a join job j on j.id = a.job_id""";

    private final JdbcClient db;
    private final AdminAccess access;
    private final AuditLog audit;
    private final Pins pins;

    EmployeesController(JdbcClient db, AdminAccess access, AuditLog audit, Pins pins) {
        this.db = db;
        this.access = access;
        this.audit = audit;
        this.pins = pins;
    }

    // ------------------------------------------------------------------------------------------------ people

    @GetMapping(path = "/admin/employees", version = "1")
    List<EmployeeView> list(@RequestAttribute(AdminPrincipal.ATTRIBUTE) AdminPrincipal admin,
                            @RequestParam(name = "location", required = false) @Nullable UUID location) {
        Caller c = new Caller(admin);
        if (!c.managesAnything()) {
            throw AdminDenied.forbidden();
        }
        if (location != null) {
            access.requireOwnScope(admin, ScopeKind.LOCATION, location);
            if (!c.merchantWide && !c.manages(location)) {
                throw AdminDenied.notFound();
            }
        }
        List<Person> people = db.sql(PERSON + " where merchant_id = ? and archived_at is null order by lower(display_name), id")
                .params(admin.merchantId()).query((rs, n) -> person(rs)).list();
        Map<UUID, List<Assignment>> open = new HashMap<>();
        db.sql(ASSIGNMENT + " join employee e on e.id = a.employee_id where e.merchant_id = ? and a.ended_at is null")
                .params(admin.merchantId()).query((rs, n) -> assignment(rs)).list()
                .forEach(a -> open.computeIfAbsent(a.employeeId(), k -> new ArrayList<>()).add(a));
        List<EmployeeView> out = new ArrayList<>();
        for (Person p : people) {
            List<Assignment> jobs = open.getOrDefault(p.id(), List.of());
            if (!visible(c, jobs)) {
                continue;
            }
            if (location != null && jobs.stream().noneMatch(a -> a.locationId().equals(location))) {
                continue;
            }
            out.add(view(c, p, jobs));
        }
        return out;
    }

    @GetMapping(path = "/admin/employees/{id}", version = "1")
    ResponseEntity<EmployeeView> get(@RequestAttribute(AdminPrincipal.ATTRIBUTE) AdminPrincipal admin, @PathVariable UUID id) {
        Caller c = new Caller(admin);
        Person p = visiblePerson(c, id, false);
        EmployeeView v = view(c, p, openJobs(id));
        return ResponseEntity.ok().eTag(Long.toString(v.version())).body(v);
    }

    @PostMapping(path = "/admin/employees", version = "1")
    @Transactional
    ResponseEntity<Created> create(@RequestAttribute(AdminPrincipal.ATTRIBUTE) AdminPrincipal admin, @RequestBody CreateBody body) {
        Caller c = new Caller(admin);
        if (!c.managesAnything()) {
            throw AdminDenied.forbidden();
        }
        String name = displayName(body.displayName());
        int equity = equity(body.ownerEquityBps() == null ? 0 : body.ownerEquityBps());
        boolean active = body.ownerActiveMgmt() != null && body.ownerActiveMgmt();
        if (!c.merchantWide) {
            if (equity != 0 || active || body.appUserId() != null) {
                throw AdminDenied.forbidden();
            }
            if (body.job() == null) {
                throw AdminDenied.unprocessable(); // the person would vanish from this caller's view
            }
        }
        if (body.appUserId() != null) {
            requireOwnUser(admin, body.appUserId());
        }
        FirstJob first = body.job();
        UUID id = UUID.randomUUID();
        try {
            db.sql("""
                    insert into employee(id, merchant_id, display_name, owner_equity_bps, owner_active_mgmt, app_user_id)
                    values (?, ?, ?, ?, ?, ?)""").params(java.util.Arrays.asList(id, admin.merchantId(), name, equity, active, body.appUserId())).update();
        } catch (DuplicateKeyException e) {
            throw AdminDenied.conflict(); // that back-office user is already linked to someone
        }
        Person p = own(admin, id, false);
        audit.record(new AuditLog.Entry(admin.merchantId(), null, c.actor(), null, "EMPLOYEE_CREATED", "employee", id, null,
                fields(p)));
        if (first != null) {
            addAssignment(c, id, first.jobId(), first.locationId(), first.wageCents());
        }
        return ResponseEntity.created(URI.create("/api/v1/admin/employees/" + id)).eTag("0").body(new Created(id, 0));
    }

    @PatchMapping(path = "/admin/employees/{id}", version = "1")
    @Transactional
    ResponseEntity<Created> patch(@RequestAttribute(AdminPrincipal.ATTRIBUTE) AdminPrincipal admin, @PathVariable UUID id,
                                  @RequestHeader(name = "If-Match", required = false) @Nullable String ifMatch,
                                  @RequestBody PatchBody body) {
        Caller c = new Caller(admin);
        Person before = visiblePerson(c, id, true);
        if (ifMatch == null) {
            throw AdminDenied.preconditionRequired();
        }
        boolean ownerFields = body.ownerEquityBps() != null || body.ownerActiveMgmt() != null || body.appUserId() != null;
        if (ownerFields && !c.merchantWide) {
            throw AdminDenied.forbidden();
        }
        if (CatalogItemsController.version(ifMatch) != before.version()) {
            throw AdminDenied.preconditionFailed();
        }
        String name = body.displayName() == null ? before.displayName() : displayName(body.displayName());
        int equity = body.ownerEquityBps() == null ? before.ownerEquityBps() : equity(body.ownerEquityBps());
        boolean active = body.ownerActiveMgmt() == null ? before.ownerActiveMgmt() : body.ownerActiveMgmt();
        UUID user = body.appUserId() == null ? before.appUserId() : body.appUserId();
        if (body.appUserId() != null) {
            requireOwnUser(admin, body.appUserId());
        }
        try {
            db.sql("""
                    update employee set display_name = ?, owner_equity_bps = ?, owner_active_mgmt = ?, app_user_id = ?,
                    version = version + 1 where id = ?""").params(java.util.Arrays.asList(name, equity, active, user, id)).update();
        } catch (DataIntegrityViolationException e) {
            throw AdminDenied.conflict(); // user already linked, or FLSA: a 20%+ active owner inside an open pool
        }
        Person after = own(admin, id, false);
        audit.record(new AuditLog.Entry(admin.merchantId(), null, c.actor(), null, "EMPLOYEE_CHANGED", "employee", id,
                fields(before), fields(after)));
        return ResponseEntity.ok().eTag(Long.toString(after.version())).body(new Created(id, after.version()));
    }

    @PostMapping(path = "/admin/employees/{id}/archive", version = "1")
    @Transactional
    ResponseEntity<Void> archive(@RequestAttribute(AdminPrincipal.ATTRIBUTE) AdminPrincipal admin, @PathVariable UUID id) {
        Caller c = new Caller(admin);
        visiblePerson(c, id, true);
        List<Assignment> jobs = openJobs(id);
        if (!c.merchantWide && jobs.stream().anyMatch(a -> !c.manages(a.locationId()))) {
            throw AdminDenied.forbidden(); // archiving ends jobs at stores this caller does not run
        }
        try {
            db.sql("update employee_job set ended_at = now(), version = version + 1 where employee_id = ? and ended_at is null")
                    .params(id).update();
        } catch (DataIntegrityViolationException e) {
            throw AdminDenied.conflict(); // in an open tip pool
        }
        db.sql("""
                update employee set archived_at = now(), pin_hmac = null, pin_key_id = null, app_user_id = null,
                version = version + 1 where id = ?""").params(id).update();
        revokeSessions(id, null);
        for (Assignment a : jobs) {
            audit.record(new AuditLog.Entry(admin.merchantId(), a.locationId(), c.actor(), null, "EMPLOYEE_JOB_ENDED",
                    "employee_job", a.id(), Map.of("ended", false), Map.of("ended", true)));
        }
        audit.record(new AuditLog.Entry(admin.merchantId(), null, c.actor(), null, "EMPLOYEE_ARCHIVED", "employee", id,
                Map.of("archived", false), Map.of("archived", true)));
        return ResponseEntity.ok().build();
    }

    @PostMapping(path = "/admin/employees/{id}/pin", version = "1")
    @Transactional
    ResponseEntity<PinIssued> resetPin(@RequestAttribute(AdminPrincipal.ATTRIBUTE) AdminPrincipal admin, @PathVariable UUID id) {
        Caller c = new Caller(admin);
        Person p = visiblePerson(c, id, true);
        if (!mayResetPin(c, p)) {
            throw AdminDenied.forbidden();
        }
        String pin = null;
        byte[] hmac = null;
        for (int i = 0; i < 20 && hmac == null; i++) {
            String candidate = Pins.generate();
            byte[] h = pins.hmac(admin.merchantId(), candidate);
            boolean taken = db.sql("select count(*) from employee where merchant_id = ? and pin_hmac = ? and id <> ?")
                    .params(admin.merchantId(), h, id).query(Long.class).single() > 0;
            if (!taken) {
                pin = candidate;
                hmac = h;
            }
        }
        if (pin == null || hmac == null) {
            throw AdminDenied.conflict(); // a business near a million PINs; never expected
        }
        try {
            db.sql("update employee set pin_hmac = ?, pin_key_id = ?, version = version + 1 where id = ?")
                    .params(hmac, pins.keyId(), id).update();
        } catch (DuplicateKeyException e) {
            throw AdminDenied.conflict(); // a concurrent reset drew the same PIN; try again
        }
        revokeSessions(id, null);
        audit.record(new AuditLog.Entry(admin.merchantId(), null, c.actor(), null, "EMPLOYEE_PIN_RESET", "employee", id,
                Map.of("hadPin", p.hasPin()), Map.of("hasPin", true)));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(new PinIssued(pin));
    }

    // ------------------------------------------------------------------------------------------- assignments

    @PostMapping(path = "/admin/employees/{id}/jobs", version = "1")
    @Transactional
    ResponseEntity<Created> addJob(@RequestAttribute(AdminPrincipal.ATTRIBUTE) AdminPrincipal admin, @PathVariable UUID id,
                                   @RequestBody FirstJob body) {
        Caller c = new Caller(admin);
        visiblePerson(c, id, true);
        UUID assignment = addAssignment(c, id, body.jobId(), body.locationId(), body.wageCents());
        return ResponseEntity.created(URI.create("/api/v1/admin/employees/" + id + "/jobs/" + assignment)).eTag("0")
                .body(new Created(assignment, 0));
    }

    @PatchMapping(path = "/admin/employees/{id}/jobs/{assignmentId}", version = "1")
    @Transactional
    ResponseEntity<Created> patchJob(@RequestAttribute(AdminPrincipal.ATTRIBUTE) AdminPrincipal admin, @PathVariable UUID id,
                                     @PathVariable UUID assignmentId,
                                     @RequestHeader(name = "If-Match", required = false) @Nullable String ifMatch,
                                     @RequestBody AssignmentPatch body) {
        Caller c = new Caller(admin);
        Assignment before = managedAssignment(c, id, assignmentId);
        if (ifMatch == null) {
            throw AdminDenied.preconditionRequired();
        }
        if (body.wageCents() != null && !c.seesWages(before.locationId())) {
            throw AdminDenied.forbidden();
        }
        if (body.overtimeExempt() != null && !(c.merchantWide && c.seesWages(before.locationId()))) {
            throw AdminDenied.forbidden(); // B10: exemption decides overtime pay, so the whole business decides it
        }
        if (before.ended()) {
            throw AdminDenied.conflict();
        }
        if (CatalogItemsController.version(ifMatch) != before.version()) {
            throw AdminDenied.preconditionFailed();
        }
        JobRow job = body.jobId() == null ? jobRow(admin, before.jobId()) : liveJob(admin, body.jobId());
        long wage = body.wageCents() == null ? before.wageCents() : body.wageCents();
        requireFloor(before.locationId(), job.tipped(), wage);
        boolean reviewed = body.wageCents() != null ? false : before.wageNeedsReview();
        try {
            db.sql("""
                    update employee_job set job_id = ?, wage_cents = ?, wage_needs_review = ?,
                    overtime_exempt = coalesce(?, overtime_exempt), version = version + 1
                    where id = ?""").params(java.util.Arrays.asList(job.id(), wage, reviewed, body.overtimeExempt(), assignmentId))
                    .update();
        } catch (DataIntegrityViolationException e) {
            throw AdminDenied.conflict(); // FLSA: the new job would bar someone inside an open pool
        }
        Assignment after = assignmentRow(assignmentId);
        audit.record(new AuditLog.Entry(admin.merchantId(), before.locationId(), c.actor(), null, "EMPLOYEE_JOB_CHANGED",
                "employee_job", assignmentId, jobFields(before), jobFields(after)));
        return ResponseEntity.ok().eTag(Long.toString(after.version())).body(new Created(assignmentId, after.version()));
    }

    @PostMapping(path = "/admin/employees/{id}/jobs/{assignmentId}/end", version = "1")
    @Transactional
    ResponseEntity<Void> endJob(@RequestAttribute(AdminPrincipal.ATTRIBUTE) AdminPrincipal admin, @PathVariable UUID id,
                                @PathVariable UUID assignmentId) {
        Caller c = new Caller(admin);
        Assignment a = managedAssignment(c, id, assignmentId);
        if (a.ended()) {
            throw AdminDenied.conflict();
        }
        try {
            db.sql("update employee_job set ended_at = now(), version = version + 1 where id = ?").params(assignmentId).update();
        } catch (DataIntegrityViolationException e) {
            throw AdminDenied.conflict(); // their last job at a store where they sit in an open tip pool
        }
        boolean stillThere = db.sql("""
                select count(*) from employee_job where employee_id = ? and location_id = ? and ended_at is null""")
                .params(id, a.locationId()).query(Long.class).single() > 0;
        if (!stillThere) {
            revokeSessions(id, a.locationId());
        }
        audit.record(new AuditLog.Entry(admin.merchantId(), a.locationId(), c.actor(), null, "EMPLOYEE_JOB_ENDED",
                "employee_job", assignmentId, Map.of("ended", false), Map.of("ended", true)));
        return ResponseEntity.ok().build();
    }

    // ------------------------------------------------------------------------------------------------ helpers

    private UUID addAssignment(Caller c, UUID person, @Nullable UUID jobId, @Nullable UUID store, @Nullable Long wageCents) {
        if (jobId == null || store == null) {
            throw AdminDenied.unprocessable();
        }
        access.requireOwnScope(c.admin, ScopeKind.LOCATION, store);
        if (!c.manages(store)) {
            throw AdminDenied.forbidden();
        }
        if (wageCents != null && !c.seesWages(store)) {
            throw AdminDenied.forbidden();
        }
        JobRow job = liveJob(c.admin, jobId);
        if (wageCents == null && !job.defaultWageCurrency().equals(
                db.sql("select currency from location where id = ?").params(store).query(String.class).single())) {
            throw AdminDenied.unprocessable(); // the job's default is in another currency; give a wage in this store's
        }
        long wage = wageCents == null ? job.defaultWageCents() : wageCents;
        requireFloor(store, job.tipped(), wage);
        UUID id = UUID.randomUUID();
        try {
            db.sql("""
                    insert into employee_job(id, employee_id, job_id, location_id, wage_cents, currency)
                    select ?, ?, ?, l.id, ?, l.currency from location l where l.id = ?""")
                    .params(id, person, job.id(), wage, store).update();
        } catch (DataIntegrityViolationException e) {
            throw AdminDenied.conflict(); // FLSA: this job would bar someone inside an open pool
        }
        Assignment after = assignmentRow(id);
        audit.record(new AuditLog.Entry(c.admin.merchantId(), store, c.actor(), null, "EMPLOYEE_JOB_ADDED", "employee_job", id,
                null, jobFields(after)));
        return id;
    }

    /** At least the state's floor for this job at this store (the database checks again), never negative. */
    private void requireFloor(UUID store, boolean tipped, long wage) {
        Long floor = db.sql("select b9_wage_floor(?, ?)").params(store, tipped).query(Long.class).single();
        if (wage < 0 || floor == null || wage < floor) {
            throw AdminDenied.unprocessable();
        }
    }

    /** A person of the caller's business the caller may see, or 404. */
    private Person visiblePerson(Caller c, UUID id, boolean lock) {
        Person p = own(c.admin, id, lock);
        if (p.archived() || !visible(c, openJobs(id))) {
            throw AdminDenied.notFound();
        }
        return p;
    }

    private boolean visible(Caller c, List<Assignment> openJobs) {
        return c.merchantWide || openJobs.stream().anyMatch(a -> c.manages(a.locationId()));
    }

    /** One of the person's assignments at a store the caller runs (ended or not), or 404. */
    private Assignment managedAssignment(Caller c, UUID person, UUID assignmentId) {
        visiblePerson(c, person, true);
        Assignment a = db.sql(ASSIGNMENT + " where a.id = ? and a.employee_id = ? for update of a").params(assignmentId, person)
                .query((rs, n) -> assignment(rs)).optional().orElseThrow(AdminDenied::notFound);
        if (!c.manages(a.locationId())) {
            throw AdminDenied.notFound();
        }
        return a;
    }

    /**
     * True when, at every store where the person's PIN works, the caller holds every right the linked user holds
     * there, or the caller runs staff for the whole business. No linked user means nothing to escalate to.
     */
    private boolean mayResetPin(Caller c, Person p) {
        UUID user = p.appUserId();
        if (c.merchantWide || user == null) {
            return true;
        }
        List<PermissionResolver.Grant> theirs = access.grants(user);
        Set<UUID> stores = new HashSet<>();
        openJobs(p.id()).forEach(a -> stores.add(a.locationId()));
        for (UUID store : stores) {
            Set<Permission> held = EnumSet.noneOf(Permission.class);
            held.addAll(access.at(theirs, c.admin, ScopeKind.LOCATION, store));
            if (!c.at(store).containsAll(held)) {
                return false;
            }
        }
        return true;
    }

    private void revokeSessions(UUID person, @Nullable UUID store) {
        db.sql("update staff_session set revoked_at = now() where employee_id = ? and revoked_at is null"
                        + (store == null ? "" : " and location_id = ?"))
                .params(store == null ? List.of(person) : List.of(person, store)).update();
    }

    private void requireOwnUser(AdminPrincipal admin, UUID user) {
        if (db.sql("select count(*) from app_user where id = ? and merchant_id = ?").params(user, admin.merchantId())
                .query(Long.class).single() == 0) {
            throw AdminDenied.unprocessable();
        }
    }

    private Person own(AdminPrincipal admin, UUID id, boolean lock) {
        return db.sql(PERSON + " where id = ? and merchant_id = ?" + (lock ? " for update" : "")).params(id, admin.merchantId())
                .query((rs, n) -> person(rs)).optional().orElseThrow(AdminDenied::notFound);
    }

    private List<Assignment> openJobs(UUID person) {
        return db.sql(ASSIGNMENT + " where a.employee_id = ? and a.ended_at is null order by a.location_id, a.id").params(person)
                .query((rs, n) -> assignment(rs)).list();
    }

    private Assignment assignmentRow(UUID id) {
        return db.sql(ASSIGNMENT + " where a.id = ?").params(id).query((rs, n) -> assignment(rs)).single();
    }

    private JobRow jobRow(AdminPrincipal admin, UUID job) {
        return db.sql("select id, tipped, default_wage_cents, currency, archived_at is not null as archived from job"
                        + " where id = ? and merchant_id = ?")
                .params(job, admin.merchantId())
                .query((rs, n) -> new JobRow(rs.getObject("id", UUID.class), rs.getBoolean("tipped"),
                        rs.getLong("default_wage_cents"), rs.getString("currency"), rs.getBoolean("archived")))
                .optional().orElseThrow(AdminDenied::unprocessable);
    }

    private JobRow liveJob(AdminPrincipal admin, UUID job) {
        JobRow j = jobRow(admin, job);
        if (j.archived()) {
            throw AdminDenied.unprocessable();
        }
        return j;
    }

    private EmployeeView view(Caller c, Person p, List<Assignment> open) {
        List<JobView> jobs = new ArrayList<>();
        Set<UUID> elsewhere = new HashSet<>();
        for (Assignment a : open) {
            if (c.merchantWide || c.manages(a.locationId())) {
                jobs.add(new JobView(a.id(), a.jobId(), a.jobName(), a.locationId(),
                        c.seesWages(a.locationId()) ? a.wageCents() : null, a.currency(), a.wageNeedsReview(), a.version()));
            } else {
                elsewhere.add(a.locationId());
            }
        }
        return new EmployeeView(p.id(), p.displayName(), p.ownerEquityBps(), p.ownerActiveMgmt(), p.appUserId(), p.hasPin(),
                p.version(), jobs, elsewhere.size());
    }

    private static Map<String, Object> fields(Person p) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("displayName", p.displayName());
        m.put("ownerEquityBps", p.ownerEquityBps());
        m.put("ownerActiveMgmt", p.ownerActiveMgmt());
        UUID user = p.appUserId();
        m.put("appUserId", user == null ? "" : user.toString());
        return m;
    }

    private static Map<String, Object> jobFields(Assignment a) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("employeeId", a.employeeId().toString());
        m.put("jobId", a.jobId().toString());
        m.put("locationId", a.locationId().toString());
        m.put("wageCents", a.wageCents());
        m.put("currency", a.currency());
        return m;
    }

    private static Person person(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new Person(rs.getObject("id", UUID.class), rs.getString("display_name"), rs.getInt("owner_equity_bps"),
                rs.getBoolean("owner_active_mgmt"), rs.getObject("app_user_id", UUID.class), rs.getBoolean("has_pin"),
                rs.getBoolean("archived"), rs.getLong("version"));
    }

    private static Assignment assignment(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new Assignment(rs.getObject("id", UUID.class), rs.getObject("employee_id", UUID.class),
                rs.getObject("job_id", UUID.class), rs.getString("job_name"), rs.getBoolean("tipped"),
                rs.getObject("location_id", UUID.class), rs.getLong("wage_cents"), rs.getString("currency"),
                rs.getBoolean("wage_needs_review"), rs.getBoolean("ended"), rs.getLong("version"));
    }

    private static String displayName(@Nullable String raw) {
        String n = raw == null ? "" : raw.strip();
        if (n.isEmpty() || n.length() > 80) {
            throw AdminDenied.unprocessable();
        }
        return n;
    }

    private static int equity(int bps) {
        if (bps < 0 || bps > 10_000) {
            throw AdminDenied.unprocessable();
        }
        return bps;
    }
}
