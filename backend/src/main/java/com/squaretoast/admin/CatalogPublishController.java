package com.squaretoast.admin;

import com.squaretoast.realtime.RealtimePublisher;
import com.squaretoast.realtime.Topics;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Slice B7: publishing copies the catalog into each store's own menu rows ({@code menu_item}, {@code modifier_group},
 * {@code modifier_option}, {@code menu_item_modifier_group}), which the POS, KDS and QR read. Rows are updated in place
 * and turned off, never deleted, so past orders keep their ids; store-only fields (station, visibility, inventory, 86)
 * are never touched, nor are hand-made store rows. A publish needs MENU_PUBLISH at every store, the catalog version
 * from a preview (412 if it moved, 428 if missing), and writes all of its stores or none.
 */
@RestController
class CatalogPublishController {

    record PublishRequest(@Nullable List<UUID> locationIds, @Nullable Long catalogVersion) {}

    record Change(String kind, UUID catalogId, String name, String change, @Nullable Long oldPriceCents,
                  @Nullable Long newPriceCents) {}

    record Preview(UUID locationId, long catalogVersion, int added, int changed, int deactivated, List<Change> changes) {}

    record Run(UUID locationId, UUID runId, int added, int changed, int deactivated, long menuVersion) {}

    record PublishResult(List<Run> runs) {}

    record MenuChanged(long menuVersion) {}

    private record PubItem(UUID id, String name, String taxCategory, String temp, int course, long priceCents,
                           @Nullable Integer prepS) {}

    private record PubGroup(UUID id, String name, int min, int max) {}

    private record PubOption(UUID id, UUID groupId, String name, long delta) {}

    private record StoreItem(String name, long priceCents, String taxCategory, int course, String temp, boolean active,
                             @Nullable Integer prepS) {}

    private record StoreGroup(String name, int min, int max) {}

    private record StoreOption(String name, long delta, boolean active) {}

    /** What one store would get, and how that differs from what it has. */
    private record Plan(UUID location, List<PubItem> items, List<PubGroup> groups, List<PubOption> options,
                        Map<UUID, Map<UUID, Integer>> links, Map<String, UUID> mapped, List<UUID> itemsOff,
                        List<UUID> optionsOff, List<UUID> groupsOff, Set<UUID> touched, List<UUID> stale,
                        List<Change> changes, int added, int changed, int deactivated, MenuPlan menus) {}

    /** Slice B8: one catalog menu as a store would get it. Sections hold catalog item ids, already limited to the
     * items published at that store. */
    private record PubMenu(UUID id, String name, List<String> channels, List<CatalogMenuController.Window> hours,
                           List<PubSection> sections) {}

    private record PubSection(String name, List<UUID> catalogItems) {}

    /** Slice B8: menus to write, the store menus to turn off, and forgotten publications of removed store menus. */
    private record MenuPlan(List<PubMenu> menus, Map<UUID, UUID> mapped, Set<UUID> touched, List<UUID> off, List<UUID> stale,
                            List<Change> changes, int added, int changed) {}

    private static final String MENU = "MENU";

    private static final String ITEM = "ITEM";
    private static final String GROUP = "GROUP";
    private static final String OPTION = "OPTION";

    /** Live catalog rows (alias {@code x}) sold at a store: params merchant, location, location. */
    private static final String COVERS = """
            x.merchant_id = ? and x.archived_at is null and (x.owner_scope_kind = 'MERCHANT'
              or (x.owner_scope_kind = 'LOCATION' and x.owner_scope_id = ?)
              or (x.owner_scope_kind = 'GROUP' and x.owner_scope_id in (
                    select gm.group_id from location_group_member gm join location_group lg on lg.id = gm.group_id
                    where gm.location_id = ? and lg.archived_at is null)))""";

    private final JdbcClient db;
    private final AdminAccess access;
    private final AuditLog audit;
    private final RealtimePublisher realtime;

    CatalogPublishController(JdbcClient db, AdminAccess access, AuditLog audit, RealtimePublisher realtime) {
        this.db = db;
        this.access = access;
        this.audit = audit;
        this.realtime = realtime;
    }

    @GetMapping(path = "/admin/catalog/publish/preview", version = "1")
    @Transactional(readOnly = true)
    Preview preview(@RequestAttribute(AdminPrincipal.ATTRIBUTE) AdminPrincipal admin, @RequestParam("locationId") UUID locationId) {
        access.requireOwnScope(admin, ScopeKind.LOCATION, locationId);
        requirePublish(admin, locationId);
        long version = db.sql("select catalog_version from merchant where id = ?").params(admin.merchantId())
                .query(Long.class).single();
        Plan p = plan(admin.merchantId(), locationId);
        return new Preview(locationId, version, p.added(), p.changed(), p.deactivated(), p.changes());
    }

    @PostMapping(path = "/admin/catalog/publish", version = "1")
    @Transactional
    PublishResult publish(@RequestAttribute(AdminPrincipal.ATTRIBUTE) AdminPrincipal admin, @RequestBody PublishRequest body) {
        List<UUID> requested = body.locationIds();
        if (requested == null || requested.isEmpty() || requested.size() > 500) {
            throw AdminDenied.badRequest();
        }
        Set<UUID> locations = new LinkedHashSet<>(requested);
        for (UUID l : locations) {
            access.requireOwnScope(admin, ScopeKind.LOCATION, l); // every foreign id is 404 before any 403
        }
        for (UUID l : locations) {
            requirePublish(admin, l);
        }
        Long expected = body.catalogVersion();
        if (expected == null) {
            throw AdminDenied.preconditionRequired();
        }
        // Catalog writes bump this row (V17 triggers), so holding it keeps the catalog still while we copy it.
        long version = db.sql("select catalog_version from merchant where id = ? for update").params(admin.merchantId())
                .query(Long.class).single();
        if (version != expected) {
            throw AdminDenied.preconditionFailed();
        }
        List<Plan> plans = new ArrayList<>();
        for (UUID l : locations) {
            plans.add(plan(admin.merchantId(), l)); // any 422 aborts the whole publish before a single write
        }
        List<Run> runs = new ArrayList<>();
        for (Plan p : plans) {
            runs.add(apply(admin, p, version));
        }
        return new PublishResult(runs);
    }

    // --- planning (read only) ---

    private Plan plan(UUID merchant, UUID location) {
        String currency = db.sql("select currency from location where id = ?").params(location).query(String.class).single();

        List<PubItem> items = new ArrayList<>();
        db.sql("""
                select x.id, x.name, x.tax_category, x.temp, x.default_course, x.base_price_cents, x.currency, x.prep_s,
                       (select p.price_cents from location l
                          join price_level pl on pl.id = l.price_level_id and pl.archived_at is null
                          join catalog_price_level_price p on p.price_level_id = pl.id and p.item_id = x.id
                        where l.id = ?) as level_cents,
                       (select o.price_cents from catalog_price_override o where o.item_id = x.id and o.location_id = ?) as override_cents
                from catalog_item x where""" + " " + COVERS + " order by x.id")
                .params(location, location, merchant, location, location)
                .query((rs, n) -> {
                    CatalogPrice.Resolved r;
                    try {
                        r = CatalogPrice.resolve(rs.getString("currency"), currency, rs.getLong("base_price_cents"),
                                rs.getObject("level_cents", Long.class), rs.getObject("override_cents", Long.class));
                    } catch (IllegalArgumentException e) {
                        throw AdminDenied.unprocessable(); // priced in another currency than the store
                    }
                    items.add(new PubItem(rs.getObject("id", UUID.class), rs.getString("name"), rs.getString("tax_category"),
                            rs.getString("temp"), rs.getInt("default_course"), r.priceCents(),
                            rs.getObject("prep_s", Integer.class)));
                    return n;
                }).list();

        List<PubGroup> groups = db.sql("select x.id, x.name, x.min_select, x.max_select from catalog_modifier_group x where "
                        + COVERS + " order by x.id")
                .params(merchant, location, location)
                .query((rs, n) -> new PubGroup(rs.getObject("id", UUID.class), rs.getString("name"), rs.getInt("min_select"),
                        rs.getInt("max_select")))
                .list();
        Map<UUID, PubGroup> groupsById = new HashMap<>();
        groups.forEach(g -> groupsById.put(g.id(), g));

        List<PubOption> options = new ArrayList<>();
        db.sql("""
                select o.id, o.group_id, o.name, o.price_delta_cents, o.currency,
                       (select v.price_delta_cents from catalog_option_price_override v
                        where v.option_id = o.id and v.location_id = ?) as override_cents
                from catalog_modifier_option o join catalog_modifier_group x on x.id = o.group_id
                where o.archived_at is null and""" + " " + COVERS + " order by o.sort, o.created_at, o.id")
                .params(location, merchant, location, location)
                .query((rs, n) -> {
                    if (!currency.equals(rs.getString("currency"))) {
                        throw AdminDenied.unprocessable();
                    }
                    options.add(new PubOption(rs.getObject("id", UUID.class), rs.getObject("group_id", UUID.class),
                            rs.getString("name"), CatalogModifierPrice.delta(rs.getLong("price_delta_cents"),
                                    rs.getObject("override_cents", Long.class))));
                    return n;
                }).list();

        Set<UUID> itemIds = new HashSet<>();
        items.forEach(i -> itemIds.add(i.id()));
        Map<UUID, Map<UUID, Integer>> links = new LinkedHashMap<>();
        items.forEach(i -> links.put(i.id(), new LinkedHashMap<>()));
        db.sql("""
                select l.item_id, l.group_id, l.sort from catalog_item_modifier_group l join catalog_item i on i.id = l.item_id
                where i.merchant_id = ? order by l.sort, l.group_id""")
                .params(merchant)
                .query((rs, n) -> {
                    UUID item = rs.getObject("item_id", UUID.class);
                    UUID group = rs.getObject("group_id", UUID.class);
                    if (itemIds.contains(item) && groupsById.containsKey(group)) {
                        Objects.requireNonNull(links.get(item)).put(group, rs.getInt("sort"));
                    }
                    return n;
                }).list();

        // The cheapest line a guest could ring up must not be below zero.
        Map<UUID, List<Long>> deltasByGroup = new HashMap<>();
        options.forEach(o -> deltasByGroup.computeIfAbsent(o.groupId(), k -> new ArrayList<>()).add(o.delta()));
        for (PubItem i : items) {
            List<CatalogModifierPrice.Choice> choices = new ArrayList<>();
            for (UUID g : Objects.requireNonNull(links.get(i.id())).keySet()) {
                PubGroup pg = Objects.requireNonNull(groupsById.get(g));
                choices.add(new CatalogModifierPrice.Choice(pg.min(), pg.max(), deltasByGroup.getOrDefault(g, List.of())));
            }
            try {
                CatalogModifierPrice.cheapest(i.priceCents(), choices);
            } catch (IllegalArgumentException | ArithmeticException e) {
                throw AdminDenied.unprocessable();
            }
        }

        // What the store has now.
        Map<String, UUID> mapped = new HashMap<>();
        Map<UUID, UUID> groupCatalogOf = new HashMap<>(); // store group -> catalog group
        db.sql("select catalog_kind, catalog_id, store_row_id from catalog_publication where location_id = ? and catalog_kind <> 'MENU'")
                .params(location)
                .query((rs, n) -> {
                    String kind = rs.getString("catalog_kind");
                    UUID catalogId = rs.getObject("catalog_id", UUID.class);
                    UUID storeRow = rs.getObject("store_row_id", UUID.class);
                    mapped.put(key(kind, catalogId), storeRow);
                    if (GROUP.equals(kind)) {
                        groupCatalogOf.put(storeRow, catalogId);
                    }
                    return n;
                }).list();
        Map<UUID, StoreItem> storeItems = new HashMap<>();
        db.sql("select id, name, price_cents, tax_category, default_course, temp, active, prep_s from menu_item where location_id = ?")
                .params(location)
                .query((rs, n) -> storeItems.put(rs.getObject("id", UUID.class), new StoreItem(rs.getString("name"),
                        rs.getLong("price_cents"), rs.getString("tax_category"), rs.getInt("default_course"), rs.getString("temp"),
                        rs.getBoolean("active"), rs.getObject("prep_s", Integer.class))))
                .list();
        Map<UUID, StoreGroup> storeGroups = new HashMap<>();
        db.sql("select id, name, min_select, max_select from modifier_group where location_id = ?")
                .params(location)
                .query((rs, n) -> storeGroups.put(rs.getObject("id", UUID.class),
                        new StoreGroup(rs.getString("name"), rs.getInt("min_select"), rs.getInt("max_select"))))
                .list();
        Map<UUID, StoreOption> storeOptions = new HashMap<>();
        db.sql("""
                select o.id, o.name, o.price_delta_cents, o.active from modifier_option o
                join modifier_group g on g.id = o.modifier_group_id where g.location_id = ?""")
                .params(location)
                .query((rs, n) -> storeOptions.put(rs.getObject("id", UUID.class),
                        new StoreOption(rs.getString("name"), rs.getLong("price_delta_cents"), rs.getBoolean("active"))))
                .list();
        Map<UUID, Map<UUID, Integer>> storeLinks = new HashMap<>(); // store item -> catalog group -> sort
        Set<UUID> linkedStoreGroups = new HashSet<>();
        db.sql("""
                select l.menu_item_id, l.modifier_group_id, l.sort from menu_item_modifier_group l
                join menu_item mi on mi.id = l.menu_item_id where mi.location_id = ?""")
                .params(location)
                .query((rs, n) -> {
                    UUID storeGroup = rs.getObject("modifier_group_id", UUID.class);
                    UUID catalogGroup = groupCatalogOf.get(storeGroup);
                    if (catalogGroup != null) {
                        linkedStoreGroups.add(storeGroup);
                        storeLinks.computeIfAbsent(rs.getObject("menu_item_id", UUID.class), k -> new HashMap<>())
                                .put(catalogGroup, rs.getInt("sort"));
                    }
                    return n;
                }).list();

        // A publication whose store row is gone (removed by hand) is forgotten, and the row is made again.
        List<UUID> stale = new ArrayList<>();
        mapped.entrySet().removeIf(e -> {
            UUID row = e.getValue();
            boolean exists = e.getKey().startsWith(ITEM + ":") ? storeItems.containsKey(row)
                    : e.getKey().startsWith(GROUP + ":") ? storeGroups.containsKey(row) : storeOptions.containsKey(row);
            if (!exists) {
                stale.add(row);
            }
            return !exists;
        });

        Set<UUID> touched = new HashSet<>(); // catalog ids added or changed: only these rows are written
        List<Change> changes = new ArrayList<>();
        int added = 0;
        int changed = 0;
        for (PubItem i : items) {
            UUID storeId = mapped.get(key(ITEM, i.id()));
            StoreItem s = storeId == null ? null : storeItems.get(storeId);
            if (storeId == null || s == null) {
                added++;
                touched.add(i.id());
                changes.add(new Change(ITEM, i.id(), i.name(), "ADDED", null, i.priceCents()));
                continue;
            }
            boolean differs = !s.name().equals(i.name()) || s.priceCents() != i.priceCents()
                    || !s.taxCategory().equals(i.taxCategory()) || s.course() != i.course() || !s.temp().equals(i.temp())
                    || !s.active() || !Objects.equals(s.prepS(), i.prepS()) || !storeLinks.getOrDefault(storeId, Map.of()).equals(links.get(i.id()));
            if (differs) {
                changed++;
                touched.add(i.id());
                changes.add(new Change(ITEM, i.id(), i.name(), "CHANGED", s.priceCents(), i.priceCents()));
            }
        }
        for (PubGroup g : groups) {
            UUID storeId = mapped.get(key(GROUP, g.id()));
            StoreGroup s = storeId == null ? null : storeGroups.get(storeId);
            if (storeId == null || s == null) {
                added++;
                touched.add(g.id());
                changes.add(new Change(GROUP, g.id(), g.name(), "ADDED", null, null));
            } else if (!s.name().equals(g.name()) || s.min() != g.min() || s.max() != g.max()) {
                changed++;
                touched.add(g.id());
                changes.add(new Change(GROUP, g.id(), g.name(), "CHANGED", null, null));
            }
        }
        for (PubOption o : options) {
            UUID storeId = mapped.get(key(OPTION, o.id()));
            StoreOption s = storeId == null ? null : storeOptions.get(storeId);
            if (storeId == null || s == null) {
                added++;
                touched.add(o.id());
                changes.add(new Change(OPTION, o.id(), o.name(), "ADDED", null, o.delta()));
            } else if (!s.name().equals(o.name()) || s.delta() != o.delta() || !s.active()) {
                changed++;
                touched.add(o.id());
                changes.add(new Change(OPTION, o.id(), o.name(), "CHANGED", s.delta(), o.delta()));
            }
        }

        Set<UUID> publishedItems = itemIds;
        Set<UUID> publishedGroups = groupsById.keySet();
        Set<UUID> publishedOptions = new HashSet<>();
        options.forEach(o -> publishedOptions.add(o.id()));
        List<UUID> itemsOff = new ArrayList<>();
        List<UUID> optionsOff = new ArrayList<>();
        List<UUID> groupsOff = new ArrayList<>();
        for (Map.Entry<String, UUID> e : mapped.entrySet()) {
            String kind = e.getKey().substring(0, e.getKey().indexOf(':'));
            UUID catalogId = UUID.fromString(e.getKey().substring(e.getKey().indexOf(':') + 1));
            UUID storeId = e.getValue();
            if (ITEM.equals(kind) && !publishedItems.contains(catalogId)) {
                StoreItem s = storeItems.get(storeId);
                if (s != null && s.active()) {
                    itemsOff.add(storeId);
                    changes.add(new Change(ITEM, catalogId, s.name(), "DEACTIVATED", s.priceCents(), null));
                }
            } else if (OPTION.equals(kind) && !publishedOptions.contains(catalogId)) {
                StoreOption s = storeOptions.get(storeId);
                if (s != null && s.active()) {
                    optionsOff.add(storeId);
                    changes.add(new Change(OPTION, catalogId, s.name(), "DEACTIVATED", s.delta(), null));
                }
            } else if (GROUP.equals(kind) && !publishedGroups.contains(catalogId) && linkedStoreGroups.contains(storeId)) {
                StoreGroup s = storeGroups.get(storeId);
                groupsOff.add(storeId);
                changes.add(new Change(GROUP, catalogId, s == null ? "" : s.name(), "DEACTIVATED", null, null));
            }
        }
        MenuPlan menus = menuPlan(merchant, location, itemIds, mapped);
        changes.addAll(menus.changes());
        int deactivated = itemsOff.size() + optionsOff.size() + groupsOff.size() + menus.off().size();
        return new Plan(location, items, groups, options, links, mapped, itemsOff, optionsOff, groupsOff, touched, stale,
                changes, added + menus.added(), changed + menus.changed(), deactivated, menus);
    }

    /** Slice B8: live covering menus vs the store's copies. Children (channels, hours, sections) are compared whole. */
    private MenuPlan menuPlan(UUID merchant, UUID location, Set<UUID> publishedItems, Map<String, UUID> mappedRows) {
        record Head(UUID id, String name) {}
        List<Head> heads = db.sql("select x.id, x.name from catalog_menu x where " + COVERS + " order by x.id")
                .params(merchant, location, location)
                .query((rs, n) -> new Head(rs.getObject("id", UUID.class), rs.getString("name"))).list();
        List<PubMenu> menus = new ArrayList<>();
        for (Head h : heads) {
            List<String> channels = db.sql("select channel from catalog_menu_channel where menu_id = ? order by channel")
                    .params(h.id()).query(String.class).list();
            List<PubSection> sections = sections(h.id(), true).stream()
                    .map(s -> new PubSection(s.name(), s.catalogItems().stream().filter(publishedItems::contains).toList()))
                    .toList();
            menus.add(new PubMenu(h.id(), h.name(), channels, windows("catalog_menu_hours", h.id()), sections));
        }

        Map<UUID, UUID> catalogItemOf = new HashMap<>(); // store item -> catalog item
        mappedRows.forEach((k, v) -> {
            if (k.startsWith(ITEM + ":")) {
                catalogItemOf.put(v, UUID.fromString(k.substring(ITEM.length() + 1)));
            }
        });
        Map<UUID, UUID> mapped = new HashMap<>(); // catalog menu -> store menu
        List<UUID> stale = new ArrayList<>();
        db.sql("""
                select p.catalog_id, p.store_row_id, m.id is not null as present from catalog_publication p
                left join menu m on m.id = p.store_row_id where p.location_id = ? and p.catalog_kind = 'MENU'""")
                .params(location).query((rs, n) -> {
                    UUID row = rs.getObject("store_row_id", UUID.class);
                    if (rs.getBoolean("present")) {
                        mapped.put(rs.getObject("catalog_id", UUID.class), row);
                    } else {
                        stale.add(row);
                    }
                    return n;
                }).list();

        Set<UUID> touched = new HashSet<>();
        List<Change> changes = new ArrayList<>();
        int added = 0;
        int changed = 0;
        Set<UUID> wanted = new HashSet<>();
        for (PubMenu m : menus) {
            wanted.add(m.id());
            UUID storeId = mapped.get(m.id());
            if (storeId == null) {
                added++;
                touched.add(m.id());
                changes.add(new Change(MENU, m.id(), m.name(), "ADDED", null, null));
                continue;
            }
            StoreMenu s = storeMenu(storeId);
            List<PubSection> storeSections = sections(storeId, false).stream()
                    .map(x -> new PubSection(x.name(), x.catalogItems().stream().map(i -> catalogItemOf.getOrDefault(i, i)).toList()))
                    .toList();
            boolean differs = !s.active() || !s.name().equals(m.name())
                    || !db.sql("select channel from menu_channel where menu_id = ? order by channel").params(storeId)
                            .query(String.class).list().equals(m.channels())
                    || !windows("menu_hours", storeId).equals(m.hours()) || !storeSections.equals(m.sections());
            if (differs) {
                changed++;
                touched.add(m.id());
                changes.add(new Change(MENU, m.id(), m.name(), "CHANGED", null, null));
            }
        }
        List<UUID> off = new ArrayList<>();
        for (Map.Entry<UUID, UUID> e : mapped.entrySet()) {
            StoreMenu s = storeMenu(e.getValue());
            if (!wanted.contains(e.getKey()) && s.active()) {
                off.add(e.getValue());
                changes.add(new Change(MENU, e.getKey(), s.name(), "DEACTIVATED", null, null));
            }
        }
        return new MenuPlan(menus, mapped, touched, off, stale, changes, added, changed);
    }

    private record StoreMenu(String name, boolean active) {}

    private StoreMenu storeMenu(UUID id) {
        return db.sql("select name, active from menu where id = ?").params(id)
                .query((rs, n) -> new StoreMenu(rs.getString("name"), rs.getBoolean("active"))).single();
    }

    private List<CatalogMenuController.Window> windows(String table, UUID menu) {
        return db.sql("select dow_mask, start_local, end_local from " + table
                        + " where menu_id = ? order by start_local, dow_mask, end_local")
                .params(menu).query((rs, n) -> new CatalogMenuController.Window(rs.getInt("dow_mask"),
                        rs.getObject("start_local", LocalTime.class), rs.getObject("end_local", LocalTime.class)))
                .list();
    }

    /** A menu's sections in order, each with its item ids in order (catalog ids on the catalog side, store ids on the
     * store side). */
    private List<PubSection> sections(UUID menu, boolean catalog) {
        String sql = catalog
                ? """
                  select s.id, s.name, si.item_id as item from catalog_menu_section s
                  left join catalog_menu_section_item si on si.section_id = s.id where s.menu_id = ? order by s.sort, s.id, si.sort"""
                : """
                  select s.id, s.name, si.menu_item_id as item from menu_section s
                  left join menu_section_item si on si.section_id = s.id where s.menu_id = ? order by s.sort, s.id, si.sort""";
        Map<UUID, String> names = new LinkedHashMap<>();
        Map<UUID, List<UUID>> items = new LinkedHashMap<>();
        db.sql(sql).params(menu).query((rs, n) -> {
            UUID section = rs.getObject("id", UUID.class);
            names.put(section, rs.getString("name"));
            List<UUID> list = items.computeIfAbsent(section, k -> new ArrayList<>());
            UUID item = rs.getObject("item", UUID.class);
            if (item != null) {
                list.add(item);
            }
            return n;
        }).list();
        List<PubSection> out = new ArrayList<>();
        names.forEach((id, name) -> out.add(new PubSection(name, List.copyOf(items.getOrDefault(id, List.of())))));
        return out;
    }

    // --- writing ---

    private Run apply(AdminPrincipal admin, Plan p, long catalogVersion) {
        UUID location = p.location();
        Map<String, UUID> mapped = new HashMap<>(p.mapped());
        for (UUID row : p.stale()) {
            db.sql("delete from catalog_publication where location_id = ? and store_row_id = ?").params(location, row).update();
        }

        for (PubGroup g : p.groups()) {
            if (!p.touched().contains(g.id())) {
                continue;
            }
            UUID storeId = mapped.get(key(GROUP, g.id()));
            if (storeId == null) {
                storeId = UUID.randomUUID();
                db.sql("insert into modifier_group(id, location_id, name, min_select, max_select) values (?, ?, ?, ?, ?)")
                        .params(storeId, location, g.name(), g.min(), g.max()).update();
                remember(GROUP, g.id(), location, storeId, mapped);
            } else {
                db.sql("update modifier_group set name = ?, min_select = ?, max_select = ? where id = ? and location_id = ?")
                        .params(g.name(), g.min(), g.max(), storeId, location).update();
            }
        }
        for (PubOption o : p.options()) {
            if (!p.touched().contains(o.id())) {
                continue;
            }
            UUID storeId = mapped.get(key(OPTION, o.id()));
            if (storeId == null) {
                storeId = UUID.randomUUID();
                db.sql("insert into modifier_option(id, modifier_group_id, name, price_delta_cents, active) values (?, ?, ?, ?, true)")
                        .params(storeId, Objects.requireNonNull(mapped.get(key(GROUP, o.groupId()))), o.name(), o.delta()).update();
                remember(OPTION, o.id(), location, storeId, mapped);
            } else {
                db.sql("update modifier_option set name = ?, price_delta_cents = ?, active = true where id = ? "
                        + "and modifier_group_id in (select id from modifier_group where location_id = ?)")
                        .params(o.name(), o.delta(), storeId, location).update();
            }
        }
        for (PubItem i : p.items()) {
            if (!p.touched().contains(i.id())) {
                continue;
            }
            UUID storeId = mapped.get(key(ITEM, i.id()));
            if (storeId == null) {
                storeId = UUID.randomUUID();
                db.sql("""
                        insert into menu_item(id, location_id, name, price_cents, tax_category, default_course, temp, active, prep_s)
                        values (?, ?, ?, ?, ?, ?, ?, true, ?)""")
                        .params(java.util.Arrays.asList(storeId, location, i.name(), i.priceCents(), i.taxCategory(), i.course(),
                                i.temp(), i.prepS()))
                        .update();
                remember(ITEM, i.id(), location, storeId, mapped);
            } else {
                // Only catalog fields: station, visibility and inventory links stay the store's own.
                db.sql("""
                        update menu_item set name = ?, price_cents = ?, tax_category = ?, default_course = ?, temp = ?,
                                             prep_s = ?, active = true, version = version + 1 where id = ? and location_id = ?""")
                        .params(java.util.Arrays.asList(i.name(), i.priceCents(), i.taxCategory(), i.course(), i.temp(),
                                i.prepS(), storeId, location))
                        .update();
            }
            // Re-link: drop this item's links to catalog-made groups, then add the wanted ones. Hand-made links stay.
            db.sql("""
                    delete from menu_item_modifier_group where menu_item_id = ? and modifier_group_id in (
                        select store_row_id from catalog_publication where catalog_kind = 'GROUP' and location_id = ?)""")
                    .params(storeId, location).update();
            for (Map.Entry<UUID, Integer> link : Objects.requireNonNull(p.links().get(i.id())).entrySet()) {
                db.sql("insert into menu_item_modifier_group(menu_item_id, modifier_group_id, sort) values (?, ?, ?)")
                        .params(storeId, Objects.requireNonNull(mapped.get(key(GROUP, link.getKey()))), link.getValue()).update();
            }
        }
        for (UUID storeItem : p.itemsOff()) {
            db.sql("update menu_item set active = false, version = version + 1 where id = ?").params(storeItem).update();
        }
        for (UUID storeOption : p.optionsOff()) {
            db.sql("update modifier_option set active = false where id = ?").params(storeOption).update();
        }
        for (UUID storeGroup : p.groupsOff()) {
            db.sql("delete from menu_item_modifier_group where modifier_group_id = ?").params(storeGroup).update();
        }
        applyMenus(p.menus(), location, mapped);

        long menuVersion;
        if (p.added() + p.changed() + p.deactivated() == 0) {
            // Nothing changed: devices need not reload.
            menuVersion = db.sql("select menu_version from location where id = ?").params(location).query(Long.class).single();
        } else {
            menuVersion = db.sql("update location set menu_version = menu_version + 1 where id = ? returning menu_version")
                    .params(location).query(Long.class).single();
            realtime.publish(location, Topics.MENU, () -> new MenuChanged(menuVersion));
        }
        UUID runId = UUID.randomUUID();
        db.sql("""
                insert into publish_run(id, merchant_id, location_id, catalog_version, actor_user_id, added, changed, deactivated)
                values (?, ?, ?, ?, ?, ?, ?, ?)""")
                .params(runId, admin.merchantId(), location, catalogVersion, admin.userId(), p.added(), p.changed(), p.deactivated())
                .update();
        Map<String, Object> after = new LinkedHashMap<>();
        after.put("catalogVersion", catalogVersion);
        after.put("menuVersion", menuVersion);
        after.put("added", p.added());
        after.put("changed", p.changed());
        after.put("deactivated", p.deactivated());
        audit.record(new AuditLog.Entry(admin.merchantId(), location, AuditLog.Actor.user(admin.userId()), null,
                "CATALOG_PUBLISHED", "publish_run", runId, null, after));
        return new Run(location, runId, p.added(), p.changed(), p.deactivated(), menuVersion);
    }

    /** Slice B8: menus are updated in place and turned off, never deleted; their children are replaced whole. */
    private void applyMenus(MenuPlan p, UUID location, Map<String, UUID> mapped) {
        for (UUID row : p.stale()) {
            db.sql("delete from catalog_publication where location_id = ? and store_row_id = ?").params(location, row).update();
        }
        for (PubMenu m : p.menus()) {
            if (!p.touched().contains(m.id())) {
                continue;
            }
            UUID storeId = p.mapped().get(m.id());
            if (storeId == null) {
                storeId = UUID.randomUUID();
                db.sql("insert into menu(id, location_id, name, active) values (?, ?, ?, true)").params(storeId, location, m.name())
                        .update();
                remember(MENU, m.id(), location, storeId, mapped);
            } else {
                db.sql("update menu set name = ?, active = true where id = ? and location_id = ?").params(m.name(), storeId, location)
                        .update();
                db.sql("delete from menu_section_item where section_id in (select id from menu_section where menu_id = ?)")
                        .params(storeId).update();
                db.sql("delete from menu_section where menu_id = ?").params(storeId).update();
                db.sql("delete from menu_hours where menu_id = ?").params(storeId).update();
                db.sql("delete from menu_channel where menu_id = ?").params(storeId).update();
            }
            for (String c : m.channels()) {
                db.sql("insert into menu_channel(menu_id, channel) values (?, ?)").params(storeId, c).update();
            }
            for (CatalogMenuController.Window w : m.hours()) {
                db.sql("insert into menu_hours(menu_id, dow_mask, start_local, end_local) values (?, ?, ?, ?)")
                        .params(storeId, w.mask(), w.start(), w.end()).update();
            }
            for (int i = 0; i < m.sections().size(); i++) {
                PubSection sec = m.sections().get(i);
                UUID section = UUID.randomUUID();
                db.sql("insert into menu_section(id, menu_id, name, sort) values (?, ?, ?, ?)").params(section, storeId, sec.name(), i)
                        .update();
                for (int j = 0; j < sec.catalogItems().size(); j++) {
                    db.sql("insert into menu_section_item(section_id, menu_item_id, sort) values (?, ?, ?)")
                            .params(section, Objects.requireNonNull(mapped.get(key(ITEM, sec.catalogItems().get(j)))), j).update();
                }
            }
        }
        for (UUID storeMenu : p.off()) {
            db.sql("update menu set active = false where id = ? and location_id = ?").params(storeMenu, location).update();
        }
    }

    private void remember(String kind, UUID catalogId, UUID location, UUID storeId, Map<String, UUID> mapped) {
        db.sql("insert into catalog_publication(catalog_kind, catalog_id, location_id, store_row_id) values (?, ?, ?, ?)")
                .params(kind, catalogId, location, storeId).update();
        mapped.put(key(kind, catalogId), storeId);
    }

    private void requirePublish(AdminPrincipal admin, UUID location) {
        if (!access.at(admin, ScopeKind.LOCATION, location).contains(Permission.MENU_PUBLISH)) {
            throw AdminDenied.forbidden();
        }
    }

    private static String key(String kind, UUID catalogId) {
        return kind + ":" + catalogId;
    }
}
