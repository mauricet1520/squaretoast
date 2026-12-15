package com.squaretoast.admin;

import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Slice B19d: reads the append-only audit log, newest first. Needs {@code AUDIT_READ}: business-wide it sees every
 * event; at a group or store it sees only events filed under its stores (events with no store are business-wide only).
 * Wages in before/after are removed unless the reader has {@code WAGE_EDIT} where the event happened, and owner details
 * unless the reader has business-wide {@code STAFF_MANAGE}, matching what the Staff and Jobs pages show. Not itself audited.
 */
@RestController
class AuditController {

    static final int DEFAULT_LIMIT = 50;
    static final int MAX_LIMIT = 200;
    private static final Set<String> WAGE_KEYS = Set.of("wageCents", "defaultWageCents");
    private static final Set<String> OWNER_KEYS = Set.of("ownerEquityBps", "ownerActiveMgmt");
    private static final JsonMapper JSON = JsonMapper.builder().build();

    record ActorView(String kind, UUID id, @Nullable String name) {}

    record ApproverView(UUID id, @Nullable String name) {}

    record EventView(UUID id, Instant at, String action, String entityKind, @Nullable UUID entityId, @Nullable UUID locationId,
                     @Nullable ActorView actor, @Nullable ApproverView approver, @Nullable JsonNode before,
                     @Nullable JsonNode after, @Nullable UUID requestId) {}

    record Page(List<EventView> events, @Nullable String next) {}

    private record Cursor(Instant at, UUID id) {}

    private record Row(UUID id, Instant at, String action, String entityKind, @Nullable UUID entityId,
                       @Nullable UUID locationId, @Nullable UUID userId, @Nullable String userName, @Nullable UUID employeeId,
                       @Nullable String employeeName, @Nullable UUID deviceId, @Nullable UUID approverId,
                       @Nullable String approverName, @Nullable String before, @Nullable String after, @Nullable UUID requestId) {}

    private final JdbcClient db;
    private final AdminAccess access;

    AuditController(JdbcClient db, AdminAccess access) {
        this.db = db;
        this.access = access;
    }

    @GetMapping(path = "/admin/audit", version = "1")
    Page read(@RequestAttribute(AdminPrincipal.ATTRIBUTE) AdminPrincipal admin,
              @RequestParam(required = false) @Nullable String from, @RequestParam(required = false) @Nullable String to,
              @RequestParam(required = false) @Nullable String entityKind,
              @RequestParam(required = false) @Nullable String entityId,
              @RequestParam(required = false) @Nullable String actorUserId,
              @RequestParam(required = false) @Nullable String locationId,
              @RequestParam(required = false) @Nullable String before,
              @RequestParam(required = false) @Nullable String limit) {
        List<PermissionResolver.Grant> grants = access.grants(admin.userId());
        if (grants.stream().noneMatch(g -> g.permissions().contains(Permission.AUDIT_READ))) {
            throw AdminDenied.forbidden();
        }
        Set<Permission> business = access.at(grants, admin, ScopeKind.MERCHANT, admin.merchantId());
        boolean allStores = business.contains(Permission.AUDIT_READ);
        boolean businessWages = business.contains(Permission.WAGE_EDIT);
        boolean ownerDetails = business.contains(Permission.STAFF_MANAGE);
        List<UUID> stores = db.sql("select id from location where merchant_id = ?").params(admin.merchantId())
                .query(UUID.class).list();
        Set<UUID> readable = stores.stream()
                .filter(l -> allStores || access.at(grants, admin, ScopeKind.LOCATION, l).contains(Permission.AUDIT_READ))
                .collect(Collectors.toSet());
        Set<UUID> wageStores = stores.stream()
                .filter(l -> businessWages || access.at(grants, admin, ScopeKind.LOCATION, l).contains(Permission.WAGE_EDIT))
                .collect(Collectors.toSet());

        int n = limit(limit);
        StringBuilder where = new StringBuilder("e.merchant_id = ?");
        List<Object> params = new ArrayList<>(List.of(admin.merchantId()));
        if (!allStores) {
            where.append(" and e.location_id = any(?)");
            params.add(readable.toArray(new UUID[0]));
        }
        UUID store = uuid(locationId);
        if (store != null) {
            if (!readable.contains(store)) {
                throw AdminDenied.forbidden();
            }
            where.append(" and e.location_id = ?");
            params.add(store);
        }
        Instant fromAt = instant(from);
        if (fromAt != null) {
            where.append(" and e.at >= ?");
            params.add(Timestamp.from(fromAt));
        }
        Instant toAt = instant(to);
        if (toAt != null) {
            where.append(" and e.at < ?");
            params.add(Timestamp.from(toAt));
        }
        if (entityKind != null && !entityKind.isEmpty()) {
            where.append(" and e.entity_kind = ?");
            params.add(entityKind);
        }
        UUID entity = uuid(entityId);
        if (entity != null) {
            where.append(" and e.entity_id = ?");
            params.add(entity);
        }
        UUID actor = uuid(actorUserId);
        if (actor != null) {
            where.append(" and e.actor_user_id = ?");
            params.add(actor);
        }
        Cursor c = cursor(before);
        if (c != null) {
            where.append(" and (e.at, e.id) < (?, ?)");
            params.add(Timestamp.from(c.at()));
            params.add(c.id());
        }
        params.add(n + 1);

        List<Row> rows = db.sql("""
                select e.id, e.at, e.action, e.entity_kind, e.entity_id, e.location_id,
                       e.actor_user_id, u.display_name as user_name, e.actor_employee_id, emp.display_name as employee_name,
                       e.actor_device_id, e.approver_user_id, ap.display_name as approver_name,
                       e.before::text as before_json, e.after::text as after_json, e.request_id
                from audit_event e
                left join app_user u on u.id = e.actor_user_id and u.merchant_id = e.merchant_id
                left join employee emp on emp.id = e.actor_employee_id and emp.merchant_id = e.merchant_id
                left join app_user ap on ap.id = e.approver_user_id and ap.merchant_id = e.merchant_id
                where %s order by e.at desc, e.id desc limit ?""".formatted(where))
                .params(params)
                .query((rs, i) -> new Row(rs.getObject("id", UUID.class), rs.getTimestamp("at").toInstant(),
                        rs.getString("action"), rs.getString("entity_kind"), rs.getObject("entity_id", UUID.class),
                        rs.getObject("location_id", UUID.class), rs.getObject("actor_user_id", UUID.class),
                        rs.getString("user_name"), rs.getObject("actor_employee_id", UUID.class), rs.getString("employee_name"),
                        rs.getObject("actor_device_id", UUID.class), rs.getObject("approver_user_id", UUID.class),
                        rs.getString("approver_name"), rs.getString("before_json"), rs.getString("after_json"),
                        rs.getObject("request_id", UUID.class)))
                .list();

        boolean more = rows.size() > n;
        List<Row> page = more ? rows.subList(0, n) : rows;
        List<EventView> events = page.stream().map(r -> {
            UUID loc = r.locationId();
            boolean wages = loc == null ? businessWages : wageStores.contains(loc);
            return new EventView(r.id(), r.at(), r.action(), r.entityKind(), r.entityId(), loc, actor(r),
                    r.approverId() == null ? null : new ApproverView(r.approverId(), r.approverName()),
                    payload(r.before(), wages, ownerDetails), payload(r.after(), wages, ownerDetails), r.requestId());
        }).toList();
        String next = more ? encode(page.get(page.size() - 1)) : null;
        return new Page(events, next);
    }

    private static @Nullable ActorView actor(Row r) {
        if (r.userId() != null) {
            return new ActorView("USER", r.userId(), r.userName());
        }
        if (r.employeeId() != null) {
            return new ActorView("EMPLOYEE", r.employeeId(), r.employeeName());
        }
        if (r.deviceId() != null) {
            return new ActorView("DEVICE", r.deviceId(), null);
        }
        return null;
    }

    private static @Nullable JsonNode payload(@Nullable String json, boolean wages, boolean ownerDetails) {
        if (json == null) {
            return null;
        }
        JsonNode node = JSON.readTree(json);
        strip(node, wages, ownerDetails);
        return node;
    }

    /** Removes hidden keys at any depth. */
    private static void strip(JsonNode node, boolean wages, boolean ownerDetails) {
        if (node instanceof ObjectNode o) {
            List<String> drop = new ArrayList<>();
            for (String k : o.propertyNames()) {
                if ((!wages && WAGE_KEYS.contains(k)) || (!ownerDetails && OWNER_KEYS.contains(k))) {
                    drop.add(k);
                }
            }
            drop.forEach(o::remove);
            o.values().forEach(v -> strip(v, wages, ownerDetails));
        } else if (node.isArray()) {
            node.forEach(v -> strip(v, wages, ownerDetails));
        }
    }

    private static int limit(@Nullable String s) {
        if (s == null || s.isEmpty()) {
            return DEFAULT_LIMIT;
        }
        try {
            int n = Integer.parseInt(s);
            if (n < 1 || n > MAX_LIMIT) {
                throw AdminDenied.badRequest();
            }
            return n;
        } catch (NumberFormatException e) {
            throw AdminDenied.badRequest();
        }
    }

    private static @Nullable UUID uuid(@Nullable String s) {
        if (s == null || s.isEmpty()) {
            return null;
        }
        try {
            return UUID.fromString(s);
        } catch (IllegalArgumentException e) {
            throw AdminDenied.badRequest();
        }
    }

    private static @Nullable Instant instant(@Nullable String s) {
        if (s == null || s.isEmpty()) {
            return null;
        }
        try {
            return Instant.parse(s);
        } catch (DateTimeParseException e) {
            throw AdminDenied.badRequest();
        }
    }

    private static String encode(Row r) {
        String raw = r.at().toString() + "|" + r.id();
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
    }

    private static @Nullable Cursor cursor(@Nullable String s) {
        if (s == null || s.isEmpty()) {
            return null;
        }
        try {
            String raw = new String(Base64.getUrlDecoder().decode(s), StandardCharsets.UTF_8);
            int bar = raw.indexOf('|');
            if (bar < 0) {
                throw AdminDenied.badRequest();
            }
            return new Cursor(Instant.parse(raw.substring(0, bar)), UUID.fromString(raw.substring(bar + 1)));
        } catch (IllegalArgumentException | DateTimeParseException e) {
            throw AdminDenied.badRequest();
        }
    }
}
