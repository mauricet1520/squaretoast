package com.squaretoast.db;

import static com.squaretoast.db.StaffSql.CHECK_VIOLATION;
import static com.squaretoast.db.StaffSql.changeJobOf;
import static com.squaretoast.db.StaffSql.member;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Slice B9: FLSA pool eligibility is judged on the person's open jobs at the pool's store. Any manager or supervisor
 * job there bars them (the safe reading of the DOL rule); a manager job at another store does not. The database
 * refuses any change that would leave someone ineligible inside an open pool.
 */
@Testcontainers
class TipEligibilityIT {

    @Container
    static final PostgreSQLContainer PG = new PostgreSQLContainer("postgres:17-alpine");

    static StaffSql q;

    @BeforeAll
    static void migrate() {
        Flyway.configure().dataSource(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword())
                .locations("classpath:db/migration").load().migrate();
        q = new StaffSql(PG);
    }

    @Test
    void managerJobAtPoolStoreBars() {
        UUID m = q.merchant();
        UUID loc = q.location(m, "MA", false);
        UUID pool = q.tipPool(loc);
        q.assertRejected(CHECK_VIOLATION, member(pool, q.employee(loc, true, false, 0, false, false)));
        q.assertRejected(CHECK_VIOLATION, member(pool, q.employee(loc, false, true, 0, false, false)));
        q.assertRejected(CHECK_VIOLATION, member(pool, q.employee(loc, false, false, 2000, true, false)));
        q.execUnchecked(member(pool, q.employee(loc, false, false, 0, false, false)));
    }

    @Test
    void managerJobAtOtherStoreDoesNotBar() {
        UUID m = q.merchant();
        UUID here = q.location(m, "MA", false);
        UUID there = q.location(m, "MA", false);
        UUID pat = q.person(m, 0, false);
        q.assign(pat, q.job(m, true, false, false, false), here);
        q.assign(pat, q.job(m, false, true, false, false), there);
        q.execUnchecked(member(q.tipPool(here), pat));
        q.assertRejected(CHECK_VIOLATION, member(q.tipPool(there), pat));
    }

    @Test
    void twoJobsSameStoreManagerAndServerBars() {
        UUID m = q.merchant();
        UUID loc = q.location(m, "MA", false);
        UUID pat = q.person(m, 0, false);
        q.assign(pat, q.job(m, true, false, false, false), loc);
        q.assign(pat, q.job(m, false, true, false, false), loc);
        q.assertRejected(CHECK_VIOLATION, member(q.tipPool(loc), pat));
    }

    @Test
    void personWithNoJobAtThePoolStoreIsRefused() {
        UUID m = q.merchant();
        UUID here = q.location(m, "MA", false);
        UUID pat = q.employee(q.location(m, "MA", false), false, false, 0, false, false);
        q.assertRejected(CHECK_VIOLATION, member(q.tipPool(here), pat));
        UUID stranger = q.employee(q.location(q.merchant(), "MA", false), false, false, 0, false, false);
        q.assertRejected(CHECK_VIOLATION, member(q.tipPool(here), stranger));
    }

    @Test
    void bohJobBarsAtTipCreditStore() {
        UUID m = q.merchant();
        UUID credit = q.location(m, "MA", true);
        UUID noCredit = q.location(m, "MA", false);
        UUID cook = q.person(m, 0, false);
        UUID boh = q.job(m, false, false, false, true);
        q.assign(cook, boh, credit);
        q.assign(cook, boh, noCredit);
        q.assertRejected(CHECK_VIOLATION, member(q.tipPool(credit), cook));
        q.execUnchecked(member(q.tipPool(noCredit), cook));
        q.assertRejected(CHECK_VIOLATION, "update location set uses_tip_credit = true where id = '" + noCredit + "'");
    }

    @Test
    void jobFlagChangeRefusedWhileInOpenPool() throws Exception {
        UUID m = q.merchant();
        UUID loc = q.location(m, "MA", true);
        UUID pool = q.tipPool(loc);
        UUID pat = q.employee(loc, false, false, 0, false, false);
        q.exec(member(pool, pat));
        q.assertRejected(CHECK_VIOLATION, changeJobOf(pat, "is_manager = true"));
        q.assertRejected(CHECK_VIOLATION, changeJobOf(pat, "is_supervisor = true"));
        q.assertRejected(CHECK_VIOLATION, changeJobOf(pat, "boh = true"));
        q.assertRejected(CHECK_VIOLATION, StaffSql.assignSql(UUID.randomUUID(), pat, q.job(m, false, true, false, false), loc,
                "1500"));
        q.exec(changeJobOf(pat, "name = 'Renamed'"));
        q.exec("update tip_pool set closed_at = now() where id = '" + pool + "'");
        q.exec(changeJobOf(pat, "is_manager = true"));
    }

    @Test
    void ownerActiveMgmtChangeRefusedInOpenPool() throws Exception {
        UUID loc = q.location(q.merchant(), "MA", false);
        UUID pool = q.tipPool(loc);
        UUID pat = q.employee(loc, false, false, 2500, false, false);
        q.exec(member(pool, pat));
        q.assertRejected(CHECK_VIOLATION, "update employee set owner_active_mgmt = true where id = '" + pat + "'");
        q.exec("update employee set display_name = 'Pat R.' where id = '" + pat + "'");
    }

    @Test
    void endAssignmentInOpenPoolRefused() throws Exception {
        UUID loc = q.location(q.merchant(), "MA", false);
        UUID pool = q.tipPool(loc);
        UUID pat = q.employee(loc, false, false, 0, false, false);
        q.exec(member(pool, pat));
        String where = " where employee_id = '" + pat + "'";
        q.assertRejected(CHECK_VIOLATION, "update employee_job set ended_at = now()" + where);
        q.assertRejected(CHECK_VIOLATION, "update employee_job set location_id = '" + q.location(q.merchant(), "MA", false) + "'" + where);
        q.exec("update tip_pool set closed_at = now() where id = '" + pool + "'");
        q.exec("update employee_job set ended_at = now()" + where);
    }

    @Test
    void concurrentPromotionAndJoinCannotBothWin() throws Exception {
        UUID loc = q.location(q.merchant(), "MA", false);
        UUID pool = q.tipPool(loc);
        UUID pat = q.employee(loc, false, false, 0, false, false);
        q.race(member(pool, pat), changeJobOf(pat, "is_manager = true"));
        assertThat(q.column("""
                select m.employee_id from tip_pool_member m
                join employee_job a on a.employee_id = m.employee_id and a.location_id = '%s' and a.ended_at is null
                join job j on j.id = a.job_id
                where m.pool_id = '%s' and j.is_manager""".formatted(loc, pool))).isEmpty();

        UUID pool2 = q.tipPool(loc);
        UUID sam = q.employee(loc, false, false, 0, false, false);
        UUID managerJob = q.job(q.merchantOf(loc), false, true, false, false);
        q.race(member(pool2, sam), StaffSql.assignSql(UUID.randomUUID(), sam, managerJob, loc, "1500"));
        assertThat(q.column("""
                select m.employee_id from tip_pool_member m
                join employee_job a on a.employee_id = m.employee_id and a.location_id = '%s' and a.ended_at is null
                join job j on j.id = a.job_id
                where m.pool_id = '%s' and j.is_manager""".formatted(loc, pool2))).isEmpty();
    }

    // --- B11: a pool for a past day is judged on the jobs held that day, not today ---

    private static UUID pastPool(UUID loc) {
        UUID id = UUID.randomUUID();
        q.execUnchecked("""
                insert into tip_pool(id, location_id, period_start, period_end, distribution_basis)
                values ('%s','%s', now() - interval '3 days', now() - interval '2 days', 'HOURS')""".formatted(id, loc));
        return id;
    }

    private static void held(UUID assignment, String startedAgo, @org.jspecify.annotations.Nullable String endedAgo) {
        q.execUnchecked("update employee_job set started_at = now() - interval '%s', ended_at = %s where id = '%s'"
                .formatted(startedAgo, endedAgo == null ? "null" : "now() - interval '" + endedAgo + "'", assignment));
    }

    @Test
    void personWhoLeftAfterTheDayIsStillEligible() {
        UUID m = q.merchant();
        UUID loc = q.location(m, "MA", false);
        UUID pat = q.person(m, 0, false);
        held(q.assign(pat, q.job(m, true, false, false, false), loc), "10 days", "1 day");
        q.execUnchecked(member(pastPool(loc), pat));
    }

    @Test
    void jobStartedAfterTheDayDoesNotCount() {
        UUID m = q.merchant();
        UUID loc = q.location(m, "MA", false);
        UUID pat = q.person(m, 0, false);
        held(q.assign(pat, q.job(m, true, false, false, false), loc), "1 day", null);
        q.assertRejected(CHECK_VIOLATION, member(pastPool(loc), pat));
    }

    @Test
    void managerJobHeldThatDayBarsEvenIfEndedSince() {
        UUID m = q.merchant();
        UUID loc = q.location(m, "MA", false);
        UUID pat = q.person(m, 0, false);
        held(q.assign(pat, q.job(m, true, false, false, false), loc), "10 days", null);
        held(q.assign(pat, q.job(m, false, true, false, false), loc), "10 days", "1 day");
        q.assertRejected(CHECK_VIOLATION, member(pastPool(loc), pat));
    }
}
