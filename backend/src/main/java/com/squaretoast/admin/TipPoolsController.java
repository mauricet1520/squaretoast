package com.squaretoast.admin;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Slice B11: a store's tip-pool rule.
 * <ul>
 *   <li>Changing it needs TIPS_MANAGE at the store; reading it needs TIPS_MANAGE or REPORTS_LABOR. A store the caller
 *       has no grant over is 404.</li>
 *   <li>FLSA: a manager or supervisor job never receives. At a tip-credit store only tipped, front-of-house jobs may.</li>
 *   <li>A change is a new row, never an edit, so a closed pool keeps pointing at the rule it used. Audited.</li>
 * </ul>
 */
@RestController
class TipPoolsController {

    static final int MAX_POINTS = 1000;

    record PolicyJob(@Nullable UUID jobId, @Nullable Integer points) {}

    record PolicyBody(@Nullable String basis, @Nullable List<PolicyJob> jobs) {}

    record JobView(UUID jobId, String name, int points) {}

    record PolicyView(UUID id, UUID locationId, String basis, List<JobView> jobs) {}

    private record JobFacts(UUID merchantId, boolean tipped, boolean manager, boolean supervisor, boolean boh) {}

    private final JdbcClient db;
    private final AdminAccess access;
    private final AuditLog audit;

    TipPoolsController(JdbcClient db, AdminAccess access, AuditLog audit) {
        this.db = db;
        this.access = access;
        this.audit = audit;
    }

    @GetMapping(path = "/admin/tip-policy", version = "1")
    PolicyView policy(@RequestAttribute(AdminPrincipal.ATTRIBUTE) AdminPrincipal admin, @RequestParam UUID location) {
        Set<Permission> held = access.atVisibleStore(admin, location);
        if (!held.contains(Permission.TIPS_MANAGE) && !held.contains(Permission.REPORTS_LABOR)) {
            throw AdminDenied.forbidden();
        }
        UUID id = currentPolicy(location);
        if (id == null) {
            throw AdminDenied.notFound();
        }
        return view(id);
    }

    @PutMapping(path = "/admin/tip-policy", version = "1")
    @Transactional
    ResponseEntity<PolicyView> setPolicy(@RequestAttribute(AdminPrincipal.ATTRIBUTE) AdminPrincipal admin,
                                         @RequestParam UUID location, @RequestBody PolicyBody body) {
        if (!access.atVisibleStore(admin, location).contains(Permission.TIPS_MANAGE)) {
            throw AdminDenied.forbidden();
        }
        String basis = body.basis();
        List<PolicyJob> jobs = body.jobs();
        if (basis == null || !(basis.equals("HOURS") || basis.equals("POINTS")) || jobs == null || jobs.isEmpty()) {
            throw AdminDenied.unprocessable();
        }
        // the store row FOR UPDATE: two changes at once, or a change racing a switch to tip credit, run one at a time
        boolean tipCredit = db.sql("select uses_tip_credit from location where id = ? for update").params(location)
                .query(Boolean.class).single();
        Set<UUID> seen = new HashSet<>();
        for (PolicyJob j : jobs) {
            UUID jobId = j.jobId();
            Integer points = j.points();
            if (jobId == null || points == null || points < 1 || points > MAX_POINTS || !seen.add(jobId)) {
                throw AdminDenied.unprocessable();
            }
            JobFacts f = db.sql("select merchant_id, tipped, is_manager, is_supervisor, boh from job where id = ?").params(jobId)
                    .query((rs, n) -> new JobFacts(rs.getObject(1, UUID.class), rs.getBoolean(2), rs.getBoolean(3),
                            rs.getBoolean(4), rs.getBoolean(5)))
                    .optional().orElseThrow(AdminDenied::unprocessable);
            if (!f.merchantId().equals(admin.merchantId()) || f.manager() || f.supervisor()
                    || (tipCredit && (f.boh() || !f.tipped()))) {
                throw AdminDenied.unprocessable();
            }
        }
        UUID before = currentPolicy(location);
        UUID id = UUID.randomUUID();
        db.sql("insert into tip_policy(id, location_id, basis, created_by) values (?, ?, ?, ?)")
                .params(id, location, basis, admin.userId()).update();
        for (PolicyJob j : jobs) {
            db.sql("insert into tip_policy_job(policy_id, job_id, points) values (?, ?, ?)")
                    .params(java.util.Arrays.asList(id, j.jobId(), j.points())).update();
        }
        PolicyView after = view(id);
        audit.record(new AuditLog.Entry(admin.merchantId(), location, AuditLog.Actor.user(admin.userId()), null,
                "TIP_POLICY_CHANGED", "tip_policy", id, before == null ? null : fields(view(before)), fields(after)));
        return ResponseEntity.ok(after);
    }

    private @Nullable UUID currentPolicy(UUID location) {
        return db.sql("select id from tip_policy where location_id = ? order by created_at desc, id desc limit 1")
                .params(location).query(UUID.class).optional().orElse(null);
    }

    private PolicyView view(UUID id) {
        record Head(UUID location, String basis) {}
        Head h = db.sql("select location_id, basis from tip_policy where id = ?").params(id)
                .query((rs, n) -> new Head(rs.getObject(1, UUID.class), rs.getString(2))).single();
        List<JobView> jobs = db.sql("""
                select p.job_id, j.name, p.points from tip_policy_job p join job j on j.id = p.job_id
                where p.policy_id = ? order by j.name, p.job_id""").params(id)
                .query((rs, n) -> new JobView(rs.getObject(1, UUID.class), rs.getString(2), rs.getInt(3))).list();
        return new PolicyView(id, h.location(), h.basis(), jobs);
    }

    private static Map<String, Object> fields(PolicyView v) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("basis", v.basis());
        m.put("jobs", v.jobs().stream().map(j -> Map.of("jobId", j.jobId().toString(), "points", j.points())).toList());
        return m;
    }
}
