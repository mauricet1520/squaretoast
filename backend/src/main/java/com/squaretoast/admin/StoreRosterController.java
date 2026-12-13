package com.squaretoast.admin;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RestController;

/**
 * Slice B19c: who works at one store now and which jobs the business has, so a shift lead can pick a person for a
 * missed shift and a tips manager can pick the jobs of a pool rule without STAFF_MANAGE. Names and job flags only,
 * never wages. Needs TIME_EDIT, TIPS_MANAGE or REPORTS_LABOR at the store; a store the caller cannot see is 404.
 */
@RestController
class StoreRosterController {

    record JobRef(UUID jobId, String name) {}

    record PersonView(UUID employeeId, String displayName, List<JobRef> jobs) {}

    record JobView(UUID jobId, String name, boolean tipped, boolean manager, boolean supervisor, boolean boh) {}

    record Roster(List<PersonView> people, List<JobView> jobs) {}

    private final JdbcClient db;
    private final AdminAccess access;

    StoreRosterController(JdbcClient db, AdminAccess access) {
        this.db = db;
        this.access = access;
    }

    @GetMapping(path = "/admin/stores/{id}/roster", version = "1")
    Roster roster(@RequestAttribute(AdminPrincipal.ATTRIBUTE) AdminPrincipal admin, @PathVariable UUID id) {
        Set<Permission> held = access.atVisibleStore(admin, id);
        if (!held.contains(Permission.TIME_EDIT) && !held.contains(Permission.TIPS_MANAGE)
                && !held.contains(Permission.REPORTS_LABOR)) {
            throw AdminDenied.forbidden();
        }
        record Row(UUID person, String name, UUID job, String jobName) {}
        List<Row> rows = db.sql("""
                select e.id, e.display_name, j.id, j.name from employee_job a
                join employee e on e.id = a.employee_id join job j on j.id = a.job_id
                where a.location_id = ? and a.ended_at is null and e.archived_at is null and j.archived_at is null
                  and e.merchant_id = ?
                order by lower(e.display_name), e.id, lower(j.name), j.id""")
                .params(id, admin.merchantId())
                .query((rs, n) -> new Row(rs.getObject(1, UUID.class), rs.getString(2), rs.getObject(3, UUID.class), rs.getString(4)))
                .list();
        Map<UUID, PersonView> people = new LinkedHashMap<>();
        for (Row r : rows) {
            people.computeIfAbsent(r.person(), p -> new PersonView(p, r.name(), new ArrayList<>())).jobs()
                    .add(new JobRef(r.job(), r.jobName()));
        }
        List<JobView> jobs = db.sql("""
                select id, name, tipped, is_manager, is_supervisor, boh from job
                where merchant_id = ? and archived_at is null order by lower(name), id""")
                .params(admin.merchantId())
                .query((rs, n) -> new JobView(rs.getObject(1, UUID.class), rs.getString(2), rs.getBoolean(3), rs.getBoolean(4),
                        rs.getBoolean(5), rs.getBoolean(6)))
                .list();
        return new Roster(List.copyOf(people.values()), jobs);
    }
}
