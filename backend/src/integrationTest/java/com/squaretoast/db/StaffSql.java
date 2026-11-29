package com.squaretoast.db;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** Slice B9: plain-JDBC seeding of stores, jobs, people and pools, for database-level FLSA and wage tests. */
final class StaffSql {

    static final String CHECK_VIOLATION = "23514";

    private final PostgreSQLContainer pg;

    StaffSql(PostgreSQLContainer pg) {
        this.pg = pg;
    }

    UUID merchant() {
        UUID id = UUID.randomUUID();
        execUnchecked("insert into merchant(id, legal_name) values ('%s','Test Bistro')".formatted(id));
        return id;
    }

    UUID location(UUID merchant, String state, boolean tipCredit) {
        UUID id = UUID.randomUUID();
        execUnchecked("""
                insert into location(id, merchant_id, name, state_code, timezone, uses_tip_credit)
                values ('%s','%s','Main','%s','America/New_York',%s)""".formatted(id, merchant, state, tipCredit));
        return id;
    }

    UUID merchantOf(UUID location) {
        return UUID.fromString(single("select merchant_id from location where id = '" + location + "'"));
    }

    UUID job(UUID merchant, boolean tipped, boolean manager, boolean supervisor, boolean boh) {
        UUID id = UUID.randomUUID();
        execUnchecked("""
                insert into job(id, merchant_id, name, tipped, is_manager, is_supervisor, boh, default_wage_cents)
                values ('%s','%s','%s',%s,%s,%s,%s,0)""".formatted(id, merchant, "Job " + id, tipped, manager, supervisor, boh));
        return id;
    }

    UUID person(UUID merchant, int ownerBps, boolean ownerActive) {
        UUID id = UUID.randomUUID();
        execUnchecked("""
                insert into employee(id, merchant_id, display_name, owner_equity_bps, owner_active_mgmt)
                values ('%s','%s','Pat',%d,%s)""".formatted(id, merchant, ownerBps, ownerActive));
        return id;
    }

    /** An open assignment paying the store's full minimum wage. */
    UUID assign(UUID person, UUID job, UUID location) {
        return assign(person, job, location, "(select p.min_wage_cents from location l join state_compliance_profile p "
                + "on p.state_code = l.state_code where l.id = '" + location + "')");
    }

    UUID assign(UUID person, UUID job, UUID location, String wageSql) {
        UUID id = UUID.randomUUID();
        execUnchecked(assignSql(id, person, job, location, wageSql));
        return id;
    }

    static String assignSql(UUID id, UUID person, UUID job, UUID location, String wageSql) {
        return """
                insert into employee_job(id, employee_id, job_id, location_id, wage_cents, currency)
                values ('%s','%s','%s','%s',%s,'USD')""".formatted(id, person, job, location, wageSql);
    }

    /** One person with one job at {@code location}, as the old one-row employee was. */
    UUID employee(UUID location, boolean manager, boolean supervisor, int ownerBps, boolean ownerActive, boolean boh) {
        UUID merchant = merchantOf(location);
        UUID person = person(merchant, ownerBps, ownerActive);
        assign(person, job(merchant, false, manager, supervisor, boh), location);
        return person;
    }

    UUID tipPool(UUID loc) {
        UUID id = UUID.randomUUID();
        execUnchecked("""
                insert into tip_pool(id, location_id, period_start, period_end, distribution_basis)
                values ('%s','%s', now(), now() + interval '1 day', 'HOURS')""".formatted(id, loc));
        return id;
    }

    static String member(UUID pool, UUID emp) {
        return """
                insert into tip_pool_member(pool_id, employee_id, role_snapshot, is_manager_snapshot, is_supervisor_snapshot,
                  owner_equity_bps_snapshot, owner_active_mgmt_snapshot, boh_snapshot)
                values ('%s','%s','STAFF',false,false,0,false,false)""".formatted(pool, emp);
    }

    /** Sets {@code assignments} (e.g. "is_manager = true") on the job of the person's only assignment. */
    static String changeJobOf(UUID person, String assignments) {
        return "update job set " + assignments + " where id = (select job_id from employee_job where employee_id = '" + person + "')";
    }

    // --- JDBC ---

    Connection connect() throws SQLException {
        return DriverManager.getConnection(pg.getJdbcUrl(), pg.getUsername(), pg.getPassword());
    }

    void exec(String sql) throws SQLException {
        try (Connection c = connect(); Statement s = c.createStatement()) {
            s.execute(sql);
        }
    }

    void execUnchecked(String sql) {
        try {
            exec(sql);
        } catch (SQLException e) {
            throw new IllegalStateException(sql, e);
        }
    }

    void tx(String... sqls) throws SQLException {
        try (Connection c = connect()) {
            c.setAutoCommit(false);
            try (Statement s = c.createStatement()) {
                for (String sql : sqls) {
                    s.execute(sql);
                }
                c.commit();
            } catch (SQLException e) {
                c.rollback();
                throw e;
            }
        }
    }

    /** T1 runs {@code first} and holds its transaction while T2 runs {@code second}; then T1 commits. */
    void race(String first, String second) throws Exception {
        try (Connection t1 = connect()) {
            t1.setAutoCommit(false);
            try (Statement s = t1.createStatement()) {
                s.execute(first);
            }
            CompletableFuture<Void> t2 = CompletableFuture.runAsync(() -> {
                try {
                    tx(second);
                } catch (SQLException rejected) {
                    // either side may lose; the final state is what is asserted
                }
            });
            Thread.sleep(500);
            try {
                t1.commit();
            } catch (SQLException rejected) {
                t1.rollback();
            }
            t2.get(15, TimeUnit.SECONDS);
        }
    }

    void assertRejected(String sqlState, String... sqls) {
        assertThatThrownBy(() -> tx(sqls)).isInstanceOf(SQLException.class)
                .extracting(e -> ((SQLException) e).getSQLState()).isEqualTo(sqlState);
    }

    List<String> column(String sql) throws SQLException {
        List<String> out = new ArrayList<>();
        try (Connection c = connect(); Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            while (rs.next()) {
                out.add(rs.getString(1));
            }
        }
        return out;
    }

    String single(String sql) {
        try {
            List<String> rows = column(sql);
            if (rows.size() != 1) {
                throw new IllegalStateException(rows.size() + " rows: " + sql);
            }
            return rows.get(0);
        } catch (SQLException e) {
            throw new IllegalStateException(sql, e);
        }
    }
}
