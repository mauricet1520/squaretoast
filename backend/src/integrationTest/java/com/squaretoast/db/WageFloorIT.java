package com.squaretoast.db;

import static com.squaretoast.db.StaffSql.CHECK_VIOLATION;

import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Slice B9: the database is the last wall for the wage floor. An open assignment pays at least the state minimum, or
 * the cash wage for a tipped job at a tip-credit store, and nothing may later flip a flag that leaves it below.
 */
@Testcontainers
class WageFloorIT {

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
    void triggerRefusesWageUnderFloor() throws Exception {
        UUID m = q.merchant();
        UUID credit = q.location(m, "MA", true); // MA: 1500 full, 675 cash
        UUID noCredit = q.location(m, "MA", false);
        UUID tipped = q.job(m, true, false, false, false);
        UUID plain = q.job(m, false, false, false, false);
        UUID pat = q.person(m, 0, false);

        q.assertRejected(CHECK_VIOLATION, StaffSql.assignSql(UUID.randomUUID(), pat, plain, credit, "1499"));
        q.assertRejected(CHECK_VIOLATION, StaffSql.assignSql(UUID.randomUUID(), pat, tipped, noCredit, "1499"));
        q.assertRejected(CHECK_VIOLATION, StaffSql.assignSql(UUID.randomUUID(), pat, tipped, credit, "674"));
        q.exec(StaffSql.assignSql(UUID.randomUUID(), pat, tipped, credit, "675"));
        UUID ok = q.assign(pat, plain, noCredit, "1500");
        q.assertRejected(CHECK_VIOLATION, "update employee_job set wage_cents = 1000 where id = '" + ok + "'");
        q.exec("update employee_job set ended_at = now() where id = '" + ok + "'");
        q.exec("update employee_job set wage_cents = 1000 where id = '" + ok + "'"); // ended rows are history
    }

    @Test
    void tipCreditOffRefusedWhileCashWageAssigned() throws Exception {
        UUID m = q.merchant();
        UUID loc = q.location(m, "MA", true);
        UUID cash = q.assign(q.person(m, 0, false), q.job(m, true, false, false, false), loc, "675");
        String off = "update location set uses_tip_credit = false where id = '" + loc + "'";
        q.assertRejected(CHECK_VIOLATION, off);
        q.exec("update employee_job set wage_cents = 1500 where id = '" + cash + "'");
        q.exec(off);
    }

    @Test
    void jobTippedOffRefusedWhileCashWageAssigned() throws Exception {
        UUID m = q.merchant();
        UUID loc = q.location(m, "MA", true);
        UUID job = q.job(m, true, false, false, false);
        UUID cash = q.assign(q.person(m, 0, false), job, loc, "675");
        String off = "update job set tipped = false where id = '" + job + "'";
        q.assertRejected(CHECK_VIOLATION, off);
        q.exec("update employee_job set wage_cents = 1500 where id = '" + cash + "'");
        q.exec(off);
    }
}
