package com.squaretoast.kds;

import static com.squaretoast.testsupport.DeviceFixture.body;
import static org.assertj.core.api.Assertions.assertThat;

import com.squaretoast.testsupport.DeviceFixture;
import com.squaretoast.testsupport.DeviceFixture.Device;
import com.squaretoast.testsupport.MenuFixture;
import java.net.http.HttpResponse;
import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;

/** K6b (docs/plans/kds-ops.md): each kitchen screen keeps its own layout, density and contrast on the server. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
class KdsDisplayIT {

    @Container @ServiceConnection
    static final PostgreSQLContainer PG = new PostgreSQLContainer("postgres:17-alpine");

    @Autowired DataSource dataSource;
    @LocalServerPort int port;

    DeviceFixture d;
    UUID loc;
    Device kds;

    @BeforeEach
    void seed() {
        d = new DeviceFixture(dataSource, port);
        loc = new MenuFixture(dataSource, port).location();
        kds = d.enrolledDevice(loc);
    }

    private static String display(String layout, String density, boolean highContrast, long version) {
        return """
                {"layout":"%s","density":"%s","highContrast":%s,"version":%d}""".formatted(layout, density, highContrast, version);
    }

    @Test
    void aScreenWithNoSettingsGetsTheDefaults() {
        JsonNode s = body(d.kdsDisplay(kds.token()));
        assertThat(s.get("layout").asString()).isEqualTo("GRID");
        assertThat(s.get("density").asString()).isEqualTo("M");
        assertThat(s.get("highContrast").asBoolean()).isFalse();
        assertThat(s.get("version").asLong()).isZero();
    }

    @Test
    void savedSettingsComeBackWithTheNextVersion() {
        HttpResponse<String> put = d.putKdsDisplay(kds.token(), display("RAIL", "L", true, 0));
        assertThat(put.statusCode()).isEqualTo(200);
        assertThat(body(put).get("version").asLong()).isEqualTo(1);

        JsonNode s = body(d.kdsDisplay(kds.token()));
        assertThat(s.get("layout").asString()).isEqualTo("RAIL");
        assertThat(s.get("density").asString()).isEqualTo("L");
        assertThat(s.get("highContrast").asBoolean()).isTrue();
        assertThat(s.get("version").asLong()).isEqualTo(1);

        assertThat(d.putKdsDisplay(kds.token(), display("GRID", "S", false, 1)).statusCode()).isEqualTo(200);
        assertThat(body(d.kdsDisplay(kds.token())).get("density").asString()).isEqualTo("S");
    }

    @Test
    void anotherScreensSettingsAreUntouched() {
        Device other = d.enrolledDevice(loc);
        assertThat(d.putKdsDisplay(kds.token(), display("RAIL", "S", true, 0)).statusCode()).isEqualTo(200);

        JsonNode s = body(d.kdsDisplay(other.token()));
        assertThat(s.get("layout").asString()).isEqualTo("GRID");
        assertThat(s.get("version").asLong()).isZero();
    }

    @Test
    void aStaleVersionIsAConflictAndChangesNothing() {
        assertThat(d.putKdsDisplay(kds.token(), display("RAIL", "L", false, 0)).statusCode()).isEqualTo(200);

        HttpResponse<String> stale = d.putKdsDisplay(kds.token(), display("GRID", "S", true, 0));
        assertThat(stale.statusCode()).isEqualTo(409);
        assertThat(body(stale).get("error").asString()).isEqualTo("STALE_VERSION");
        assertThat(d.putKdsDisplay(kds.token(), display("GRID", "S", true, 5)).statusCode()).isEqualTo(409);

        JsonNode s = body(d.kdsDisplay(kds.token()));
        assertThat(s.get("layout").asString()).isEqualTo("RAIL");
        assertThat(s.get("version").asLong()).isEqualTo(1);
    }

    @Test
    void unknownValuesAreRejected() {
        assertThat(d.putKdsDisplay(kds.token(), display("TILES", "M", false, 0)).statusCode()).isEqualTo(400);
        assertThat(d.putKdsDisplay(kds.token(), display("GRID", "XL", false, 0)).statusCode()).isEqualTo(400);
        assertThat(d.putKdsDisplay(kds.token(), "{\"layout\":\"GRID\",\"density\":\"M\",\"highContrast\":false}").statusCode())
                .isEqualTo(400);
        assertThat(body(d.kdsDisplay(kds.token())).get("version").asLong()).isZero();
    }

    @Test
    void aRevokedOrMissingDeviceGets401() {
        assertThat(d.kdsDisplay(null).statusCode()).isEqualTo(401);
        assertThat(d.putKdsDisplay(null, display("RAIL", "M", false, 0)).statusCode()).isEqualTo(401);
        d.revoke(kds.id());
        assertThat(d.kdsDisplay(kds.token()).statusCode()).isEqualTo(401);
        assertThat(d.putKdsDisplay(kds.token(), display("RAIL", "M", false, 0)).statusCode()).isEqualTo(401);
    }
}
