package com.squaretoast.admin;

import static com.squaretoast.admin.StaffApi.json;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.squaretoast.admin.AdminFixture.Session;
import com.squaretoast.admin.AdminFixture.User;
import com.squaretoast.testsupport.DeviceFixture;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.dao.DataIntegrityViolationException;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * Slice B9: the server makes each PIN (6 random digits, unique in the business), shows it once, and keeps only a keyed
 * HMAC. A manager may reset a PIN only for someone who holds no rights the manager lacks.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
@ExtendWith(OutputCaptureExtension.class)
class PinIT {

    @Container @ServiceConnection
    static final PostgreSQLContainer PG = new PostgreSQLContainer("postgres:17-alpine");

    @Autowired DataSource dataSource;
    @LocalServerPort int port;

    AdminFixture a;
    StaffApi s;
    DeviceFixture d;
    UUID merchant;
    UUID east;
    UUID west;
    Session owner;
    UUID server;

    @BeforeEach
    void seed() {
        a = new AdminFixture(dataSource, port);
        s = new StaffApi(a);
        d = new DeviceFixture(dataSource, port);
        merchant = a.merchant();
        east = a.location(merchant);
        west = a.location(merchant);
        User o = a.user(merchant);
        a.grant(o, "OWNER", "MERCHANT", merchant);
        owner = a.session(o);
        server = s.job(owner, "Server", 900);
    }

    private Session sessionWith(String role, String scopeKind, UUID scopeId) {
        User u = a.user(merchant);
        a.grant(u, role, scopeKind, scopeId);
        return a.session(u);
    }

    @Test
    void pinHashedAndUniquePerMerchant() {
        Set<String> pins = new HashSet<>();
        for (int i = 0; i < 20; i++) {
            UUID e = s.employee(owner, "P" + i, server, east, null);
            String pin = s.pin(owner, e);
            assertThat(pin).matches("[0-9]{6}");
            pins.add(pin);
            byte[] stored = a.db.sql("select pin_hmac from employee where id = ?").params(e).query(byte[].class).single();
            assertThat(stored).hasSize(32).isNotEqualTo(pin.getBytes(StandardCharsets.US_ASCII))
                    .as("keyed, not a plain hash").isNotEqualTo(AdminFixture.sha256(pin));
        }
        assertThat(pins).as("unique in the business").hasSize(20);

        UUID first = s.employee(owner, "Dup", server, east, null);
        s.pin(owner, first);
        UUID second = s.employee(owner, "Dup2", server, east, null);
        assertThatThrownBy(() -> a.db.sql("update employee set pin_hmac = (select pin_hmac from employee where id = ?) where id = ?")
                .params(first, second).update()).as("the database refuses two people with one PIN")
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void manyPeopleWithoutPin() {
        UUID x = s.employee(owner, "X", server, east, null);
        UUID y = s.employee(owner, "Y", server, east, null);
        assertThat(a.count("select count(*) from employee where id in (?, ?) and pin_hmac is null", x, y)).isEqualTo(2);
        assertThat(json(s.getEmployee(owner, x)).get("hasPin").asBoolean()).isFalse();
    }

    @Test
    void pinShownOnceNoStoreAndNeverLogged(CapturedOutput output) {
        UUID pat = s.employee(owner, "Pat", server, east, null);
        HttpResponse<String> r = s.resetPin(owner, pat);
        assertThat(r.statusCode()).isEqualTo(200);
        String pin = json(r).get("pin").asString();
        assertThat(r.headers().firstValue("Cache-Control")).hasValueSatisfying(v -> assertThat(v).contains("no-store"));

        HttpResponse<String> got = s.getEmployee(owner, pat);
        assertThat(json(got).get("hasPin").asBoolean()).isTrue();
        assertThat(got.body()).doesNotContain(pin);
        List<String> audit = a.db.sql("""
                select coalesce(before::text, '') || coalesce(after::text, '') from audit_event
                where action = 'EMPLOYEE_PIN_RESET' and entity_id = ?""").params(pat).query(String.class).list();
        assertThat(audit).hasSize(1);
        assertThat(audit.get(0)).doesNotContain(pin);
        assertThat(output.getAll()).doesNotContain(pin);
    }

    @Test
    void newPinRevokesSessions() {
        UUID pat = s.employee(owner, "Pat", server, east, null);
        String device = d.enrolledDevice(east).token();
        String oldPin = s.pin(owner, pat);
        String token = s.staffToken(device, oldPin);
        assertThat(s.whoAmI(device, token).statusCode()).isEqualTo(200);

        String newPin = s.pin(owner, pat);
        assertThat(s.whoAmI(device, token).statusCode()).as("a new PIN ends every session").isEqualTo(401);
        if (!newPin.equals(oldPin)) {
            assertThat(s.signIn(device, oldPin).statusCode()).isEqualTo(401);
        }
        assertThat(s.signIn(device, newPin).statusCode()).isEqualTo(200);
    }

    @Test
    void gmCannotResetPinOfHigherPrivilegedPerson() {
        Session eastGm = sessionWith("GM", "LOCATION", east);

        User boss = a.user(merchant);
        a.grant(boss, "OWNER", "MERCHANT", merchant);
        UUID bossPerson = s.employee(owner, "Boss", server, east, null);
        s.linkUser(owner, bossPerson, boss);
        assertThat(s.resetPin(eastGm, bossPerson).statusCode()).as("the owner holds rights this GM lacks").isEqualTo(403);
        assertThat(s.resetPin(owner, bossPerson).statusCode()).isEqualTo(200);

        User lead = a.user(merchant);
        a.grant(lead, "SHIFT_LEAD", "LOCATION", east);
        UUID leadPerson = s.employee(owner, "Lead", server, east, null);
        s.linkUser(owner, leadPerson, lead);
        assertThat(s.resetPin(eastGm, leadPerson).statusCode()).as("a shift lead holds nothing a GM lacks").isEqualTo(200);

        User westGm = a.user(merchant);
        a.grant(westGm, "GM", "LOCATION", west);
        UUID westPerson = s.employee(owner, "West GM", server, east, null);
        s.assigned(owner, westPerson, server, west, null);
        s.linkUser(owner, westPerson, westGm);
        assertThat(s.resetPin(eastGm, westPerson).statusCode())
                .as("rights at a store this GM does not manage still count").isEqualTo(403);

        UUID plain = s.employee(owner, "Plain", server, east, null);
        assertThat(s.resetPin(eastGm, plain).statusCode()).as("no linked user: nothing to escalate to").isEqualTo(200);
    }
}
