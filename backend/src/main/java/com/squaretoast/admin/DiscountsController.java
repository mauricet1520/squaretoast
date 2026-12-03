package com.squaretoast.admin;

import com.squaretoast.device.DevicePrincipal;
import com.squaretoast.domain.discount.DiscountCalculator;
import java.net.URI;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.DayOfWeek;
import java.time.LocalTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/**
 * Slice B12a: discount rules owned by the business, a group or one store. MENU_EDIT at the owner scope changes a rule;
 * anyone with MENU_EDIT where the rule applies may read it. Live when saved: the POS reads the rules at its store from
 * {@code GET /device/discounts}. Edits need {@code If-Match}; archived rules are frozen. A comp is a 100% item discount
 * that always needs a manager. Every change is audited as {@code DISCOUNT_CHANGED}.
 */
@RestController
class DiscountsController {

    static final int MAX_NAME = 80;
    private static final Set<String> KINDS = Set.of("PCT", "AMOUNT", "OPEN_PCT", "OPEN_AMOUNT");
    private static final Set<String> APPLIES = Set.of("CHECK", "ITEM");

    record ScheduleBody(@Nullable List<String> days, @Nullable String start, @Nullable String end) {}

    record CreateRequest(@Nullable String name, @Nullable String kind, @Nullable Long pctPpm, @Nullable Long amountCents,
                         @Nullable Long maxPctPpm, @Nullable Long maxAmountCents, @Nullable String currency,
                         @Nullable String appliesTo, @Nullable Boolean comp, @Nullable Boolean needsApproval,
                         @Nullable List<UUID> itemIds, @Nullable ScheduleBody schedule, @Nullable String ownerScopeKind,
                         @Nullable UUID ownerScopeId) {}

    record PatchRequest(@Nullable String name, @Nullable Long pctPpm, @Nullable Long amountCents, @Nullable Long maxPctPpm,
                        @Nullable Long maxAmountCents, @Nullable Boolean needsApproval, @Nullable List<UUID> itemIds,
                        @Nullable ScheduleBody schedule) {}

    record Created(UUID id, long version) {}

    record ScheduleView(List<DayOfWeek> days, String start, String end) {}

    record DiscountView(UUID id, String name, String kind, @Nullable Long pctPpm, @Nullable Long amountCents,
                        @Nullable Long maxPctPpm, @Nullable Long maxAmountCents, @Nullable String currency, String appliesTo,
                        boolean comp, boolean needsApproval, List<UUID> itemIds, @Nullable ScheduleView schedule,
                        ScopeKind ownerScopeKind, UUID ownerScopeId, long version, boolean archived) {}

    record DeviceDiscountView(UUID id, String name, String kind, @Nullable Long pctPpm, @Nullable Long amountCents,
                              @Nullable Long maxPctPpm, @Nullable Long maxAmountCents, @Nullable String currency,
                              String appliesTo, boolean comp, boolean needsApproval, List<UUID> menuItemIds,
                              @Nullable ScheduleView schedule, long version) {}

    /** A rule's editable values; checked as a whole on create and after every patch. */
    private record Values(String name, String kind, @Nullable Long pctPpm, @Nullable Long amountCents,
                          @Nullable Long maxPctPpm, @Nullable Long maxAmountCents, @Nullable String currency,
                          String appliesTo, boolean comp, boolean needsApproval, @Nullable Integer days,
                          @Nullable LocalTime start, @Nullable LocalTime end) {}

    private record Rule(UUID id, ScopeKind ownerKind, UUID ownerId, Values values, long version, boolean archived) {}

    private final JdbcClient db;
    private final AdminAccess access;
    private final AuditLog audit;

    DiscountsController(JdbcClient db, AdminAccess access, AuditLog audit) {
        this.db = db;
        this.access = access;
        this.audit = audit;
    }

    @GetMapping(path = "/admin/discounts", version = "1")
    List<DiscountView> list(@RequestAttribute(AdminPrincipal.ATTRIBUTE) AdminPrincipal admin) {
        List<PermissionResolver.Grant> grants = access.grants(admin.userId());
        Set<UUID> editable = menuLocations(admin, grants);
        return db.sql(SELECT + " where merchant_id = ? and archived_at is null order by lower(name), id")
                .params(admin.merchantId()).query(DiscountsController::rule).list().stream()
                .filter(r -> visible(admin, grants, editable, r)).map(this::view).toList();
    }

    @GetMapping(path = "/admin/discounts/{id}", version = "1")
    ResponseEntity<DiscountView> get(@RequestAttribute(AdminPrincipal.ATTRIBUTE) AdminPrincipal admin, @PathVariable UUID id) {
        Rule r = own(admin, id, false);
        List<PermissionResolver.Grant> grants = access.grants(admin.userId());
        if (!visible(admin, grants, menuLocations(admin, grants), r)) {
            throw AdminDenied.forbidden();
        }
        return withTag(view(r));
    }

    @PostMapping(path = "/admin/discounts", version = "1")
    @Transactional
    ResponseEntity<Created> create(@RequestAttribute(AdminPrincipal.ATTRIBUTE) AdminPrincipal admin,
                                   @RequestBody CreateRequest body) {
        ScopeKind kind = CatalogItemsController.scopeKind(body.ownerScopeKind());
        UUID scopeId = body.ownerScopeId();
        if (scopeId == null) {
            throw AdminDenied.badRequest();
        }
        access.requireOwnScope(admin, kind, scopeId);
        if (!access.at(admin, kind, scopeId).contains(Permission.MENU_EDIT)) {
            throw AdminDenied.forbidden();
        }
        boolean comp = Boolean.TRUE.equals(body.comp());
        String ruleKind = comp ? "PCT" : Objects.requireNonNullElse(body.kind(), "");
        boolean amountKind = ruleKind.equals("AMOUNT") || ruleKind.equals("OPEN_AMOUNT");
        Values v = valid(new Values(CatalogItemsController.text(body.name(), MAX_NAME), ruleKind,
                comp ? Long.valueOf(DiscountCalculator.FULL_PPM) : body.pctPpm(), body.amountCents(), body.maxPctPpm(),
                body.maxAmountCents(), amountKind ? Objects.requireNonNullElse(body.currency(), "USD") : null,
                Objects.requireNonNullElse(body.appliesTo(), ""), comp,
                body.needsApproval() == null ? comp : body.needsApproval(), null, null, null), body.schedule());
        if (kind == ScopeKind.GROUP && access.groupArchived(scopeId)) {
            throw AdminDenied.conflict();
        }
        String currency = v.currency();
        if (currency != null) {
            if (db.sql("select count(*) from currency where code = ?").params(currency).query(Long.class).single() == 0) {
                throw AdminDenied.badRequest();
            }
            if (kind == ScopeKind.LOCATION && !currency.equals(locationCurrency(scopeId))) {
                throw AdminDenied.unprocessable();
            }
        }
        List<UUID> items = items(admin, v, body.itemIds());
        UUID id = UUID.randomUUID();
        db.sql("""
                insert into discount(id, merchant_id, owner_scope_kind, owner_scope_id, name, kind, pct_ppm, amount_cents,
                                     max_pct_ppm, max_amount_cents, currency, applies_to, comp, needs_approval,
                                     schedule_days, schedule_start, schedule_end)
                values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""")
                .params(java.util.Arrays.asList(id, admin.merchantId(), kind.name(), scopeId, v.name(), v.kind(),
                        v.pctPpm(), v.amountCents(),
                        v.maxPctPpm(), v.maxAmountCents(), v.currency(), v.appliesTo(), v.comp(), v.needsApproval(),
                        v.days(), v.start(), v.end()))
                .update();
        saveItems(id, items);
        Map<String, Object> after = describe(v, items);
        after.put("ownerScopeKind", kind);
        after.put("ownerScopeId", scopeId);
        audit.record(new AuditLog.Entry(admin.merchantId(), kind == ScopeKind.LOCATION ? scopeId : null,
                AuditLog.Actor.user(admin.userId()), null, "DISCOUNT_CHANGED", "discount", id, null, after));
        return ResponseEntity.created(URI.create("/api/v1/admin/discounts/" + id)).eTag("0").body(new Created(id, 0));
    }

    @PatchMapping(path = "/admin/discounts/{id}", version = "1")
    @Transactional
    ResponseEntity<DiscountView> patch(@RequestAttribute(AdminPrincipal.ATTRIBUTE) AdminPrincipal admin, @PathVariable UUID id,
                                       @RequestHeader(name = "If-Match", required = false) @Nullable String ifMatch,
                                       @RequestBody PatchRequest body) {
        Rule r = own(admin, id, true);
        if (ifMatch == null) {
            throw AdminDenied.preconditionRequired();
        }
        if (!access.at(admin, r.ownerKind(), r.ownerId()).contains(Permission.MENU_EDIT)) {
            throw AdminDenied.forbidden();
        }
        if (r.archived()) {
            throw AdminDenied.conflict();
        }
        if (CatalogItemsController.version(ifMatch) != r.version()) {
            throw AdminDenied.preconditionFailed();
        }
        Values was = r.values();
        Values v = valid(new Values(body.name() == null ? was.name() : CatalogItemsController.text(body.name(), MAX_NAME),
                was.kind(), body.pctPpm() == null ? was.pctPpm() : body.pctPpm(),
                body.amountCents() == null ? was.amountCents() : body.amountCents(),
                body.maxPctPpm() == null ? was.maxPctPpm() : body.maxPctPpm(),
                body.maxAmountCents() == null ? was.maxAmountCents() : body.maxAmountCents(), was.currency(), was.appliesTo(),
                was.comp(), body.needsApproval() == null ? was.needsApproval() : body.needsApproval(), was.days(), was.start(),
                was.end()), body.schedule());
        List<UUID> oldItems = itemIds(id);
        List<UUID> items = body.itemIds() == null ? oldItems : items(admin, v, body.itemIds());
        Map<String, Object> wasAll = describe(was, oldItems);
        Map<String, Object> nowAll = describe(v, items);
        Map<String, Object> before = new LinkedHashMap<>();
        Map<String, Object> after = new LinkedHashMap<>();
        for (String k : wasAll.keySet()) {
            if (!Objects.equals(wasAll.get(k), nowAll.get(k))) {
                before.put(k, wasAll.get(k));
                after.put(k, nowAll.get(k));
            }
        }
        if (after.isEmpty()) {
            return withTag(view(r));
        }
        db.sql("""
                update discount set name = ?, pct_ppm = ?, amount_cents = ?, max_pct_ppm = ?, max_amount_cents = ?,
                                    needs_approval = ?, schedule_days = ?, schedule_start = ?, schedule_end = ?,
                                    version = version + 1
                where id = ? and version = ?""")
                .params(java.util.Arrays.asList(v.name(), v.pctPpm(), v.amountCents(), v.maxPctPpm(),
                        v.maxAmountCents(), v.needsApproval(), v.days(),
                        v.start(), v.end(), id, r.version()))
                .update();
        if (!items.equals(oldItems)) {
            db.sql("delete from discount_item where discount_id = ?").params(id).update();
            saveItems(id, items);
        }
        audit.record(new AuditLog.Entry(admin.merchantId(), locationOf(r), AuditLog.Actor.user(admin.userId()), null,
                "DISCOUNT_CHANGED", "discount", id, before, after));
        return withTag(view(own(admin, id, false)));
    }

    @PostMapping(path = "/admin/discounts/{id}/archive", version = "1")
    @Transactional
    ResponseEntity<Void> archive(@RequestAttribute(AdminPrincipal.ATTRIBUTE) AdminPrincipal admin, @PathVariable UUID id) {
        Rule r = own(admin, id, true);
        if (!access.at(admin, r.ownerKind(), r.ownerId()).contains(Permission.MENU_EDIT)) {
            throw AdminDenied.forbidden();
        }
        int archived = db.sql("update discount set archived_at = now(), version = version + 1 where id = ? and archived_at is null")
                .params(id).update();
        if (archived == 1) {
            audit.record(new AuditLog.Entry(admin.merchantId(), locationOf(r), AuditLog.Actor.user(admin.userId()), null,
                    "DISCOUNT_CHANGED", "discount", id, null, Map.of("archived", true)));
        }
        return ResponseEntity.noContent().build();
    }

    /** The live rules a POS may use at its store; amount rules only in the store's currency. */
    @GetMapping(path = "/device/discounts", version = "1")
    List<DeviceDiscountView> forDevice(@RequestAttribute(DevicePrincipal.ATTRIBUTE) DevicePrincipal device) {
        UUID store = device.locationId();
        String currency = locationCurrency(store);
        Set<UUID> groups = access.groupsOf(store);
        return db.sql(SELECT + " where merchant_id = (select merchant_id from location where id = ?) and archived_at is null"
                        + " order by lower(name), id")
                .params(store).query(DiscountsController::rule).list().stream()
                .filter(r -> covers(r, store, groups))
                .filter(r -> r.values().currency() == null || currency.equals(r.values().currency()))
                .map(r -> {
                    Values v = r.values();
                    List<UUID> menuItems = db.sql("""
                            select p.store_row_id from discount_item d
                            join catalog_publication p on p.catalog_kind = 'ITEM' and p.catalog_id = d.catalog_item_id
                                                      and p.location_id = ?
                            where d.discount_id = ? order by p.store_row_id""")
                            .params(store, r.id()).query(UUID.class).list();
                    return new DeviceDiscountView(r.id(), v.name(), v.kind(), v.pctPpm(), v.amountCents(), v.maxPctPpm(),
                            v.maxAmountCents(), v.currency(), v.appliesTo(), v.comp(), v.needsApproval(), menuItems,
                            schedule(v), r.version());
                })
                .toList();
    }

    // ------------------------------------------------------------------ checks

    /** 400 unless the values make one well-formed rule. The schedule, when given, replaces the old one. */
    private static Values valid(Values v, @Nullable ScheduleBody schedule) {
        if (!KINDS.contains(v.kind()) || !APPLIES.contains(v.appliesTo())) {
            throw AdminDenied.badRequest();
        }
        boolean ok = switch (v.kind()) {
            case "PCT" -> ppm(v.pctPpm()) && v.amountCents() == null && v.maxPctPpm() == null && v.maxAmountCents() == null;
            case "AMOUNT" -> positive(v.amountCents()) && v.pctPpm() == null && v.maxPctPpm() == null && v.maxAmountCents() == null;
            case "OPEN_PCT" -> ppm(v.maxPctPpm()) && v.pctPpm() == null && v.amountCents() == null && v.maxAmountCents() == null;
            default -> positive(v.maxAmountCents()) && v.pctPpm() == null && v.amountCents() == null && v.maxPctPpm() == null;
        };
        if (!ok) {
            throw AdminDenied.badRequest();
        }
        if (v.comp() && (!v.appliesTo().equals("ITEM") || !v.needsApproval()
                || !Objects.equals(v.pctPpm(), DiscountCalculator.FULL_PPM))) {
            throw AdminDenied.badRequest();
        }
        String currency = v.currency();
        if (currency != null && !currency.matches("[A-Z]{3}")) {
            throw AdminDenied.badRequest();
        }
        if (schedule == null) {
            return v;
        }
        int days = 0;
        for (String d : Objects.requireNonNullElse(schedule.days(), List.<String>of())) {
            try {
                days |= 1 << (DayOfWeek.valueOf(d).getValue() - 1);
            } catch (IllegalArgumentException | NullPointerException e) {
                throw AdminDenied.badRequest();
            }
        }
        LocalTime start = time(schedule.start());
        LocalTime end = time(schedule.end());
        if (start.equals(end)) {
            throw AdminDenied.badRequest();
        }
        return new Values(v.name(), v.kind(), v.pctPpm(), v.amountCents(), v.maxPctPpm(), v.maxAmountCents(), v.currency(),
                v.appliesTo(), v.comp(), v.needsApproval(), days, start, end);
    }

    private static boolean ppm(@Nullable Long p) {
        return p != null && p >= 1 && p <= DiscountCalculator.FULL_PPM;
    }

    private static boolean positive(@Nullable Long c) {
        return c != null && c > 0;
    }

    private static LocalTime time(@Nullable String raw) {
        if (raw == null) {
            throw AdminDenied.badRequest();
        }
        try {
            return LocalTime.parse(raw);
        } catch (DateTimeParseException e) {
            throw AdminDenied.badRequest();
        }
    }

    /** The listed items, deduplicated; each must be one of the business's catalog items. Only item rules list items. */
    private List<UUID> items(AdminPrincipal admin, Values v, @Nullable List<UUID> ids) {
        if (ids == null || ids.isEmpty()) {
            return List.of();
        }
        if (!v.appliesTo().equals("ITEM")) {
            throw AdminDenied.badRequest();
        }
        List<UUID> out = new ArrayList<>(new java.util.TreeSet<>(ids));
        long found = db.sql("select count(*) from catalog_item where merchant_id = ? and id = any(?::uuid[])")
                .params(admin.merchantId(), out.stream().map(UUID::toString).toArray(String[]::new)).query(Long.class).single();
        if (found != out.size()) {
            throw AdminDenied.unprocessable();
        }
        return out;
    }

    private void saveItems(UUID id, List<UUID> items) {
        for (UUID item : items) {
            db.sql("insert into discount_item(discount_id, catalog_item_id) values (?, ?)").params(id, item).update();
        }
    }

    private List<UUID> itemIds(UUID id) {
        return db.sql("select catalog_item_id from discount_item where discount_id = ? order by catalog_item_id")
                .params(id).query(UUID.class).list();
    }

    // ------------------------------------------------------------------ scope

    private Rule own(AdminPrincipal admin, UUID id, boolean lock) {
        return db.sql(SELECT + " where id = ? and merchant_id = ?" + (lock ? " for update" : ""))
                .params(id, admin.merchantId()).query(DiscountsController::rule).optional()
                .orElseThrow(AdminDenied::notFound);
    }

    /** MENU_EDIT at the rule's owner scope, or at a store where the rule applies. */
    private boolean visible(AdminPrincipal admin, List<PermissionResolver.Grant> grants, Set<UUID> editable, Rule r) {
        if (access.at(grants, admin, r.ownerKind(), r.ownerId()).contains(Permission.MENU_EDIT)) {
            return true;
        }
        for (UUID l : editable) {
            if (covers(r, l, access.groupsOf(l))) {
                return true;
            }
        }
        return false;
    }

    private Set<UUID> menuLocations(AdminPrincipal admin, List<PermissionResolver.Grant> grants) {
        Set<UUID> out = new HashSet<>();
        for (UUID l : db.sql("select id from location where merchant_id = ?").params(admin.merchantId()).query(UUID.class).list()) {
            if (access.at(grants, admin, ScopeKind.LOCATION, l).contains(Permission.MENU_EDIT)) {
                out.add(l);
            }
        }
        return out;
    }

    private static boolean covers(Rule r, UUID store, Set<UUID> storeGroups) {
        return switch (r.ownerKind()) {
            case MERCHANT -> true; // the store is already known to be the rule's business
            case GROUP -> storeGroups.contains(r.ownerId());
            case LOCATION -> r.ownerId().equals(store);
        };
    }

    private String locationCurrency(UUID locationId) {
        return db.sql("select currency from location where id = ?").params(locationId).query(String.class).single();
    }

    private static @Nullable UUID locationOf(Rule r) {
        return r.ownerKind() == ScopeKind.LOCATION ? r.ownerId() : null;
    }

    // ------------------------------------------------------------------ views

    private static final String SELECT = """
            select id, owner_scope_kind, owner_scope_id, name, kind, pct_ppm, amount_cents, max_pct_ppm, max_amount_cents,
                   currency, applies_to, comp, needs_approval, schedule_days, schedule_start, schedule_end, version,
                   archived_at is not null as archived
            from discount""";

    private static Rule rule(ResultSet rs, int n) throws SQLException {
        Values v = new Values(rs.getString("name"), rs.getString("kind"), rs.getObject("pct_ppm", Long.class),
                rs.getObject("amount_cents", Long.class), rs.getObject("max_pct_ppm", Long.class),
                rs.getObject("max_amount_cents", Long.class), rs.getString("currency"), rs.getString("applies_to"),
                rs.getBoolean("comp"), rs.getBoolean("needs_approval"), rs.getObject("schedule_days", Integer.class),
                rs.getObject("schedule_start", LocalTime.class), rs.getObject("schedule_end", LocalTime.class));
        return new Rule(rs.getObject("id", UUID.class), ScopeKind.valueOf(rs.getString("owner_scope_kind")),
                rs.getObject("owner_scope_id", UUID.class), v, rs.getLong("version"), rs.getBoolean("archived"));
    }

    private static List<DayOfWeek> dayList(int days) {
        List<DayOfWeek> out = new ArrayList<>();
        for (DayOfWeek d : DayOfWeek.values()) {
            if ((days & (1 << (d.getValue() - 1))) != 0) {
                out.add(d);
            }
        }
        return out;
    }

    private static @Nullable ScheduleView schedule(Values v) {
        Integer days = v.days();
        LocalTime start = v.start();
        LocalTime end = v.end();
        if (days == null || start == null || end == null) {
            return null;
        }
        return new ScheduleView(dayList(days), start.toString(), end.toString());
    }

    private DiscountView view(Rule r) {
        Values v = r.values();
        return new DiscountView(r.id(), v.name(), v.kind(), v.pctPpm(), v.amountCents(), v.maxPctPpm(), v.maxAmountCents(),
                v.currency(), v.appliesTo(), v.comp(), v.needsApproval(), itemIds(r.id()), schedule(v), r.ownerKind(),
                r.ownerId(), r.version(), r.archived());
    }

    private static Map<String, Object> describe(Values v, List<UUID> items) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("name", v.name());
        out.put("kind", v.kind());
        out.put("pctPpm", v.pctPpm());
        out.put("amountCents", v.amountCents());
        out.put("maxPctPpm", v.maxPctPpm());
        out.put("maxAmountCents", v.maxAmountCents());
        out.put("currency", v.currency());
        out.put("appliesTo", v.appliesTo());
        out.put("comp", v.comp());
        out.put("needsApproval", v.needsApproval());
        out.put("itemIds", items);
        out.put("schedule", schedule(v));
        return out;
    }

    private static ResponseEntity<DiscountView> withTag(DiscountView v) {
        return ResponseEntity.ok().eTag(Long.toString(v.version())).body(v);
    }
}
