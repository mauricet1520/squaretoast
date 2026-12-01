package com.squaretoast.admin;

import java.net.URI;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Slice B5: catalog items owned by the business, a group or one store. MENU_EDIT at the owner scope changes an item;
 * any price change also needs PRICE_EDIT where the price applies (the owner scope for base and level prices, the
 * location for an override). Edits need {@code If-Match}. Foreign ids are 404 before any 403. Archived items are frozen.
 */
@RestController
class CatalogItemsController {

    static final int MAX_NAME = 120;
    static final int MAX_TAX_CATEGORY = 40;
    private static final Set<String> TEMPS = Set.of("HOT", "COLD", "NA");

    record CreateRequest(@Nullable String name, @Nullable String taxCategory, @Nullable String temp,
                         @Nullable Integer defaultCourse, @Nullable Long basePriceCents, @Nullable String currency,
                         @Nullable String ownerScopeKind, @Nullable UUID ownerScopeId) {}

    record PatchRequest(@Nullable String name, @Nullable String taxCategory, @Nullable String temp,
                        @Nullable Integer defaultCourse, @Nullable Long basePriceCents) {}

    record PriceRequest(@Nullable Long priceCents) {}

    record Created(UUID id, long version) {}

    record OverrideView(UUID locationId, long priceCents) {}

    record LevelPriceView(UUID priceLevelId, long priceCents) {}

    record ItemView(UUID id, String name, String taxCategory, String temp, int defaultCourse, long basePriceCents,
                    String currency, ScopeKind ownerScopeKind, UUID ownerScopeId, long version, boolean archived,
                    List<OverrideView> overrides, List<LevelPriceView> levelPrices, @Nullable Integer prepS) {}

    /** K11a: the whole prep time in seconds; null means "start now" (docs/plans/kds-ops.md §10.9). */
    record PrepRequest(@Nullable Integer prepS) {}

    static final int MAX_PREP_S = 7200;

    record PriceView(long priceCents, String currency, CatalogPrice.Source source) {}

    private record Item(UUID id, ScopeKind ownerKind, UUID ownerId, String name, String taxCategory, String temp,
                        int defaultCourse, long baseCents, String currency, long version, boolean archived,
                        @Nullable Integer prepS) {}

    private final JdbcClient db;
    private final AdminAccess access;
    private final AuditLog audit;

    CatalogItemsController(JdbcClient db, AdminAccess access, AuditLog audit) {
        this.db = db;
        this.access = access;
        this.audit = audit;
    }

    @GetMapping(path = "/admin/catalog/items", version = "1")
    List<ItemView> list(@RequestAttribute(AdminPrincipal.ATTRIBUTE) AdminPrincipal admin,
                        @RequestParam(name = "archived", defaultValue = "false") boolean includeArchived) {
        List<PermissionResolver.Grant> grants = access.grants(admin.userId());
        Set<UUID> menuLocations = menuLocations(admin, grants);
        return db.sql(SELECT + " where merchant_id = ? and (? or archived_at is null) order by lower(name), id")
                .params(admin.merchantId(), includeArchived).query(CatalogItemsController::item).list().stream()
                .filter(i -> visible(admin, grants, menuLocations, i))
                .map(this::view).toList();
    }

    @GetMapping(path = "/admin/catalog/items/{id}", version = "1")
    ResponseEntity<ItemView> get(@RequestAttribute(AdminPrincipal.ATTRIBUTE) AdminPrincipal admin, @PathVariable UUID id) {
        Item i = own(admin, id, false);
        requireVisible(admin, i);
        return withTag(view(i));
    }

    @PostMapping(path = "/admin/catalog/items", version = "1")
    @Transactional
    ResponseEntity<Created> create(@RequestAttribute(AdminPrincipal.ATTRIBUTE) AdminPrincipal admin,
                                   @RequestBody CreateRequest body) {
        String name = text(body.name(), MAX_NAME);
        String taxCategory = text(body.taxCategory(), MAX_TAX_CATEGORY);
        String temp = temp(body.temp() == null ? "NA" : body.temp());
        int course = course(body.defaultCourse() == null ? 1 : body.defaultCourse());
        long base = cents(body.basePriceCents());
        String currency = currency(body.currency());
        ScopeKind kind = scopeKind(body.ownerScopeKind());
        UUID scopeId = body.ownerScopeId();
        if (scopeId == null) {
            throw AdminDenied.badRequest();
        }
        access.requireOwnScope(admin, kind, scopeId);
        Set<Permission> held = access.at(admin, kind, scopeId);
        if (!held.contains(Permission.MENU_EDIT) || !held.contains(Permission.PRICE_EDIT)) {
            throw AdminDenied.forbidden(); // creating an item sets its price
        }
        if (kind == ScopeKind.GROUP && access.groupArchived(scopeId)) {
            throw AdminDenied.conflict();
        }
        if (kind == ScopeKind.LOCATION && !currency.equals(locationCurrency(scopeId))) {
            throw AdminDenied.unprocessable();
        }
        UUID id = UUID.randomUUID();
        db.sql("""
                insert into catalog_item(id, merchant_id, owner_scope_kind, owner_scope_id, name, tax_category, temp,
                                         default_course, base_price_cents, currency) values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""")
                .params(id, admin.merchantId(), kind.name(), scopeId, name, taxCategory, temp, course, base, currency).update();
        Map<String, Object> after = new LinkedHashMap<>();
        after.put("name", name);
        after.put("taxCategory", taxCategory);
        after.put("temp", temp);
        after.put("defaultCourse", course);
        after.put("basePriceCents", base);
        after.put("currency", currency);
        after.put("ownerScopeKind", kind);
        after.put("ownerScopeId", scopeId);
        audit.record(new AuditLog.Entry(admin.merchantId(), kind == ScopeKind.LOCATION ? scopeId : null,
                AuditLog.Actor.user(admin.userId()), null, "CATALOG_ITEM_CREATED", "catalog_item", id, null, after));
        return ResponseEntity.created(URI.create("/api/v1/admin/catalog/items/" + id)).eTag("0").body(new Created(id, 0));
    }

    @PatchMapping(path = "/admin/catalog/items/{id}", version = "1")
    @Transactional
    ResponseEntity<ItemView> patch(@RequestAttribute(AdminPrincipal.ATTRIBUTE) AdminPrincipal admin, @PathVariable UUID id,
                                   @RequestHeader(name = "If-Match", required = false) @Nullable String ifMatch,
                                   @RequestBody PatchRequest body) {
        Item i = own(admin, id, true);
        if (ifMatch == null) {
            throw AdminDenied.preconditionRequired();
        }
        Set<Permission> held = access.at(admin, i.ownerKind(), i.ownerId());
        if (!held.contains(Permission.MENU_EDIT)) {
            throw AdminDenied.forbidden();
        }
        if (i.archived()) {
            throw AdminDenied.conflict();
        }
        if (version(ifMatch) != i.version()) {
            throw AdminDenied.preconditionFailed();
        }
        String name = body.name() == null ? i.name() : text(body.name(), MAX_NAME);
        String taxCategory = body.taxCategory() == null ? i.taxCategory() : text(body.taxCategory(), MAX_TAX_CATEGORY);
        String temp = body.temp() == null ? i.temp() : temp(body.temp());
        int course = body.defaultCourse() == null ? i.defaultCourse() : course(body.defaultCourse());
        long base = body.basePriceCents() == null ? i.baseCents() : cents(body.basePriceCents());
        if (base != i.baseCents() && !held.contains(Permission.PRICE_EDIT)) {
            throw AdminDenied.forbidden();
        }

        Map<String, Object> before = new LinkedHashMap<>();
        Map<String, Object> after = new LinkedHashMap<>();
        diff(before, after, "name", i.name(), name);
        diff(before, after, "taxCategory", i.taxCategory(), taxCategory);
        diff(before, after, "temp", i.temp(), temp);
        diff(before, after, "defaultCourse", i.defaultCourse(), course);
        diff(before, after, "basePriceCents", i.baseCents(), base);
        if (after.isEmpty()) {
            return withTag(view(i));
        }
        db.sql("""
                update catalog_item set name = ?, tax_category = ?, temp = ?, default_course = ?, base_price_cents = ?,
                                        version = version + 1 where id = ? and version = ?""")
                .params(name, taxCategory, temp, course, base, id, i.version()).update();
        audit.record(new AuditLog.Entry(admin.merchantId(), locationOf(i), AuditLog.Actor.user(admin.userId()), null,
                "CATALOG_ITEM_UPDATED", "catalog_item", id, before, after));
        return withTag(view(own(admin, id, false)));
    }

    /** K11a: a kitchen prep time on the item, live at each store on the next publish. Needs MENU_EDIT, like any edit. */
    @PutMapping(path = "/admin/catalog/items/{id}/prep-time", version = "1")
    @Transactional
    ResponseEntity<ItemView> setPrep(@RequestAttribute(AdminPrincipal.ATTRIBUTE) AdminPrincipal admin, @PathVariable UUID id,
                                     @RequestHeader(name = "If-Match", required = false) @Nullable String ifMatch,
                                     @RequestBody PrepRequest body) {
        Item i = own(admin, id, true);
        if (ifMatch == null) {
            throw AdminDenied.preconditionRequired();
        }
        if (!access.at(admin, i.ownerKind(), i.ownerId()).contains(Permission.MENU_EDIT)) {
            throw AdminDenied.forbidden();
        }
        if (i.archived()) {
            throw AdminDenied.conflict();
        }
        if (version(ifMatch) != i.version()) {
            throw AdminDenied.preconditionFailed();
        }
        Integer prep = body.prepS();
        if (prep != null && (prep < 0 || prep > MAX_PREP_S)) {
            throw AdminDenied.badRequest();
        }
        if (java.util.Objects.equals(prep, i.prepS())) {
            return withTag(view(i));
        }
        db.sql("update catalog_item set prep_s = ?, version = version + 1 where id = ? and version = ?")
                .params(java.util.Arrays.asList(prep, id, i.version())).update();
        Map<String, @Nullable Object> before = new LinkedHashMap<>();
        Map<String, @Nullable Object> after = new LinkedHashMap<>();
        before.put("prepS", i.prepS());
        after.put("prepS", prep);
        audit.record(new AuditLog.Entry(admin.merchantId(), locationOf(i), AuditLog.Actor.user(admin.userId()), null,
                "CATALOG_ITEM_PREP_SET", "catalog_item", id, before, after));
        return withTag(view(own(admin, id, false)));
    }

    @PostMapping(path = "/admin/catalog/items/{id}/archive", version = "1")
    @Transactional
    ResponseEntity<Void> archive(@RequestAttribute(AdminPrincipal.ATTRIBUTE) AdminPrincipal admin, @PathVariable UUID id) {
        Item i = own(admin, id, true);
        if (!access.at(admin, i.ownerKind(), i.ownerId()).contains(Permission.MENU_EDIT)) {
            throw AdminDenied.forbidden();
        }
        int archived = db.sql("update catalog_item set archived_at = now(), version = version + 1 where id = ? and archived_at is null")
                .params(id).update();
        if (archived == 1) {
            audit.record(new AuditLog.Entry(admin.merchantId(), locationOf(i), AuditLog.Actor.user(admin.userId()), null,
                    "CATALOG_ITEM_ARCHIVED", "catalog_item", id, null, null));
        }
        return ResponseEntity.noContent().build();
    }

    @PutMapping(path = "/admin/catalog/items/{id}/price-overrides/{locationId}", version = "1")
    @Transactional
    ResponseEntity<Void> setOverride(@RequestAttribute(AdminPrincipal.ATTRIBUTE) AdminPrincipal admin, @PathVariable UUID id,
                                     @PathVariable UUID locationId, @RequestBody PriceRequest body) {
        Item i = own(admin, id, true);
        access.requireOwnScope(admin, ScopeKind.LOCATION, locationId);
        long cents = cents(body.priceCents());
        requirePriceEditAt(admin, ScopeKind.LOCATION, locationId);
        if (i.archived()) {
            throw AdminDenied.conflict();
        }
        if (!covers(i, locationId) || !i.currency().equals(locationCurrency(locationId))) {
            throw AdminDenied.unprocessable();
        }
        Optional<Long> old = db.sql("select price_cents from catalog_price_override where item_id = ? and location_id = ?")
                .params(id, locationId).query(Long.class).optional();
        if (old.isPresent() && old.get() == cents) {
            return ResponseEntity.noContent().build();
        }
        db.sql("""
                insert into catalog_price_override(item_id, location_id, price_cents) values (?, ?, ?)
                on conflict (item_id, location_id) do update set price_cents = excluded.price_cents""")
                .params(id, locationId, cents).update();
        audit.record(new AuditLog.Entry(admin.merchantId(), locationId, AuditLog.Actor.user(admin.userId()), null,
                "PRICE_OVERRIDE_SET", "catalog_item", id, old.<Map<String, Object>>map(c -> Map.of("priceCents", c)).orElse(null),
                Map.of("locationId", locationId, "priceCents", cents)));
        return ResponseEntity.noContent().build();
    }

    @DeleteMapping(path = "/admin/catalog/items/{id}/price-overrides/{locationId}", version = "1")
    @Transactional
    ResponseEntity<Void> removeOverride(@RequestAttribute(AdminPrincipal.ATTRIBUTE) AdminPrincipal admin, @PathVariable UUID id,
                                        @PathVariable UUID locationId) {
        Item i = own(admin, id, true);
        access.requireOwnScope(admin, ScopeKind.LOCATION, locationId);
        requirePriceEditAt(admin, ScopeKind.LOCATION, locationId);
        if (i.archived()) {
            throw AdminDenied.conflict();
        }
        Optional<Long> old = db.sql("delete from catalog_price_override where item_id = ? and location_id = ? returning price_cents")
                .params(id, locationId).query(Long.class).optional();
        old.ifPresent(c -> audit.record(new AuditLog.Entry(admin.merchantId(), locationId, AuditLog.Actor.user(admin.userId()),
                null, "PRICE_OVERRIDE_REMOVED", "catalog_item", id, Map.of("locationId", locationId, "priceCents", c), null)));
        return ResponseEntity.noContent().build();
    }

    @PutMapping(path = "/admin/catalog/items/{id}/price-levels/{levelId}", version = "1")
    @Transactional
    ResponseEntity<Void> setLevelPrice(@RequestAttribute(AdminPrincipal.ATTRIBUTE) AdminPrincipal admin, @PathVariable UUID id,
                                       @PathVariable UUID levelId, @RequestBody PriceRequest body) {
        Item i = own(admin, id, true);
        boolean levelArchived = PriceLevelsController.own(db, admin, levelId, true);
        long cents = cents(body.priceCents());
        requirePriceEditAt(admin, i.ownerKind(), i.ownerId());
        if (i.archived() || levelArchived) {
            throw AdminDenied.conflict();
        }
        Optional<Long> old = db.sql("select price_cents from catalog_price_level_price where item_id = ? and price_level_id = ?")
                .params(id, levelId).query(Long.class).optional();
        if (old.isPresent() && old.get() == cents) {
            return ResponseEntity.noContent().build();
        }
        db.sql("""
                insert into catalog_price_level_price(item_id, price_level_id, price_cents) values (?, ?, ?)
                on conflict (item_id, price_level_id) do update set price_cents = excluded.price_cents""")
                .params(id, levelId, cents).update();
        audit.record(new AuditLog.Entry(admin.merchantId(), null, AuditLog.Actor.user(admin.userId()), null,
                "PRICE_LEVEL_PRICE_SET", "catalog_item", id, old.<Map<String, Object>>map(c -> Map.of("priceCents", c)).orElse(null),
                Map.of("priceLevelId", levelId, "priceCents", cents)));
        return ResponseEntity.noContent().build();
    }

    @DeleteMapping(path = "/admin/catalog/items/{id}/price-levels/{levelId}", version = "1")
    @Transactional
    ResponseEntity<Void> removeLevelPrice(@RequestAttribute(AdminPrincipal.ATTRIBUTE) AdminPrincipal admin, @PathVariable UUID id,
                                          @PathVariable UUID levelId) {
        Item i = own(admin, id, true);
        boolean levelArchived = PriceLevelsController.own(db, admin, levelId, true);
        requirePriceEditAt(admin, i.ownerKind(), i.ownerId());
        if (i.archived() || levelArchived) {
            throw AdminDenied.conflict();
        }
        Optional<Long> old = db.sql("delete from catalog_price_level_price where item_id = ? and price_level_id = ? returning price_cents")
                .params(id, levelId).query(Long.class).optional();
        old.ifPresent(c -> audit.record(new AuditLog.Entry(admin.merchantId(), null, AuditLog.Actor.user(admin.userId()), null,
                "PRICE_LEVEL_PRICE_REMOVED", "catalog_item", id, Map.of("priceLevelId", levelId, "priceCents", c), null)));
        return ResponseEntity.noContent().build();
    }

    @GetMapping(path = "/admin/catalog/items/{id}/prices", version = "1")
    PriceView price(@RequestAttribute(AdminPrincipal.ATTRIBUTE) AdminPrincipal admin, @PathVariable UUID id,
                    @RequestParam("locationId") UUID locationId) {
        Item i = own(admin, id, false);
        access.requireOwnScope(admin, ScopeKind.LOCATION, locationId); // foreign ids are 404 before any 403
        requireVisible(admin, i);
        if (!covers(i, locationId)) {
            throw AdminDenied.unprocessable();
        }
        Long level = db.sql("""
                select p.price_cents from location l join price_level pl on pl.id = l.price_level_id and pl.archived_at is null
                join catalog_price_level_price p on p.price_level_id = pl.id and p.item_id = ? where l.id = ?""")
                .params(id, locationId).query(Long.class).optional().orElse(null);
        Long override = db.sql("select price_cents from catalog_price_override where item_id = ? and location_id = ?")
                .params(id, locationId).query(Long.class).optional().orElse(null);
        try {
            CatalogPrice.Resolved r = CatalogPrice.resolve(i.currency(), locationCurrency(locationId), i.baseCents(), level, override);
            return new PriceView(r.priceCents(), r.currency(), r.source());
        } catch (CatalogPrice.CurrencyMismatch e) {
            throw AdminDenied.unprocessable();
        }
    }

    // --- helpers ---

    private static final String SELECT = """
            select id, owner_scope_kind, owner_scope_id, name, tax_category, temp, default_course, base_price_cents, currency,
                   version, archived_at is not null as archived, prep_s from catalog_item""";

    /** The item, inside the caller's merchant, else 404. {@code lock} takes a row lock for a change. */
    private Item own(AdminPrincipal admin, UUID id, boolean lock) {
        return db.sql(SELECT + " where id = ? and merchant_id = ?" + (lock ? " for update" : ""))
                .params(id, admin.merchantId()).query(CatalogItemsController::item).optional()
                .orElseThrow(AdminDenied::notFound);
    }

    private void requirePriceEditAt(AdminPrincipal admin, ScopeKind kind, UUID scopeId) {
        if (!access.at(admin, kind, scopeId).contains(Permission.PRICE_EDIT)) {
            throw AdminDenied.forbidden();
        }
    }

    private void requireVisible(AdminPrincipal admin, Item i) {
        List<PermissionResolver.Grant> grants = access.grants(admin.userId());
        if (!visible(admin, grants, menuLocations(admin, grants), i)) {
            throw AdminDenied.forbidden();
        }
    }

    /** Menu or price rights at the item's owner scope, or at a store where the item is sold. */
    private boolean visible(AdminPrincipal admin, List<PermissionResolver.Grant> grants, Set<UUID> menuLocations, Item i) {
        if (catalogRights(access.at(grants, admin, i.ownerKind(), i.ownerId()))) {
            return true;
        }
        for (UUID l : menuLocations) {
            if (covers(i, l)) {
                return true;
            }
        }
        return false;
    }

    private Set<UUID> menuLocations(AdminPrincipal admin, List<PermissionResolver.Grant> grants) {
        Set<UUID> out = new HashSet<>();
        for (UUID l : db.sql("select id from location where merchant_id = ?").params(admin.merchantId()).query(UUID.class).list()) {
            if (catalogRights(access.at(grants, admin, ScopeKind.LOCATION, l))) {
                out.add(l);
            }
        }
        return out;
    }

    private static boolean catalogRights(Set<Permission> held) {
        return held.contains(Permission.MENU_EDIT) || held.contains(Permission.PRICE_EDIT);
    }

    /** Whether the item is sold at the location: the whole business, a live group it belongs to, or that store. */
    private boolean covers(Item i, UUID locationId) {
        return switch (i.ownerKind()) {
            case MERCHANT -> true; // the location was already checked to be the caller's own
            case GROUP -> access.groupsOf(locationId).contains(i.ownerId());
            case LOCATION -> i.ownerId().equals(locationId);
        };
    }

    private String locationCurrency(UUID locationId) {
        return db.sql("select currency from location where id = ?").params(locationId).query(String.class).single();
    }

    private static @Nullable UUID locationOf(Item i) {
        return i.ownerKind() == ScopeKind.LOCATION ? i.ownerId() : null;
    }

    private ItemView view(Item i) {
        List<OverrideView> overrides = db.sql("select location_id, price_cents from catalog_price_override where item_id = ? order by location_id")
                .params(i.id()).query((rs, n) -> new OverrideView(rs.getObject("location_id", UUID.class), rs.getLong("price_cents")))
                .list();
        List<LevelPriceView> levels = db.sql("""
                select price_level_id, price_cents from catalog_price_level_price where item_id = ? order by price_level_id""")
                .params(i.id()).query((rs, n) -> new LevelPriceView(rs.getObject("price_level_id", UUID.class), rs.getLong("price_cents")))
                .list();
        return new ItemView(i.id(), i.name(), i.taxCategory(), i.temp(), i.defaultCourse(), i.baseCents(), i.currency(),
                i.ownerKind(), i.ownerId(), i.version(), i.archived(), overrides, levels, i.prepS());
    }

    private static ResponseEntity<ItemView> withTag(ItemView v) {
        return ResponseEntity.ok().eTag(Long.toString(v.version())).body(v);
    }

    private static void diff(Map<String, Object> before, Map<String, Object> after, String key, Object was, Object now) {
        if (!was.equals(now)) {
            before.put(key, was);
            after.put(key, now);
        }
    }

    /** {@code "3"} (or {@code W/"3"}, or a bare 3); anything else matches no version. */
    static long version(String ifMatch) {
        String v = ifMatch.strip();
        if (v.startsWith("W/")) {
            v = v.substring(2);
        }
        if (v.length() >= 2 && v.startsWith("\"") && v.endsWith("\"")) {
            v = v.substring(1, v.length() - 1);
        }
        try {
            return Long.parseLong(v);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    static String text(@Nullable String raw, int max) {
        String s = raw == null ? "" : raw.strip();
        if (s.isEmpty() || s.length() > max) {
            throw AdminDenied.badRequest();
        }
        return s;
    }

    private static String temp(String raw) {
        if (!TEMPS.contains(raw)) {
            throw AdminDenied.badRequest();
        }
        return raw;
    }

    private static int course(int c) {
        if (c < 1) {
            throw AdminDenied.badRequest();
        }
        return c;
    }

    static long cents(@Nullable Long c) {
        if (c == null || c < 0) {
            throw AdminDenied.badRequest();
        }
        return c;
    }

    private String currency(@Nullable String raw) {
        if (raw == null || !raw.matches("[A-Z]{3}")
                || db.sql("select count(*) from currency where code = ?").params(raw).query(Long.class).single() == 0) {
            throw AdminDenied.badRequest();
        }
        return raw;
    }

    static ScopeKind scopeKind(@Nullable String s) {
        try {
            return ScopeKind.valueOf(s == null ? "" : s);
        } catch (IllegalArgumentException e) {
            throw AdminDenied.badRequest();
        }
    }

    private static Item item(java.sql.ResultSet rs, int n) throws java.sql.SQLException {
        return new Item(rs.getObject("id", UUID.class), ScopeKind.valueOf(rs.getString("owner_scope_kind")),
                rs.getObject("owner_scope_id", UUID.class), rs.getString("name"), rs.getString("tax_category"),
                rs.getString("temp"), rs.getInt("default_course"), rs.getLong("base_price_cents"), rs.getString("currency"),
                rs.getLong("version"), rs.getBoolean("archived"), rs.getObject("prep_s", Integer.class));
    }
}
