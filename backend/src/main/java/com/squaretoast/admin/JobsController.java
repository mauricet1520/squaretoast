package com.squaretoast.admin;

import java.net.URI;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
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
import org.springframework.web.bind.annotation.RestController;

/**
 * Slice B9: jobs are defined once for the business, with the FLSA flags (manager, supervisor, BOH) and whether the
 * job is tipped. One change reaches every store, so only STAFF_MANAGE over the whole business changes them; any
 * manager may list them to assign people.
 */
@RestController
class JobsController {

    record JobBody(@Nullable String name, @Nullable Boolean tipped, @Nullable Boolean isManager,
                   @Nullable Boolean isSupervisor, @Nullable Boolean boh, @Nullable Long defaultWageCents,
                   @Nullable String defaultWageCurrency) {}

    record JobView(UUID id, String name, boolean tipped, boolean isManager, boolean isSupervisor, boolean boh,
                   long defaultWageCents, String defaultWageCurrency, boolean archived, long version) {}

    record Created(UUID id, long version) {}

    private static final String SELECT = """
            select id, name, tipped, is_manager, is_supervisor, boh, default_wage_cents, currency, archived_at is not null as archived,
                   version from job""";

    private final JdbcClient db;
    private final AdminAccess access;
    private final AuditLog audit;

    JobsController(JdbcClient db, AdminAccess access, AuditLog audit) {
        this.db = db;
        this.access = access;
        this.audit = audit;
    }

    @GetMapping(path = "/admin/jobs", version = "1")
    List<JobView> list(@RequestAttribute(AdminPrincipal.ATTRIBUTE) AdminPrincipal admin) {
        requireAnyStaffManage(admin);
        return db.sql(SELECT + " where merchant_id = ? and archived_at is null order by lower(name), id")
                .params(admin.merchantId()).query((rs, n) -> view(rs)).list();
    }

    @GetMapping(path = "/admin/jobs/{id}", version = "1")
    ResponseEntity<JobView> get(@RequestAttribute(AdminPrincipal.ATTRIBUTE) AdminPrincipal admin, @PathVariable UUID id) {
        JobView j = own(admin, id, false);
        requireAnyStaffManage(admin);
        return ResponseEntity.ok().eTag(Long.toString(j.version())).body(j);
    }

    @PostMapping(path = "/admin/jobs", version = "1")
    @Transactional
    ResponseEntity<Created> create(@RequestAttribute(AdminPrincipal.ATTRIBUTE) AdminPrincipal admin, @RequestBody JobBody body) {
        requireMerchantScope(admin);
        String name = name(body.name());
        long wage = wage(body.defaultWageCents() == null ? 0L : body.defaultWageCents());
        String currency = currency(body.defaultWageCurrency(), "USD");
        UUID id = UUID.randomUUID();
        try {
            db.sql("""
                    insert into job(id, merchant_id, name, tipped, is_manager, is_supervisor, boh, default_wage_cents,
                                    currency)
                    values (?, ?, ?, ?, ?, ?, ?, ?, ?)""")
                    .params(id, admin.merchantId(), name, flag(body.tipped()), flag(body.isManager()),
                            flag(body.isSupervisor()), flag(body.boh()), wage, currency).update();
        } catch (DuplicateKeyException e) {
            throw AdminDenied.conflict();
        }
        JobView after = own(admin, id, false);
        audit.record(new AuditLog.Entry(admin.merchantId(), null, AuditLog.Actor.user(admin.userId()), null, "JOB_CREATED",
                "job", id, null, after));
        return ResponseEntity.created(URI.create("/api/v1/admin/jobs/" + id)).eTag("0").body(new Created(id, 0));
    }

    @PatchMapping(path = "/admin/jobs/{id}", version = "1")
    @Transactional
    ResponseEntity<JobView> patch(@RequestAttribute(AdminPrincipal.ATTRIBUTE) AdminPrincipal admin, @PathVariable UUID id,
                                  @RequestHeader(name = "If-Match", required = false) @Nullable String ifMatch,
                                  @RequestBody JobBody body) {
        JobView before = editable(admin, id, ifMatch);
        String name = body.name() == null ? before.name() : name(body.name());
        long wage = body.defaultWageCents() == null ? before.defaultWageCents() : wage(body.defaultWageCents());
        String currency = currency(body.defaultWageCurrency(), before.defaultWageCurrency());
        try {
            db.sql("""
                    update job set name = ?, tipped = ?, is_manager = ?, is_supervisor = ?, boh = ?, default_wage_cents = ?, currency = ?,
                    version = version + 1 where id = ?""")
                    .params(name, or(body.tipped(), before.tipped()), or(body.isManager(), before.isManager()),
                            or(body.isSupervisor(), before.isSupervisor()), or(body.boh(), before.boh()), wage, currency, id)
                    .update();
        } catch (DataIntegrityViolationException e) {
            // a live name clash, or the database's FLSA and wage-floor rules (someone in an open pool, a cash wage)
            throw AdminDenied.conflict();
        }
        JobView after = own(admin, id, false);
        audit.record(new AuditLog.Entry(admin.merchantId(), null, AuditLog.Actor.user(admin.userId()), null, "JOB_CHANGED",
                "job", id, before, after));
        return ResponseEntity.ok().eTag(Long.toString(after.version())).body(after);
    }

    @PostMapping(path = "/admin/jobs/{id}/archive", version = "1")
    @Transactional
    ResponseEntity<Void> archive(@RequestAttribute(AdminPrincipal.ATTRIBUTE) AdminPrincipal admin, @PathVariable UUID id) {
        JobView j = own(admin, id, true);
        requireMerchantScope(admin);
        if (j.archived() || db.sql("select count(*) from employee_job where job_id = ? and ended_at is null").params(id)
                .query(Long.class).single() > 0) {
            throw AdminDenied.conflict();
        }
        db.sql("update job set archived_at = now(), version = version + 1 where id = ?").params(id).update();
        Map<String, Object> was = new LinkedHashMap<>();
        was.put("archived", false);
        audit.record(new AuditLog.Entry(admin.merchantId(), null, AuditLog.Actor.user(admin.userId()), null, "JOB_ARCHIVED",
                "job", id, was, Map.of("archived", true)));
        return ResponseEntity.ok().build();
    }

    // --- helpers ---

    private JobView own(AdminPrincipal admin, UUID id, boolean lock) {
        return db.sql(SELECT + " where id = ? and merchant_id = ?" + (lock ? " for update" : "")).params(id, admin.merchantId())
                .query((rs, n) -> view(rs)).optional().orElseThrow(AdminDenied::notFound);
    }

    /** 404, 428, 403, 409, 412, in that order. */
    private JobView editable(AdminPrincipal admin, UUID id, @Nullable String ifMatch) {
        JobView j = own(admin, id, true);
        if (ifMatch == null) {
            throw AdminDenied.preconditionRequired();
        }
        requireMerchantScope(admin);
        if (j.archived()) {
            throw AdminDenied.conflict();
        }
        if (CatalogItemsController.version(ifMatch) != j.version()) {
            throw AdminDenied.preconditionFailed();
        }
        return j;
    }

    private void requireMerchantScope(AdminPrincipal admin) {
        if (!access.at(admin, ScopeKind.MERCHANT, admin.merchantId()).contains(Permission.STAFF_MANAGE)) {
            throw AdminDenied.forbidden();
        }
    }

    private void requireAnyStaffManage(AdminPrincipal admin) {
        if (access.grants(admin.userId()).stream().noneMatch(g -> g.permissions().contains(Permission.STAFF_MANAGE))) {
            throw AdminDenied.forbidden();
        }
    }

    private static JobView view(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new JobView(rs.getObject("id", UUID.class), rs.getString("name"), rs.getBoolean("tipped"),
                rs.getBoolean("is_manager"), rs.getBoolean("is_supervisor"), rs.getBoolean("boh"),
                rs.getLong("default_wage_cents"), rs.getString("currency"), rs.getBoolean("archived"), rs.getLong("version"));
    }

    private static String name(@Nullable String raw) {
        String n = raw == null ? "" : raw.strip();
        if (n.isEmpty() || n.length() > 80) {
            throw AdminDenied.unprocessable();
        }
        return n;
    }

    /** An ISO-4217 code the database knows, or 422. */
    private String currency(@Nullable String raw, String current) {
        if (raw == null) {
            return current;
        }
        if (!raw.matches("[A-Z]{3}") || db.sql("select count(*) from currency where code = ?").params(raw).query(Long.class)
                .single() == 0) {
            throw AdminDenied.unprocessable();
        }
        return raw;
    }

    private static long wage(long cents) {
        if (cents < 0) {
            throw AdminDenied.unprocessable();
        }
        return cents;
    }

    private static boolean flag(@Nullable Boolean b) {
        return b != null && b;
    }

    private static boolean or(@Nullable Boolean b, boolean current) {
        return b == null ? current : b;
    }
}
