package com.squaretoast.admin;

import com.squaretoast.kds.KdsTimerDefaults;
import com.squaretoast.kds.SpeedOfService;
import com.squaretoast.kds.SpeedReport;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * K11 (docs/plans/kds-ops.md §10.9): a store's kitchen settings in the back office. Capacity, timer thresholds and
 * printers need LOCATION_EDIT; the speed report needs REPORTS_SALES. A store the caller cannot see is 404 before any
 * 403. A capacity change reaches online quotes through the K9 publisher (a changed quote is published within 5 s).
 */
@RestController
class KitchenAdminController {

    static final int MAX_WARN_S = 7200;
    static final int MAX_LATE_S = 14400;
    static final int MAX_QUOTE_MIN = 240;
    static final Duration MAX_REPORT_RANGE = Duration.ofDays(92);
    private static final Set<String> MODES = Set.of("ALWAYS", "FALLBACK", "OFF");
    private static final Set<Integer> WIDTHS = Set.of(32, 42, 48);
    private static final int MAX_PRINTERS = 20;

    record StationTimes(@Nullable UUID stationId, @Nullable Integer warnAfterS, @Nullable Integer lateAfterS) {}

    record KitchenRequest(@Nullable Integer itemsPer15m, @Nullable Integer ordersPer15m, @Nullable Integer baseQuoteMin,
                          @Nullable Integer warnAfterS, @Nullable Integer lateAfterS, @Nullable List<StationTimes> stations) {}

    record StationView(UUID stationId, int warnAfterS, int lateAfterS) {}

    record KitchenView(@Nullable Integer itemsPer15m, @Nullable Integer ordersPer15m, int baseQuoteMin, int warnAfterS,
                       int lateAfterS, List<StationView> stations, long version) {}

    record PrinterRequest(@Nullable String name, @Nullable String host, @Nullable Integer port, @Nullable Integer width,
                          @Nullable String mode, @Nullable UUID stationId) {}

    record PrinterView(UUID id, String name, String host, int port, int width, String mode, @Nullable UUID stationId,
                       long version) {}

    record Created(UUID id, long version) {}

    private record Printer(String name, String host, int port, int width, String mode, @Nullable UUID stationId) {}

    private final JdbcClient db;
    private final AdminAccess access;
    private final AuditLog audit;
    private final SpeedOfService speed;

    KitchenAdminController(JdbcClient db, AdminAccess access, AuditLog audit, SpeedOfService speed) {
        this.db = db;
        this.access = access;
        this.audit = audit;
        this.speed = speed;
    }

    // --- K11b: capacity and timer thresholds ---

    @GetMapping(path = "/admin/locations/{location}/kitchen", version = "1")
    @Transactional(readOnly = true)
    ResponseEntity<KitchenView> kitchen(@RequestAttribute(AdminPrincipal.ATTRIBUTE) AdminPrincipal admin,
                                        @PathVariable UUID location) {
        require(admin, location, Permission.LOCATION_EDIT);
        KitchenView v = load(location);
        return ResponseEntity.ok().eTag(Long.toString(v.version())).body(v);
    }

    @PutMapping(path = "/admin/locations/{location}/kitchen", version = "1")
    @Transactional
    ResponseEntity<KitchenView> saveKitchen(@RequestAttribute(AdminPrincipal.ATTRIBUTE) AdminPrincipal admin,
                                            @PathVariable UUID location,
                                            @RequestHeader(name = "If-Match", required = false) @Nullable String ifMatch,
                                            @RequestBody KitchenRequest body) {
        require(admin, location, Permission.LOCATION_EDIT);
        if (ifMatch == null) {
            throw AdminDenied.preconditionRequired();
        }
        Integer items = optionalCap(body.itemsPer15m());
        Integer orders = optionalCap(body.ordersPer15m());
        int quote = within(body.baseQuoteMin(), 1, MAX_QUOTE_MIN);
        int warn = within(body.warnAfterS(), 1, MAX_WARN_S);
        int late = within(body.lateAfterS(), warn + 1, MAX_LATE_S);
        List<StationView> stations = new ArrayList<>();
        Set<UUID> seen = new HashSet<>();
        List<StationTimes> wanted = body.stations();
        for (StationTimes s : wanted == null ? List.<StationTimes>of() : wanted) {
            UUID station = s.stationId();
            if (station == null || !seen.add(station)) {
                throw AdminDenied.badRequest();
            }
            int sw = within(s.warnAfterS(), 1, MAX_WARN_S);
            stations.add(new StationView(station, sw, within(s.lateAfterS(), sw + 1, MAX_LATE_S)));
        }
        for (StationView s : stations) {
            if (!stationAt(s.stationId(), location)) {
                throw AdminDenied.unprocessable();
            }
        }

        long expected = CatalogItemsController.version(ifMatch);
        long current = db.sql("select version from kitchen_capacity where location_id = ? for update").params(location)
                .query(Long.class).optional().orElse(0L);
        if (expected != current) {
            throw AdminDenied.preconditionFailed();
        }
        KitchenView before = load(location);
        Optional<Long> saved = db.sql("""
                insert into kitchen_capacity(location_id, items_per_15m, orders_per_15m, base_quote_min, version)
                values (?, ?, ?, ?, 1)
                on conflict (location_id) do update set items_per_15m = excluded.items_per_15m,
                    orders_per_15m = excluded.orders_per_15m, base_quote_min = excluded.base_quote_min,
                    version = kitchen_capacity.version + 1
                where kitchen_capacity.version = ?
                returning version""")
                .params(Arrays.asList(location, items, orders, quote, current)).query(Long.class).optional();
        if (saved.isEmpty()) {
            throw AdminDenied.preconditionFailed(); // a concurrent first save
        }
        db.sql("delete from kds_alert_policy where location_id = ?").params(location).update();
        db.sql("insert into kds_alert_policy(location_id, station_id, warn_after_s, late_after_s) values (?, null, ?, ?)")
                .params(location, warn, late).update();
        for (StationView s : stations) {
            db.sql("insert into kds_alert_policy(location_id, station_id, warn_after_s, late_after_s) values (?, ?, ?, ?)")
                    .params(location, s.stationId(), s.warnAfterS(), s.lateAfterS()).update();
        }
        KitchenView after = load(location);
        audit.record(new AuditLog.Entry(admin.merchantId(), location, AuditLog.Actor.user(admin.userId()), null,
                "KITCHEN_SETTINGS_UPDATED", "kitchen_settings", location, before, after));
        return ResponseEntity.ok().eTag(Long.toString(after.version())).body(after);
    }

    private KitchenView load(UUID location) {
        record Cap(@Nullable Integer items, @Nullable Integer orders, int quote, long version) {}
        Cap cap = db.sql("select items_per_15m, orders_per_15m, base_quote_min, version from kitchen_capacity where location_id = ?")
                .params(location)
                .query((rs, n) -> new Cap(rs.getObject(1, Integer.class), rs.getObject(2, Integer.class), rs.getInt(3), rs.getLong(4)))
                .optional().orElse(new Cap(null, null, 15, 0));
        int[] own = db.sql("select warn_after_s, late_after_s from kds_alert_policy where location_id = ? and station_id is null")
                .params(location).query((rs, n) -> new int[] {rs.getInt(1), rs.getInt(2)}).optional()
                .orElse(new int[] {KdsTimerDefaults.WARN_S, KdsTimerDefaults.LATE_S});
        List<StationView> stations = db.sql("""
                select station_id, warn_after_s, late_after_s from kds_alert_policy
                where location_id = ? and station_id is not null order by station_id""")
                .params(location)
                .query((rs, n) -> new StationView(rs.getObject(1, UUID.class), rs.getInt(2), rs.getInt(3)))
                .list();
        return new KitchenView(cap.items(), cap.orders(), cap.quote(), own[0], own[1], stations, cap.version());
    }

    // --- K11c: printers ---

    @GetMapping(path = "/admin/locations/{location}/printers", version = "1")
    @Transactional(readOnly = true)
    List<PrinterView> printers(@RequestAttribute(AdminPrincipal.ATTRIBUTE) AdminPrincipal admin, @PathVariable UUID location) {
        require(admin, location, Permission.LOCATION_EDIT);
        return db.sql("""
                select id, name, host, port, width, mode, station_id, version from kitchen_printer
                where location_id = ? order by name, id""")
                .params(location)
                .query((rs, n) -> new PrinterView(rs.getObject("id", UUID.class), rs.getString("name"), rs.getString("host"),
                        rs.getInt("port"), rs.getInt("width"), rs.getString("mode"), rs.getObject("station_id", UUID.class),
                        rs.getLong("version")))
                .list();
    }

    @PostMapping(path = "/admin/locations/{location}/printers", version = "1")
    @Transactional
    ResponseEntity<Created> addPrinter(@RequestAttribute(AdminPrincipal.ATTRIBUTE) AdminPrincipal admin,
                                       @PathVariable UUID location, @RequestBody PrinterRequest body) {
        require(admin, location, Permission.LOCATION_EDIT);
        Printer p = printer(body, location);
        // Lock the store row so two adds at once cannot both pass the cap.
        db.sql("select id from location where id = ? for update").params(location).query().listOfRows();
        long count = db.sql("select count(*) from kitchen_printer where location_id = ?").params(location)
                .query(Long.class).single();
        if (count >= MAX_PRINTERS) {
            throw AdminDenied.unprocessable();
        }
        UUID id = UUID.randomUUID();
        try {
            db.sql("""
                    insert into kitchen_printer(id, location_id, station_id, name, host, port, width, mode)
                    values (?, ?, ?, ?, ?, ?, ?, ?)""")
                    .params(Arrays.asList(id, location, p.stationId(), p.name(), p.host(), p.port(), p.width(), p.mode())).update();
        } catch (DuplicateKeyException e) {
            throw AdminDenied.conflict(); // another printer at this store has the name
        }
        audit.record(new AuditLog.Entry(admin.merchantId(), location, AuditLog.Actor.user(admin.userId()), null,
                "KITCHEN_PRINTER_ADDED", "kitchen_printer", id, null, p));
        return ResponseEntity.created(URI.create("/api/v1/admin/locations/" + location + "/printers/" + id)).eTag("0")
                .body(new Created(id, 0));
    }

    @PutMapping(path = "/admin/locations/{location}/printers/{id}", version = "1")
    @Transactional
    ResponseEntity<PrinterView> changePrinter(@RequestAttribute(AdminPrincipal.ATTRIBUTE) AdminPrincipal admin,
                                              @PathVariable UUID location, @PathVariable UUID id,
                                              @RequestHeader(name = "If-Match", required = false) @Nullable String ifMatch,
                                              @RequestBody PrinterRequest body) {
        require(admin, location, Permission.LOCATION_EDIT);
        PrinterView before = ownPrinter(location, id);
        if (ifMatch == null) {
            throw AdminDenied.preconditionRequired();
        }
        Printer p = printer(body, location);
        if (CatalogItemsController.version(ifMatch) != before.version()) {
            throw AdminDenied.preconditionFailed();
        }
        try {
            db.sql("""
                    update kitchen_printer set station_id = ?, name = ?, host = ?, port = ?, width = ?, mode = ?,
                        version = version + 1 where id = ? and version = ?""")
                    .params(Arrays.asList(p.stationId(), p.name(), p.host(), p.port(), p.width(), p.mode(), id, before.version()))
                    .update();
        } catch (DuplicateKeyException e) {
            throw AdminDenied.conflict(); // another printer at this store has the name
        }
        PrinterView after = ownPrinter(location, id);
        audit.record(new AuditLog.Entry(admin.merchantId(), location, AuditLog.Actor.user(admin.userId()), null,
                "KITCHEN_PRINTER_CHANGED", "kitchen_printer", id, before, after));
        return ResponseEntity.ok().eTag(Long.toString(after.version())).body(after);
    }

    @DeleteMapping(path = "/admin/locations/{location}/printers/{id}", version = "1")
    @Transactional
    ResponseEntity<Void> removePrinter(@RequestAttribute(AdminPrincipal.ATTRIBUTE) AdminPrincipal admin,
                                       @PathVariable UUID location, @PathVariable UUID id) {
        require(admin, location, Permission.LOCATION_EDIT);
        PrinterView before = ownPrinter(location, id);
        db.sql("delete from kitchen_printer where id = ?").params(id).update();
        audit.record(new AuditLog.Entry(admin.merchantId(), location, AuditLog.Actor.user(admin.userId()), null,
                "KITCHEN_PRINTER_REMOVED", "kitchen_printer", id, before, null));
        return ResponseEntity.noContent().build();
    }

    private PrinterView ownPrinter(UUID location, UUID id) {
        return db.sql("""
                select id, name, host, port, width, mode, station_id, version from kitchen_printer
                where id = ? and location_id = ? for update""")
                .params(id, location)
                .query((rs, n) -> new PrinterView(rs.getObject("id", UUID.class), rs.getString("name"), rs.getString("host"),
                        rs.getInt("port"), rs.getInt("width"), rs.getString("mode"), rs.getObject("station_id", UUID.class),
                        rs.getLong("version")))
                .optional().orElseThrow(AdminDenied::notFound);
    }

    private Printer printer(PrinterRequest b, UUID location) {
        String rawName = b.name();
        String rawHost = b.host();
        Integer rawPort = b.port();
        Integer rawWidth = b.width();
        String rawMode = b.mode();
        String name = rawName == null ? "" : rawName.strip();
        String host = rawHost == null ? "" : rawHost.strip();
        int port = rawPort == null ? 9100 : rawPort;
        int width = rawWidth == null ? 42 : rawWidth;
        String mode = rawMode == null ? "" : rawMode;
        if (name.isEmpty() || name.length() > 60 || !LanHost.isLocal(host) || port < 1 || port > 65535
                || !WIDTHS.contains(width) || !MODES.contains(mode)) {
            throw AdminDenied.badRequest();
        }
        UUID station = b.stationId();
        if (station != null && !stationAt(station, location)) {
            throw AdminDenied.unprocessable();
        }
        return new Printer(name, host, port, width, mode, station);
    }

    // --- K11d: speed of service ---

    @GetMapping(path = "/admin/locations/{location}/kitchen/speed", version = "1")
    @Transactional(readOnly = true)
    SpeedReport speed(@RequestAttribute(AdminPrincipal.ATTRIBUTE) AdminPrincipal admin, @PathVariable UUID location,
                      @RequestParam String from, @RequestParam String to) {
        require(admin, location, Permission.REPORTS_SALES);
        Instant f;
        Instant t;
        try {
            f = Instant.parse(from);
            t = Instant.parse(to);
        } catch (DateTimeParseException e) {
            throw AdminDenied.badRequest();
        }
        if (!t.isAfter(f) || Duration.between(f, t).compareTo(MAX_REPORT_RANGE) > 0) {
            throw AdminDenied.badRequest();
        }
        return speed.report(location, f, t);
    }

    // --- shared ---

    private void require(AdminPrincipal admin, UUID location, Permission needed) {
        if (!access.atVisibleStore(admin, location).contains(needed)) {
            throw AdminDenied.forbidden();
        }
    }

    private boolean stationAt(UUID station, UUID location) {
        return db.sql("select count(*) from kds_station where id = ? and location_id = ?").params(station, location)
                .query(Long.class).single() == 1;
    }

    /** Null is "no limit"; otherwise at least 1. */
    private static @Nullable Integer optionalCap(@Nullable Integer v) {
        if (v != null && v < 1) {
            throw AdminDenied.badRequest();
        }
        return v;
    }

    private static int within(@Nullable Integer v, int min, int max) {
        if (v == null || v < min || v > max) {
            throw AdminDenied.badRequest();
        }
        return v;
    }
}
