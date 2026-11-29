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
 * Slice B6: modifier groups and options in the catalog, owned by the business, a group or one store (as B5 items).
 * MENU_EDIT at the owner scope changes a group, its options and its links; a non-zero price change also needs
 * PRICE_EDIT where it applies (the owner scope for an option's base delta, the location for an override). A group can
 * be linked only to an item whose owner scope is inside the group's, in the same currency, and only while it has at
 * least {@code min_select} live options. Group edits need {@code If-Match}. Foreign ids are 404 before any 403.
 * Archived groups and options are frozen.
 */
@RestController
class ModifierCatalogController {

    static final int MAX_NAME = 80;

    record GroupRequest(@Nullable String name, @Nullable Integer minSelect, @Nullable Integer maxSelect,
                        @Nullable String ownerScopeKind, @Nullable UUID ownerScopeId) {}

    record OptionRequest(@Nullable String name, @Nullable Long priceDeltaCents, @Nullable String currency,
                         @Nullable Integer sort) {}

    record DeltaRequest(@Nullable Long priceDeltaCents) {}

    record LinkRequest(@Nullable Integer sort) {}

    record Created(UUID id, long version) {}

    record OptionCreated(UUID id) {}

    record OverrideView(UUID locationId, long priceDeltaCents) {}

    record OptionView(UUID id, String name, long priceDeltaCents, String currency, int sort, boolean archived,
                      List<OverrideView> overrides) {}

    record GroupView(UUID id, String name, int minSelect, int maxSelect, ScopeKind ownerScopeKind, UUID ownerScopeId,
                     long version, boolean archived, List<OptionView> options) {}

    private record Group(UUID id, ScopeKind ownerKind, UUID ownerId, String name, int min, int max, long version,
                         boolean archived) {}

    private record Option(UUID id, UUID groupId, String name, long delta, String currency, int sort, boolean archived) {}

    private record Item(UUID id, ScopeKind ownerKind, UUID ownerId, String currency, boolean archived) {}

    private final JdbcClient db;
    private final AdminAccess access;
    private final AuditLog audit;

    ModifierCatalogController(JdbcClient db, AdminAccess access, AuditLog audit) {
        this.db = db;
        this.access = access;
        this.audit = audit;
    }

    // --- groups ---

    @GetMapping(path = "/admin/catalog/modifier-groups", version = "1")
    List<GroupView> list(@RequestAttribute(AdminPrincipal.ATTRIBUTE) AdminPrincipal admin,
                         @RequestParam(name = "archived", defaultValue = "false") boolean includeArchived) {
        List<PermissionResolver.Grant> grants = access.grants(admin.userId());
        Set<UUID> menuLocations = menuLocations(admin, grants);
        return db.sql(GROUP_SELECT + " where merchant_id = ? and (? or archived_at is null) order by lower(name), id")
                .params(admin.merchantId(), includeArchived).query(ModifierCatalogController::group).list().stream()
                .filter(g -> visible(admin, grants, menuLocations, g))
                .map(this::view).toList();
    }

    @GetMapping(path = "/admin/catalog/modifier-groups/{id}", version = "1")
    ResponseEntity<GroupView> get(@RequestAttribute(AdminPrincipal.ATTRIBUTE) AdminPrincipal admin, @PathVariable UUID id) {
        Group g = ownGroup(admin, id, false);
        List<PermissionResolver.Grant> grants = access.grants(admin.userId());
        if (!visible(admin, grants, menuLocations(admin, grants), g)) {
            throw AdminDenied.forbidden();
        }
        return withTag(view(g));
    }

    @PostMapping(path = "/admin/catalog/modifier-groups", version = "1")
    @Transactional
    ResponseEntity<Created> createGroup(@RequestAttribute(AdminPrincipal.ATTRIBUTE) AdminPrincipal admin,
                                        @RequestBody GroupRequest body) {
        String name = CatalogItemsController.text(body.name(), MAX_NAME);
        int min = body.minSelect() == null ? 0 : body.minSelect();
        int max = body.maxSelect() == null ? 1 : body.maxSelect();
        requireSelectBounds(min, max);
        ScopeKind kind = CatalogItemsController.scopeKind(body.ownerScopeKind());
        UUID scopeId = body.ownerScopeId();
        if (scopeId == null) {
            throw AdminDenied.badRequest();
        }
        access.requireOwnScope(admin, kind, scopeId);
        requireAt(admin, kind, scopeId, Permission.MENU_EDIT);
        if (kind == ScopeKind.GROUP && access.groupArchived(scopeId)) {
            throw AdminDenied.conflict();
        }
        UUID id = UUID.randomUUID();
        db.sql("""
                insert into catalog_modifier_group(id, merchant_id, owner_scope_kind, owner_scope_id, name, min_select, max_select)
                values (?, ?, ?, ?, ?, ?, ?)""")
                .params(id, admin.merchantId(), kind.name(), scopeId, name, min, max).update();
        Map<String, Object> after = new LinkedHashMap<>();
        after.put("name", name);
        after.put("minSelect", min);
        after.put("maxSelect", max);
        after.put("ownerScopeKind", kind);
        after.put("ownerScopeId", scopeId);
        audit.record(new AuditLog.Entry(admin.merchantId(), kind == ScopeKind.LOCATION ? scopeId : null,
                AuditLog.Actor.user(admin.userId()), null, "MODIFIER_GROUP_CREATED", "catalog_modifier_group", id, null, after));
        return ResponseEntity.created(URI.create("/api/v1/admin/catalog/modifier-groups/" + id)).eTag("0")
                .body(new Created(id, 0));
    }

    @PatchMapping(path = "/admin/catalog/modifier-groups/{id}", version = "1")
    @Transactional
    ResponseEntity<GroupView> patchGroup(@RequestAttribute(AdminPrincipal.ATTRIBUTE) AdminPrincipal admin, @PathVariable UUID id,
                                         @RequestHeader(name = "If-Match", required = false) @Nullable String ifMatch,
                                         @RequestBody GroupRequest body) {
        Group g = ownGroup(admin, id, true);
        if (ifMatch == null) {
            throw AdminDenied.preconditionRequired();
        }
        requireAt(admin, g.ownerKind(), g.ownerId(), Permission.MENU_EDIT);
        if (g.archived()) {
            throw AdminDenied.conflict();
        }
        if (CatalogItemsController.version(ifMatch) != g.version()) {
            throw AdminDenied.preconditionFailed();
        }
        if (body.ownerScopeKind() != null || body.ownerScopeId() != null) {
            throw AdminDenied.badRequest(); // the owner never changes; make a new group instead
        }
        String name = body.name() == null ? g.name() : CatalogItemsController.text(body.name(), MAX_NAME);
        int min = body.minSelect() == null ? g.min() : body.minSelect();
        int max = body.maxSelect() == null ? g.max() : body.maxSelect();
        requireSelectBounds(min, max);
        if (min > g.min() && linked(id) && min > liveOptions(id)) {
            throw AdminDenied.unprocessable();
        }

        Map<String, Object> before = new LinkedHashMap<>();
        Map<String, Object> after = new LinkedHashMap<>();
        diff(before, after, "name", g.name(), name);
        diff(before, after, "minSelect", g.min(), min);
        diff(before, after, "maxSelect", g.max(), max);
        if (after.isEmpty()) {
            return withTag(view(g));
        }
        db.sql("""
                update catalog_modifier_group set name = ?, min_select = ?, max_select = ?, version = version + 1
                where id = ? and version = ?""")
                .params(name, min, max, id, g.version()).update();
        audit.record(new AuditLog.Entry(admin.merchantId(), locationOf(g), AuditLog.Actor.user(admin.userId()), null,
                "MODIFIER_GROUP_UPDATED", "catalog_modifier_group", id, before, after));
        return withTag(view(ownGroup(admin, id, false)));
    }

    @PostMapping(path = "/admin/catalog/modifier-groups/{id}/archive", version = "1")
    @Transactional
    ResponseEntity<Void> archiveGroup(@RequestAttribute(AdminPrincipal.ATTRIBUTE) AdminPrincipal admin, @PathVariable UUID id) {
        Group g = ownGroup(admin, id, true);
        requireAt(admin, g.ownerKind(), g.ownerId(), Permission.MENU_EDIT);
        int archived = db.sql("""
                update catalog_modifier_group set archived_at = now(), version = version + 1 where id = ? and archived_at is null""")
                .params(id).update();
        if (archived == 1) {
            audit.record(new AuditLog.Entry(admin.merchantId(), locationOf(g), AuditLog.Actor.user(admin.userId()), null,
                    "MODIFIER_GROUP_ARCHIVED", "catalog_modifier_group", id, null, null));
        }
        return ResponseEntity.noContent().build();
    }

    // --- options ---

    @PostMapping(path = "/admin/catalog/modifier-groups/{id}/options", version = "1")
    @Transactional
    ResponseEntity<OptionCreated> createOption(@RequestAttribute(AdminPrincipal.ATTRIBUTE) AdminPrincipal admin,
                                               @PathVariable UUID id, @RequestBody OptionRequest body) {
        Group g = ownGroup(admin, id, true);
        String name = CatalogItemsController.text(body.name(), MAX_NAME);
        long delta = delta(body.priceDeltaCents());
        String currency = currency(body.currency());
        int sort = sort(body.sort());
        requireAt(admin, g.ownerKind(), g.ownerId(), Permission.MENU_EDIT);
        if (delta != 0) {
            requireAt(admin, g.ownerKind(), g.ownerId(), Permission.PRICE_EDIT); // a priced option sets a price
        }
        if (g.archived()) {
            throw AdminDenied.conflict();
        }
        if (linkedInOtherCurrency(id, currency)) {
            throw AdminDenied.unprocessable(); // the group is already on an item priced in another currency
        }
        UUID optionId = UUID.randomUUID();
        db.sql("""
                insert into catalog_modifier_option(id, group_id, name, price_delta_cents, currency, sort)
                values (?, ?, ?, ?, ?, ?)""")
                .params(optionId, id, name, delta, currency, sort).update();
        Map<String, Object> after = new LinkedHashMap<>();
        after.put("groupId", id);
        after.put("name", name);
        after.put("priceDeltaCents", delta);
        after.put("currency", currency);
        after.put("sort", sort);
        audit.record(new AuditLog.Entry(admin.merchantId(), locationOf(g), AuditLog.Actor.user(admin.userId()), null,
                "MODIFIER_OPTION_CREATED", "catalog_modifier_option", optionId, null, after));
        return ResponseEntity.created(URI.create("/api/v1/admin/catalog/modifier-options/" + optionId))
                .body(new OptionCreated(optionId));
    }

    @PatchMapping(path = "/admin/catalog/modifier-options/{id}", version = "1")
    @Transactional
    OptionView patchOption(@RequestAttribute(AdminPrincipal.ATTRIBUTE) AdminPrincipal admin, @PathVariable UUID id,
                           @RequestBody OptionRequest body) {
        Option o = ownOption(admin, id);
        Group g = ownGroup(admin, o.groupId(), false);
        requireAt(admin, g.ownerKind(), g.ownerId(), Permission.MENU_EDIT);
        if (o.archived() || g.archived()) {
            throw AdminDenied.conflict();
        }
        if (body.currency() != null) {
            throw AdminDenied.badRequest(); // a price's currency never changes; make a new option instead
        }
        String name = body.name() == null ? o.name() : CatalogItemsController.text(body.name(), MAX_NAME);
        long delta = body.priceDeltaCents() == null ? o.delta() : body.priceDeltaCents();
        int sort = body.sort() == null ? o.sort() : sort(body.sort());
        if (delta != o.delta()) {
            requireAt(admin, g.ownerKind(), g.ownerId(), Permission.PRICE_EDIT);
        }

        Map<String, Object> before = new LinkedHashMap<>();
        Map<String, Object> after = new LinkedHashMap<>();
        diff(before, after, "name", o.name(), name);
        diff(before, after, "priceDeltaCents", o.delta(), delta);
        diff(before, after, "sort", o.sort(), sort);
        if (!after.isEmpty()) {
            db.sql("update catalog_modifier_option set name = ?, price_delta_cents = ?, sort = ? where id = ?")
                    .params(name, delta, sort, id).update();
            audit.record(new AuditLog.Entry(admin.merchantId(), locationOf(g), AuditLog.Actor.user(admin.userId()), null,
                    "MODIFIER_OPTION_UPDATED", "catalog_modifier_option", id, before, after));
        }
        return optionView(ownOption(admin, id));
    }

    @PostMapping(path = "/admin/catalog/modifier-options/{id}/archive", version = "1")
    @Transactional
    ResponseEntity<Void> archiveOption(@RequestAttribute(AdminPrincipal.ATTRIBUTE) AdminPrincipal admin, @PathVariable UUID id) {
        Option o = ownOption(admin, id);
        Group g = ownGroup(admin, o.groupId(), false);
        requireAt(admin, g.ownerKind(), g.ownerId(), Permission.MENU_EDIT);
        if (o.archived()) {
            return ResponseEntity.noContent().build();
        }
        if (g.archived()) {
            throw AdminDenied.conflict();
        }
        if (linked(g.id()) && liveOptions(g.id()) - 1 < g.min()) {
            throw AdminDenied.unprocessable(); // a linked group would need more choices than it offers
        }
        db.sql("update catalog_modifier_option set archived_at = now() where id = ?").params(id).update();
        audit.record(new AuditLog.Entry(admin.merchantId(), locationOf(g), AuditLog.Actor.user(admin.userId()), null,
                "MODIFIER_OPTION_ARCHIVED", "catalog_modifier_option", id, null, null));
        return ResponseEntity.noContent().build();
    }

    @PutMapping(path = "/admin/catalog/modifier-options/{id}/price-overrides/{locationId}", version = "1")
    @Transactional
    ResponseEntity<Void> setOverride(@RequestAttribute(AdminPrincipal.ATTRIBUTE) AdminPrincipal admin, @PathVariable UUID id,
                                     @PathVariable UUID locationId, @RequestBody DeltaRequest body) {
        Option o = ownOption(admin, id);
        Group g = ownGroup(admin, o.groupId(), false);
        access.requireOwnScope(admin, ScopeKind.LOCATION, locationId);
        long delta = delta(body.priceDeltaCents());
        requireAt(admin, ScopeKind.LOCATION, locationId, Permission.PRICE_EDIT);
        if (o.archived() || g.archived()) {
            throw AdminDenied.conflict();
        }
        if (!covers(g, locationId) || !o.currency().equals(locationCurrency(locationId))) {
            throw AdminDenied.unprocessable();
        }
        Optional<Long> old = db.sql("select price_delta_cents from catalog_option_price_override where option_id = ? and location_id = ?")
                .params(id, locationId).query(Long.class).optional();
        if (old.isPresent() && old.get() == delta) {
            return ResponseEntity.noContent().build();
        }
        db.sql("""
                insert into catalog_option_price_override(option_id, location_id, price_delta_cents) values (?, ?, ?)
                on conflict (option_id, location_id) do update set price_delta_cents = excluded.price_delta_cents""")
                .params(id, locationId, delta).update();
        audit.record(new AuditLog.Entry(admin.merchantId(), locationId, AuditLog.Actor.user(admin.userId()), null,
                "OPTION_PRICE_OVERRIDE_SET", "catalog_modifier_option", id,
                old.<Map<String, Object>>map(c -> Map.of("priceDeltaCents", c)).orElse(null),
                Map.of("locationId", locationId, "priceDeltaCents", delta)));
        return ResponseEntity.noContent().build();
    }

    @DeleteMapping(path = "/admin/catalog/modifier-options/{id}/price-overrides/{locationId}", version = "1")
    @Transactional
    ResponseEntity<Void> removeOverride(@RequestAttribute(AdminPrincipal.ATTRIBUTE) AdminPrincipal admin, @PathVariable UUID id,
                                        @PathVariable UUID locationId) {
        Option o = ownOption(admin, id);
        Group g = ownGroup(admin, o.groupId(), false);
        access.requireOwnScope(admin, ScopeKind.LOCATION, locationId);
        requireAt(admin, ScopeKind.LOCATION, locationId, Permission.PRICE_EDIT);
        if (o.archived() || g.archived()) {
            throw AdminDenied.conflict();
        }
        Optional<Long> old = db.sql("""
                delete from catalog_option_price_override where option_id = ? and location_id = ? returning price_delta_cents""")
                .params(id, locationId).query(Long.class).optional();
        old.ifPresent(c -> audit.record(new AuditLog.Entry(admin.merchantId(), locationId, AuditLog.Actor.user(admin.userId()),
                null, "OPTION_PRICE_OVERRIDE_REMOVED", "catalog_modifier_option", id,
                Map.of("locationId", locationId, "priceDeltaCents", c), null)));
        return ResponseEntity.noContent().build();
    }

    // --- links ---

    @PutMapping(path = "/admin/catalog/items/{itemId}/modifier-groups/{groupId}", version = "1")
    @Transactional
    ResponseEntity<Void> link(@RequestAttribute(AdminPrincipal.ATTRIBUTE) AdminPrincipal admin, @PathVariable UUID itemId,
                              @PathVariable UUID groupId, @RequestBody(required = false) @Nullable LinkRequest body) {
        Item i = ownItem(admin, itemId);
        Group g = ownGroup(admin, groupId, true);
        int sort = sort(body == null ? null : body.sort());
        requireAt(admin, i.ownerKind(), i.ownerId(), Permission.MENU_EDIT);
        if (i.archived() || g.archived()) {
            throw AdminDenied.conflict();
        }
        if (!inside(g, i) || otherCurrencies(groupId, i.currency()) || liveOptions(groupId) < g.min()) {
            throw AdminDenied.unprocessable();
        }
        Optional<Integer> old = db.sql("select sort from catalog_item_modifier_group where item_id = ? and group_id = ?")
                .params(itemId, groupId).query(Integer.class).optional();
        if (old.isPresent() && old.get() == sort) {
            return ResponseEntity.noContent().build();
        }
        db.sql("""
                insert into catalog_item_modifier_group(item_id, group_id, sort) values (?, ?, ?)
                on conflict (item_id, group_id) do update set sort = excluded.sort""")
                .params(itemId, groupId, sort).update();
        audit.record(new AuditLog.Entry(admin.merchantId(), i.ownerKind() == ScopeKind.LOCATION ? i.ownerId() : null,
                AuditLog.Actor.user(admin.userId()), null, "ITEM_MODIFIER_GROUP_LINKED", "catalog_item", itemId,
                old.<Map<String, Object>>map(s -> Map.of("groupId", groupId, "sort", s)).orElse(null),
                Map.of("groupId", groupId, "sort", sort)));
        return ResponseEntity.noContent().build();
    }

    @DeleteMapping(path = "/admin/catalog/items/{itemId}/modifier-groups/{groupId}", version = "1")
    @Transactional
    ResponseEntity<Void> unlink(@RequestAttribute(AdminPrincipal.ATTRIBUTE) AdminPrincipal admin, @PathVariable UUID itemId,
                                @PathVariable UUID groupId) {
        Item i = ownItem(admin, itemId);
        ownGroup(admin, groupId, true);
        requireAt(admin, i.ownerKind(), i.ownerId(), Permission.MENU_EDIT);
        if (i.archived()) {
            throw AdminDenied.conflict();
        }
        Optional<Integer> old = db.sql("delete from catalog_item_modifier_group where item_id = ? and group_id = ? returning sort")
                .params(itemId, groupId).query(Integer.class).optional();
        old.ifPresent(s -> audit.record(new AuditLog.Entry(admin.merchantId(),
                i.ownerKind() == ScopeKind.LOCATION ? i.ownerId() : null, AuditLog.Actor.user(admin.userId()), null,
                "ITEM_MODIFIER_GROUP_UNLINKED", "catalog_item", itemId, Map.of("groupId", groupId, "sort", s), null)));
        return ResponseEntity.noContent().build();
    }

    // --- helpers ---

    private static final String GROUP_SELECT = """
            select id, owner_scope_kind, owner_scope_id, name, min_select, max_select, version,
                   archived_at is not null as archived from catalog_modifier_group""";

    /** The group, inside the caller's merchant, else 404. {@code lock} takes a row lock, so links, option archives
     * and min/max changes on one group run one at a time. */
    private Group ownGroup(AdminPrincipal admin, UUID id, boolean lock) {
        return db.sql(GROUP_SELECT + " where id = ? and merchant_id = ?" + (lock ? " for update" : ""))
                .params(id, admin.merchantId()).query(ModifierCatalogController::group).optional()
                .orElseThrow(AdminDenied::notFound);
    }

    /** The option, inside the caller's merchant, else 404. Locks the option and its group. */
    private Option ownOption(AdminPrincipal admin, UUID id) {
        return db.sql("""
                select o.id, o.group_id, o.name, o.price_delta_cents, o.currency, o.sort, o.archived_at is not null as archived
                from catalog_modifier_option o join catalog_modifier_group g on g.id = o.group_id
                where o.id = ? and g.merchant_id = ? for update""")
                .params(id, admin.merchantId()).query(ModifierCatalogController::option).optional()
                .orElseThrow(AdminDenied::notFound);
    }

    private Item ownItem(AdminPrincipal admin, UUID id) {
        return db.sql("""
                select id, owner_scope_kind, owner_scope_id, currency, archived_at is not null as archived
                from catalog_item where id = ? and merchant_id = ? for update""")
                .params(id, admin.merchantId())
                .query((rs, n) -> new Item(rs.getObject("id", UUID.class), ScopeKind.valueOf(rs.getString("owner_scope_kind")),
                        rs.getObject("owner_scope_id", UUID.class), rs.getString("currency"), rs.getBoolean("archived")))
                .optional().orElseThrow(AdminDenied::notFound);
    }

    private void requireAt(AdminPrincipal admin, ScopeKind kind, UUID scopeId, Permission needed) {
        if (!access.at(admin, kind, scopeId).contains(needed)) {
            throw AdminDenied.forbidden();
        }
    }

    private static void requireSelectBounds(int min, int max) {
        if (min < 0 || max < 1 || max < min) {
            throw AdminDenied.badRequest();
        }
    }

    /** The item's owner scope sits inside the group's: a business group fits any item, a group's fits that group's
     * items and its live member stores' items, a store's fits only that store's items. */
    private boolean inside(Group g, Item i) {
        return switch (g.ownerKind()) {
            case MERCHANT -> true;
            case GROUP -> switch (i.ownerKind()) {
                case MERCHANT -> false;
                case GROUP -> i.ownerId().equals(g.ownerId());
                case LOCATION -> access.groupsOf(i.ownerId()).contains(g.ownerId());
            };
            case LOCATION -> i.ownerKind() == ScopeKind.LOCATION && i.ownerId().equals(g.ownerId());
        };
    }

    /** Whether the group can be sold at the location: the whole business, a live group it belongs to, or that store. */
    private boolean covers(Group g, UUID locationId) {
        return switch (g.ownerKind()) {
            case MERCHANT -> true; // the location was already checked to be the caller's own
            case GROUP -> access.groupsOf(locationId).contains(g.ownerId());
            case LOCATION -> g.ownerId().equals(locationId);
        };
    }

    private boolean otherCurrencies(UUID groupId, String currency) {
        return db.sql("select count(*) from catalog_modifier_option where group_id = ? and archived_at is null and currency <> ?")
                .params(groupId, currency).query(Long.class).single() > 0;
    }

    private boolean linkedInOtherCurrency(UUID groupId, String currency) {
        return db.sql("""
                select count(*) from catalog_item_modifier_group l join catalog_item i on i.id = l.item_id
                where l.group_id = ? and i.currency <> ?""")
                .params(groupId, currency).query(Long.class).single() > 0;
    }

    private long liveOptions(UUID groupId) {
        return db.sql("select count(*) from catalog_modifier_option where group_id = ? and archived_at is null")
                .params(groupId).query(Long.class).single();
    }

    private boolean linked(UUID groupId) {
        return db.sql("select count(*) from catalog_item_modifier_group where group_id = ?")
                .params(groupId).query(Long.class).single() > 0;
    }

    /** Menu or price rights at the group's owner scope, or at a store where the group can be sold. */
    private boolean visible(AdminPrincipal admin, List<PermissionResolver.Grant> grants, Set<UUID> menuLocations, Group g) {
        if (catalogRights(access.at(grants, admin, g.ownerKind(), g.ownerId()))) {
            return true;
        }
        for (UUID l : menuLocations) {
            if (covers(g, l)) {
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

    private String locationCurrency(UUID locationId) {
        return db.sql("select currency from location where id = ?").params(locationId).query(String.class).single();
    }

    private static @Nullable UUID locationOf(Group g) {
        return g.ownerKind() == ScopeKind.LOCATION ? g.ownerId() : null;
    }

    private GroupView view(Group g) {
        List<OptionView> options = db.sql("""
                select id, group_id, name, price_delta_cents, currency, sort, archived_at is not null as archived
                from catalog_modifier_option where group_id = ? order by sort, created_at, id""")
                .params(g.id()).query(ModifierCatalogController::option).list().stream().map(this::optionView).toList();
        return new GroupView(g.id(), g.name(), g.min(), g.max(), g.ownerKind(), g.ownerId(), g.version(), g.archived(), options);
    }

    private OptionView optionView(Option o) {
        List<OverrideView> overrides = db.sql("""
                select location_id, price_delta_cents from catalog_option_price_override where option_id = ? order by location_id""")
                .params(o.id())
                .query((rs, n) -> new OverrideView(rs.getObject("location_id", UUID.class), rs.getLong("price_delta_cents")))
                .list();
        return new OptionView(o.id(), o.name(), o.delta(), o.currency(), o.sort(), o.archived(), overrides);
    }

    private static ResponseEntity<GroupView> withTag(GroupView v) {
        return ResponseEntity.ok().eTag(Long.toString(v.version())).body(v);
    }

    private static void diff(Map<String, Object> before, Map<String, Object> after, String key, Object was, Object now) {
        if (!was.equals(now)) {
            before.put(key, was);
            after.put(key, now);
        }
    }

    /** Any long, negative included ("no cheese"); a missing one is a bad request. */
    private static long delta(@Nullable Long c) {
        if (c == null) {
            throw AdminDenied.badRequest();
        }
        return c;
    }

    private static int sort(@Nullable Integer s) {
        int v = s == null ? 0 : s;
        if (v < 0) {
            throw AdminDenied.badRequest();
        }
        return v;
    }

    private String currency(@Nullable String raw) {
        if (raw == null || !raw.matches("[A-Z]{3}")
                || db.sql("select count(*) from currency where code = ?").params(raw).query(Long.class).single() == 0) {
            throw AdminDenied.badRequest();
        }
        return raw;
    }

    private static Group group(java.sql.ResultSet rs, int n) throws java.sql.SQLException {
        return new Group(rs.getObject("id", UUID.class), ScopeKind.valueOf(rs.getString("owner_scope_kind")),
                rs.getObject("owner_scope_id", UUID.class), rs.getString("name"), rs.getInt("min_select"),
                rs.getInt("max_select"), rs.getLong("version"), rs.getBoolean("archived"));
    }

    private static Option option(java.sql.ResultSet rs, int n) throws java.sql.SQLException {
        return new Option(rs.getObject("id", UUID.class), rs.getObject("group_id", UUID.class), rs.getString("name"),
                rs.getLong("price_delta_cents"), rs.getString("currency"), rs.getInt("sort"), rs.getBoolean("archived"));
    }
}
