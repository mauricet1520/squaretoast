package com.squaretoast.kds;

import com.squaretoast.device.DevicePrincipal;
import java.util.Optional;
import java.util.Set;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * K6b: the calling kitchen screen's own layout, density and contrast. Only ever the caller's row; {@code version}
 * guards against two tabs on one device overwriting each other.
 */
@RestController
class KdsDisplayController {

    record DisplayView(String layout, String density, boolean highContrast, long version) {}

    record DisplayRequest(@Nullable String layout, @Nullable String density, @Nullable Boolean highContrast,
                          @Nullable Long version) {}

    record Problem(String error) {}

    static final DisplayView DEFAULTS = new DisplayView("GRID", "M", false, 0);

    private static final Set<String> LAYOUTS = Set.of("GRID", "RAIL");
    private static final Set<String> DENSITIES = Set.of("S", "M", "L");

    private final JdbcClient db;

    KdsDisplayController(JdbcClient db) {
        this.db = db;
    }

    @GetMapping(path = "/kds/display", version = "1")
    DisplayView display(@RequestAttribute(DevicePrincipal.ATTRIBUTE) DevicePrincipal device) {
        return db.sql("select layout, density, high_contrast, version from kds_device_display where device_id = ?")
                .params(device.deviceId())
                .query((rs, n) -> new DisplayView(rs.getString(1), rs.getString(2), rs.getBoolean(3), rs.getLong(4)))
                .optional()
                .orElse(DEFAULTS);
    }

    /** Saves when {@code version} is the one stored (0 when none is); 409 STALE_VERSION otherwise. */
    @PutMapping(path = "/kds/display", version = "1")
    ResponseEntity<?> save(@RequestAttribute(DevicePrincipal.ATTRIBUTE) DevicePrincipal device, @RequestBody DisplayRequest req) {
        String layout = req.layout();
        String density = req.density();
        Boolean highContrast = req.highContrast();
        Long version = req.version();
        if (layout == null || !LAYOUTS.contains(layout) || density == null || !DENSITIES.contains(density)
                || highContrast == null || version == null || version < 0) {
            return ResponseEntity.badRequest().build();
        }
        Optional<Long> saved = version == 0
                ? db.sql("""
                        insert into kds_device_display(device_id, layout, density, high_contrast, version)
                        values (?, ?, ?, ?, 1) on conflict (device_id) do nothing returning version""")
                        .params(device.deviceId(), layout, density, highContrast)
                        .query(Long.class).optional()
                : db.sql("""
                        update kds_device_display set layout = ?, density = ?, high_contrast = ?, version = version + 1
                        where device_id = ? and version = ? returning version""")
                        .params(layout, density, highContrast, device.deviceId(), version)
                        .query(Long.class).optional();
        return saved.<ResponseEntity<?>>map(v -> ResponseEntity.ok(new DisplayView(layout, density, highContrast, v)))
                .orElseGet(() -> ResponseEntity.status(HttpStatus.CONFLICT).body(new Problem("STALE_VERSION")));
    }
}
