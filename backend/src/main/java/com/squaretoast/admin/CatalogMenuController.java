package com.squaretoast.admin;

import java.net.URI;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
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
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/**
 * Slice B8: catalog menus. A menu is owned at a scope (as items are) and holds ordered sections of catalog items whose
 * own scope covers the menu's. It has opening hours (store-local; none = always open) and channels (POS, QR).
 * MENU_EDIT at the menu's scope changes it; every change needs If-Match. Foreign ids are 404 before any 403.
 */
@RestController
class CatalogMenuController {

    static final int MAX_NAME = 80;
    static final List<String> DAYS = List.of("MON", "TUE", "WED", "THU", "FRI", "SAT", "SUN");
    static final Set<String> CHANNELS = Set.of("POS", "QR");
    private static final DateTimeFormatter HH_MM = DateTimeFormatter.ofPattern("HH:mm");
    private static final int MAX_SECTIONS = 100;
    private static final int MAX_ITEMS_PER_SECTION = 500;
    private static final int MAX_WINDOWS = 50;

    record HoursBody(@Nullable List<String> days, @Nullable String start, @Nullable String end) {}

    record CreateRequest(@Nullable String name, @Nullable String ownerScopeKind, @Nullable UUID ownerScopeId,
                         @Nullable List<String> channels, @Nullable List<HoursBody> hours) {}

    record PatchRequest(@Nullable String name, @Nullable List<String> channels, @Nullable List<HoursBody> hours) {}

    record SectionBody(@Nullable String name, @Nullable List<UUID> itemIds) {}

    record SectionsRequest(@Nullable List<SectionBody> sections) {}

    record Created(UUID id, long version) {}

    record HoursView(List<String> days, String start, String end) {}

    record SectionView(String name, List<UUID> itemIds) {}

    record MenuView(UUID id, String name, ScopeKind ownerScopeKind, UUID ownerScopeId, List<String> channels,
                    List<HoursView> hours, List<SectionView> sections, long version, boolean archived) {}

    /** A validated window: day mask (bit 0 = Monday), start and end. */
    record Window(int mask, LocalTime start, LocalTime end) {}

    private record Menu(UUID id, ScopeKind ownerKind, UUID ownerId, String name, long version, boolean archived) {}

    private record ItemScope(ScopeKind kind, UUID id, boolean archived) {}

    private final JdbcClient db;
    private final AdminAccess access;
    private final AuditLog audit;

    CatalogMenuController(JdbcClient db, AdminAccess access, AuditLog audit) {
        this.db = db;
        this.access = access;
        this.audit = audit;
    }

    @GetMapping(path = "/admin/catalog/menus", version = "1")
    List<MenuView> list(@RequestAttribute(AdminPrincipal.ATTRIBUTE) AdminPrincipal admin) {
        List<PermissionResolver.Grant> grants = access.grants(admin.userId());
        Set<UUID> editable = menuLocations(admin, grants);
        return db.sql(SELECT + " where merchant_id = ? and archived_at is null order by lower(name), id")
                .params(admin.merchantId()).query(CatalogMenuController::menu).list().stream()
                .filter(m -> visible(admin, grants, editable, m)).map(this::view).toList();
    }

    @GetMapping(path = "/admin/catalog/menus/{id}", version = "1")
    ResponseEntity<MenuView> get(@RequestAttribute(AdminPrincipal.ATTRIBUTE) AdminPrincipal admin, @PathVariable UUID id) {
        Menu m = own(admin, id, false);
        List<PermissionResolver.Grant> grants = access.grants(admin.userId());
        if (!visible(admin, grants, menuLocations(admin, grants), m)) {
            throw AdminDenied.forbidden();
        }
        return withTag(view(m));
    }

    @PostMapping(path = "/admin/catalog/menus", version = "1")
    @Transactional
    ResponseEntity<Created> create(@RequestAttribute(AdminPrincipal.ATTRIBUTE) AdminPrincipal admin,
                                   @RequestBody CreateRequest body) {
        String name = CatalogItemsController.text(body.name(), MAX_NAME);
        ScopeKind kind = CatalogItemsController.scopeKind(body.ownerScopeKind());
        UUID scopeId = body.ownerScopeId();
        if (scopeId == null) {
            throw AdminDenied.badRequest();
        }
        access.requireOwnScope(admin, kind, scopeId);
        if (!access.at(admin, kind, scopeId).contains(Permission.MENU_EDIT)) {
            throw AdminDenied.forbidden();
        }
        if (kind == ScopeKind.GROUP && access.groupArchived(scopeId)) {
            throw AdminDenied.conflict();
        }
        List<String> channels = channels(body.channels());
        List<Window> hours = hours(body.hours() == null ? List.of() : body.hours());
        UUID id = UUID.randomUUID();
        db.sql("insert into catalog_menu(id, merchant_id, owner_scope_kind, owner_scope_id, name) values (?, ?, ?, ?, ?)")
                .params(id, admin.merchantId(), kind.name(), scopeId, name).update();
        writeChannels(id, channels);
        writeHours(id, hours);
        Map<String, Object> after = new LinkedHashMap<>();
        after.put("name", name);
        after.put("ownerScopeKind", kind);
        after.put("ownerScopeId", scopeId);
        after.put("channels", channels);
        after.put("hours", hoursViews(hours));
        audit.record(new AuditLog.Entry(admin.merchantId(), kind == ScopeKind.LOCATION ? scopeId : null,
                AuditLog.Actor.user(admin.userId()), null, "CATALOG_MENU_CREATED", "catalog_menu", id, null, after));
        return ResponseEntity.created(URI.create("/api/v1/admin/catalog/menus/" + id)).eTag("0").body(new Created(id, 0));
    }

    @PatchMapping(path = "/admin/catalog/menus/{id}", version = "1")
    @Transactional
    ResponseEntity<MenuView> patch(@RequestAttribute(AdminPrincipal.ATTRIBUTE) AdminPrincipal admin, @PathVariable UUID id,
                                   @RequestHeader(name = "If-Match", required = false) @Nullable String ifMatch,
                                   @RequestBody PatchRequest body) {
        Menu m = editable(admin, id, ifMatch);
        String name = body.name() == null ? m.name() : CatalogItemsController.text(body.name(), MAX_NAME);
        List<String> oldChannels = channelsOf(id);
        List<String> channels = body.channels() == null ? oldChannels : channels(body.channels());
        List<HoursView> oldHours = hoursViews(hoursOf(id));
        List<Window> newHours = body.hours() == null ? hoursOf(id) : hours(body.hours());
        List<HoursView> hours = hoursViews(newHours);

        Map<String, Object> before = new LinkedHashMap<>();
        Map<String, Object> after = new LinkedHashMap<>();
        diff(before, after, "name", m.name(), name);
        diff(before, after, "channels", oldChannels, channels);
        diff(before, after, "hours", oldHours, hours);
        if (after.isEmpty()) {
            return withTag(view(m));
        }
        db.sql("update catalog_menu set name = ?, version = version + 1 where id = ? and version = ?")
                .params(name, id, m.version()).update();
        if (after.containsKey("channels")) {
            db.sql("delete from catalog_menu_channel where menu_id = ?").params(id).update();
            writeChannels(id, channels);
        }
        if (after.containsKey("hours")) {
            db.sql("delete from catalog_menu_hours where menu_id = ?").params(id).update();
            writeHours(id, newHours);
        }
        audit.record(new AuditLog.Entry(admin.merchantId(), locationOf(m), AuditLog.Actor.user(admin.userId()), null,
                "CATALOG_MENU_CHANGED", "catalog_menu", id, before, after));
        return withTag(view(own(admin, id, false)));
    }

    @PutMapping(path = "/admin/catalog/menus/{id}/sections", version = "1")
    @Transactional
    ResponseEntity<MenuView> sections(@RequestAttribute(AdminPrincipal.ATTRIBUTE) AdminPrincipal admin, @PathVariable UUID id,
                                      @RequestHeader(name = "If-Match", required = false) @Nullable String ifMatch,
                                      @RequestBody SectionsRequest body) {
        Menu m = editable(admin, id, ifMatch);
        List<SectionBody> raw = body.sections();
        if (raw == null || raw.size() > MAX_SECTIONS || raw.contains(null)) {
            throw AdminDenied.badRequest();
        }
        List<SectionView> wanted = new ArrayList<>();
        for (SectionBody s : raw) {
            String name = CatalogItemsController.text(s.name(), MAX_NAME);
            List<UUID> items = s.itemIds();
            if (items == null || items.size() > MAX_ITEMS_PER_SECTION || items.contains(null)) {
                throw AdminDenied.badRequest();
            }
            if (new HashSet<>(items).size() != items.size()) {
                throw AdminDenied.unprocessable();
            }
            for (UUID item : items) {
                ItemScope scope = itemScope(admin, item);
                if (scope.archived() || !covers(scope, m)) {
                    throw AdminDenied.unprocessable();
                }
            }
            wanted.add(new SectionView(name, List.copyOf(items)));
        }
        List<SectionView> old = sectionsOf(id);
        if (old.equals(wanted)) {
            return withTag(view(m));
        }
        db.sql("delete from catalog_menu_section_item where section_id in (select id from catalog_menu_section where menu_id = ?)")
                .params(id).update();
        db.sql("delete from catalog_menu_section where menu_id = ?").params(id).update();
        for (int i = 0; i < wanted.size(); i++) {
            UUID section = UUID.randomUUID();
            db.sql("insert into catalog_menu_section(id, menu_id, name, sort) values (?, ?, ?, ?)")
                    .params(section, id, wanted.get(i).name(), i).update();
            List<UUID> items = wanted.get(i).itemIds();
            for (int j = 0; j < items.size(); j++) {
                db.sql("insert into catalog_menu_section_item(section_id, item_id, sort) values (?, ?, ?)")
                        .params(section, items.get(j), j).update();
            }
        }
        db.sql("update catalog_menu set version = version + 1 where id = ? and version = ?").params(id, m.version()).update();
        audit.record(new AuditLog.Entry(admin.merchantId(), locationOf(m), AuditLog.Actor.user(admin.userId()), null,
                "CATALOG_MENU_CHANGED", "catalog_menu", id, Map.of("sections", old), Map.of("sections", wanted)));
        return withTag(view(own(admin, id, false)));
    }

    @PostMapping(path = "/admin/catalog/menus/{id}/archive", version = "1")
    @Transactional
    ResponseEntity<Void> archive(@RequestAttribute(AdminPrincipal.ATTRIBUTE) AdminPrincipal admin, @PathVariable UUID id) {
        Menu m = own(admin, id, true);
        if (!access.at(admin, m.ownerKind(), m.ownerId()).contains(Permission.MENU_EDIT)) {
            throw AdminDenied.forbidden();
        }
        int archived = db.sql("update catalog_menu set archived_at = now(), version = version + 1 where id = ? and archived_at is null")
                .params(id).update();
        if (archived == 1) {
            audit.record(new AuditLog.Entry(admin.merchantId(), locationOf(m), AuditLog.Actor.user(admin.userId()), null,
                    "CATALOG_MENU_ARCHIVED", "catalog_menu", id, Map.of("archived", false), Map.of("archived", true)));
        }
        return ResponseEntity.noContent().build();
    }

    // --- validation ---

    static List<String> channels(@Nullable List<String> raw) {
        if (raw == null || raw.isEmpty() || raw.contains(null) || new HashSet<>(raw).size() != raw.size()
                || !CHANNELS.containsAll(raw)) {
            throw AdminDenied.unprocessable();
        }
        return raw.stream().sorted().toList();
    }

    static List<Window> hours(List<HoursBody> raw) {
        if (raw.size() > MAX_WINDOWS || raw.stream().anyMatch(Objects::isNull)) { // List.of().contains(null) throws
            throw AdminDenied.unprocessable();
        }
        List<Window> out = new ArrayList<>();
        for (HoursBody h : raw) {
            List<String> days = h.days();
            if (days == null || days.isEmpty() || days.contains(null) || new HashSet<>(days).size() != days.size()) {
                throw AdminDenied.unprocessable();
            }
            int mask = 0;
            for (String d : days) {
                int i = DAYS.indexOf(d);
                if (i < 0) {
                    throw AdminDenied.unprocessable();
                }
                mask |= 1 << i;
            }
            LocalTime start = time(h.start());
            LocalTime end = time(h.end());
            if (start.equals(end)) {
                throw AdminDenied.unprocessable();
            }
            out.add(new Window(mask, start, end));
        }
        out.sort(java.util.Comparator.comparing(Window::start).thenComparingInt(Window::mask).thenComparing(Window::end));
        return out;
    }

    private static LocalTime time(@Nullable String raw) {
        if (raw == null || !raw.matches("([01][0-9]|2[0-3]):[0-5][0-9]")) {
            throw AdminDenied.unprocessable();
        }
        return LocalTime.parse(raw, HH_MM);
    }

    static List<String> days(int mask) {
        List<String> out = new ArrayList<>();
        for (int i = 0; i < DAYS.size(); i++) {
            if ((mask & (1 << i)) != 0) {
                out.add(DAYS.get(i));
            }
        }
        return out;
    }

    static List<HoursView> hoursViews(List<Window> windows) {
        return windows.stream().map(w -> new HoursView(days(w.mask()), w.start().format(HH_MM), w.end().format(HH_MM))).toList();
    }

    // --- helpers ---

    private static final String SELECT = """
            select id, owner_scope_kind, owner_scope_id, name, version, archived_at is not null as archived from catalog_menu""";

    private Menu own(AdminPrincipal admin, UUID id, boolean lock) {
        return db.sql(SELECT + " where id = ? and merchant_id = ?" + (lock ? " for update" : ""))
                .params(id, admin.merchantId()).query(CatalogMenuController::menu).optional()
                .orElseThrow(AdminDenied::notFound);
    }

    /** The menu, locked, if the caller may change it now: 404, 428, 403, 409, 412 in that order. */
    private Menu editable(AdminPrincipal admin, UUID id, @Nullable String ifMatch) {
        Menu m = own(admin, id, true);
        if (ifMatch == null) {
            throw AdminDenied.preconditionRequired();
        }
        if (!access.at(admin, m.ownerKind(), m.ownerId()).contains(Permission.MENU_EDIT)) {
            throw AdminDenied.forbidden();
        }
        if (m.archived()) {
            throw AdminDenied.conflict();
        }
        if (CatalogItemsController.version(ifMatch) != m.version()) {
            throw AdminDenied.preconditionFailed();
        }
        return m;
    }

    /** The item's owner scope, or 422 if no such item exists in the caller's business. */
    private ItemScope itemScope(AdminPrincipal admin, UUID item) {
        return db.sql("""
                select owner_scope_kind, owner_scope_id, archived_at is not null as archived from catalog_item
                where id = ? and merchant_id = ?""")
                .params(item, admin.merchantId())
                .query((rs, n) -> new ItemScope(ScopeKind.valueOf(rs.getString("owner_scope_kind")),
                        rs.getObject("owner_scope_id", UUID.class), rs.getBoolean("archived")))
                .optional().orElseThrow(AdminDenied::unprocessable);
    }

    /** The item is sold wherever the menu is: a business item covers any menu, a group item covers that group's menus
     * and its live member stores' menus, a store item covers only that store's menus. */
    private boolean covers(ItemScope i, Menu m) {
        return switch (i.kind()) {
            case MERCHANT -> true;
            case GROUP -> switch (m.ownerKind()) {
                case MERCHANT -> false;
                case GROUP -> m.ownerId().equals(i.id());
                case LOCATION -> access.groupsOf(m.ownerId()).contains(i.id());
            };
            case LOCATION -> m.ownerKind() == ScopeKind.LOCATION && m.ownerId().equals(i.id());
        };
    }

    /** Whether the menu can be shown at the location: the whole business, a live group it belongs to, or that store. */
    private boolean coversLocation(Menu m, UUID locationId) {
        return switch (m.ownerKind()) {
            case MERCHANT -> true;
            case GROUP -> access.groupsOf(locationId).contains(m.ownerId());
            case LOCATION -> m.ownerId().equals(locationId);
        };
    }

    /** Menu rights at the menu's owner scope, or at a store where the menu is shown. */
    private boolean visible(AdminPrincipal admin, List<PermissionResolver.Grant> grants, Set<UUID> menuLocations, Menu m) {
        if (access.at(grants, admin, m.ownerKind(), m.ownerId()).contains(Permission.MENU_EDIT)) {
            return true;
        }
        for (UUID l : menuLocations) {
            if (coversLocation(m, l)) {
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

    private void writeChannels(UUID menu, List<String> channels) {
        for (String c : channels) {
            db.sql("insert into catalog_menu_channel(menu_id, channel) values (?, ?)").params(menu, c).update();
        }
    }

    private void writeHours(UUID menu, List<Window> hours) {
        for (Window w : hours) {
            db.sql("insert into catalog_menu_hours(menu_id, dow_mask, start_local, end_local) values (?, ?, ?, ?)")
                    .params(menu, w.mask(), w.start(), w.end()).update();
        }
    }

    private List<String> channelsOf(UUID menu) {
        return db.sql("select channel from catalog_menu_channel where menu_id = ? order by channel").params(menu)
                .query(String.class).list();
    }

    private List<Window> hoursOf(UUID menu) {
        return db.sql("select dow_mask, start_local, end_local from catalog_menu_hours where menu_id = ? order by start_local, dow_mask, end_local")
                .params(menu).query((rs, n) -> new Window(rs.getInt("dow_mask"), rs.getObject("start_local", LocalTime.class),
                        rs.getObject("end_local", LocalTime.class))).list();
    }

    private List<SectionView> sectionsOf(UUID menu) {
        record Row(UUID section, String name, @Nullable UUID item) {}
        List<Row> rows = db.sql("""
                select s.id, s.name, si.item_id from catalog_menu_section s
                left join catalog_menu_section_item si on si.section_id = s.id
                where s.menu_id = ? order by s.sort, si.sort""")
                .params(menu).query((rs, n) -> new Row(rs.getObject("id", UUID.class), rs.getString("name"),
                        rs.getObject("item_id", UUID.class))).list();
        Map<UUID, String> names = new LinkedHashMap<>();
        Map<UUID, List<UUID>> items = new LinkedHashMap<>();
        for (Row r : rows) {
            names.put(r.section(), r.name());
            List<UUID> list = items.computeIfAbsent(r.section(), k -> new ArrayList<>());
            UUID item = r.item();
            if (item != null) {
                list.add(item);
            }
        }
        List<SectionView> out = new ArrayList<>();
        names.forEach((section, name) -> out.add(new SectionView(name, List.copyOf(items.getOrDefault(section, List.of())))));
        return out;
    }

    private MenuView view(Menu m) {
        return new MenuView(m.id(), m.name(), m.ownerKind(), m.ownerId(), channelsOf(m.id()), hoursViews(hoursOf(m.id())),
                sectionsOf(m.id()), m.version(), m.archived());
    }

    private static @Nullable UUID locationOf(Menu m) {
        return m.ownerKind() == ScopeKind.LOCATION ? m.ownerId() : null;
    }

    private static ResponseEntity<MenuView> withTag(MenuView v) {
        return ResponseEntity.ok().eTag(Long.toString(v.version())).body(v);
    }

    private static void diff(Map<String, Object> before, Map<String, Object> after, String key, Object was, Object now) {
        if (!was.equals(now)) {
            before.put(key, was);
            after.put(key, now);
        }
    }

    private static Menu menu(java.sql.ResultSet rs, int n) throws java.sql.SQLException {
        return new Menu(rs.getObject("id", UUID.class), ScopeKind.valueOf(rs.getString("owner_scope_kind")),
                rs.getObject("owner_scope_id", UUID.class), rs.getString("name"), rs.getLong("version"), rs.getBoolean("archived"));
    }
}
