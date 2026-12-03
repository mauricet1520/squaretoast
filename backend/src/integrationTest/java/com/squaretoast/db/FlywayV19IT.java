package com.squaretoast.db;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Slice B9: V19 turns each old one-store employee row into a person with one job assignment. Jobs come from distinct
 * (role, flags); a name used twice gets a suffix. Nobody is paid a guessed cash wage: the backfill pays the state's
 * full minimum and flags the row for review.
 */
@Testcontainers
class FlywayV19IT {

    @Container
    static final PostgreSQLContainer PG = new PostgreSQLContainer("postgres:17-alpine");

    static StaffSql q;
    static UUID merchant;
    static UUID creditStore;
    static UUID plainServer;
    static UUID managerServer;
    static UUID cook;

    private static Flyway flyway(String target) {
        return Flyway.configure().dataSource(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword())
                .locations("classpath:db/migration").target(target).load();
    }

    @BeforeAll
    static void migrateAcrossV19() {
        flyway("18").migrate();
        q = new StaffSql(PG);
        merchant = q.merchant();
        creditStore = q.location(merchant, "MA", true);
        UUID other = q.location(merchant, "CA", false);
        plainServer = oldEmployee(creditStore, "Server", false, false);
        managerServer = oldEmployee(other, "Server", true, false); // same name, other flags
        cook = oldEmployee(other, "Cook", false, true);
        flyway("latest").migrate();
    }

    private static UUID oldEmployee(UUID loc, String role, boolean manager, boolean boh) {
        UUID id = UUID.randomUUID();
        q.execUnchecked("""
                insert into employee(id, location_id, display_name, role, is_manager, is_supervisor, owner_equity_bps, owner_active_mgmt, boh)
                values ('%s','%s','Pat','%s',%s,false,0,false,%s)""".formatted(id, loc, role, manager, boh));
        return id;
    }

    @Test
    void backfillPaysAtLeastFullMinimumWage() throws Exception {
        assertThat(q.column("""
                select a.id from employee_job a join location l on l.id = a.location_id
                join state_compliance_profile p on p.state_code = l.state_code
                where a.wage_cents < p.min_wage_cents or not a.wage_needs_review""")).isEmpty();
        assertThat(q.single("select count(*) from employee_job where ended_at is null")).isEqualTo("3");
        assertThat(q.single("select wage_cents from employee_job where employee_id = '" + plainServer + "'"))
                .as("MA full minimum, even at a tip-credit store").isEqualTo("1500");
        assertThat(q.single("select count(*) from employee where merchant_id = '" + merchant + "'")).isEqualTo("3");
        assertThat(q.column("""
                select column_name from information_schema.columns where table_name = 'employee'
                and column_name in ('location_id', 'role', 'is_manager', 'is_supervisor', 'boh')""")).isEmpty();
    }

    @Test
    void backfillSplitsSameNamedJobs() throws Exception {
        assertThat(q.column("select name from job where merchant_id = '" + merchant + "' order by name"))
                .containsExactly("Cook", "Server", "Server (2)");
        assertThat(q.single("""
                select j.is_manager from job j join employee_job a on a.job_id = j.id where a.employee_id = '%s'"""
                .formatted(managerServer))).isEqualTo("t");
        assertThat(q.single("""
                select j.boh from job j join employee_job a on a.job_id = j.id where a.employee_id = '%s'"""
                .formatted(cook))).isEqualTo("t");
        assertThat(q.single("select count(*) from job where tipped")).as("tipped is never guessed").isEqualTo("0");
    }
}
