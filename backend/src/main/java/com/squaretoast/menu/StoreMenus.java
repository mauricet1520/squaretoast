package com.squaretoast.menu;

import com.squaretoast.menu.MenuHours.Window;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Slice B8: a store's published menus for one channel, and which items are open now. An item is open when it sits in
 * at least one active menu for that channel whose hours are open now. A store with no active menus at all keeps the
 * old behaviour: every item is open.
 */
@Component
public class StoreMenus {

    public static final String POS = "POS";
    public static final String QR = "QR";
    private static final List<String> DAYS = List.of("MON", "TUE", "WED", "THU", "FRI", "SAT", "SUN");
    private static final DateTimeFormatter HH_MM = DateTimeFormatter.ofPattern("HH:mm");

    public record HoursView(List<String> days, String start, String end) {}

    public record SectionView(String name, List<UUID> itemIds) {}

    public record MenuInfo(UUID id, String name, boolean openNow, List<HoursView> hours, List<SectionView> sections) {}

    /** What one channel shows. {@code openItems} is null when the store has no menus (everything open). */
    public record Snapshot(String timezone, @Nullable Instant nextChangeAt, List<MenuInfo> menus, @Nullable Set<UUID> openItems) {

        public boolean open(UUID item) {
            return openItems == null || openItems.contains(item);
        }
    }

    private record MenuRow(UUID id, String name) {}

    private final JdbcClient db;

    StoreMenus(JdbcClient db) {
        this.db = db;
    }

    public Snapshot load(UUID location, String channel, Instant now) {
        String timezone = db.sql("select timezone from location where id = ?").params(location).query(String.class).single();
        ZoneId zone = ZoneId.of(timezone);
        boolean any = db.sql("select count(*) from menu where location_id = ? and active").params(location)
                .query(Long.class).single() > 0;
        if (!any) {
            return new Snapshot(timezone, null, List.of(), null);
        }
        List<MenuRow> rows = db.sql("""
                select m.id, m.name from menu m join menu_channel c on c.menu_id = m.id and c.channel = ?
                where m.location_id = ? and m.active order by lower(m.name), m.id""")
                .params(channel, location).query((rs, n) -> new MenuRow(rs.getObject("id", UUID.class), rs.getString("name")))
                .list();
        List<MenuInfo> menus = new ArrayList<>();
        Set<UUID> open = new HashSet<>();
        Instant next = null;
        for (MenuRow r : rows) {
            List<Window> windows = db.sql("""
                    select dow_mask, start_local, end_local from menu_hours where menu_id = ?
                    order by start_local, dow_mask, end_local""")
                    .params(r.id()).query((rs, n) -> new Window(rs.getInt("dow_mask"),
                            rs.getObject("start_local", LocalTime.class), rs.getObject("end_local", LocalTime.class))).list();
            boolean openNow = MenuHours.openAt(windows, now, zone);
            Instant change = MenuHours.nextChangeAt(windows, now, zone);
            if (change != null && (next == null || change.isBefore(next))) {
                next = change;
            }
            List<SectionView> sections = sections(r.id());
            if (openNow) {
                sections.forEach(s -> open.addAll(s.itemIds()));
            }
            menus.add(new MenuInfo(r.id(), r.name(), openNow, windows.stream().map(StoreMenus::hours).toList(), sections));
        }
        return new Snapshot(timezone, next, menus, open);
    }

    private List<SectionView> sections(UUID menu) {
        record Row(UUID section, String name, @Nullable UUID item) {}
        List<Row> rows = db.sql("""
                select s.id, s.name, si.menu_item_id from menu_section s
                left join menu_section_item si on si.section_id = s.id
                where s.menu_id = ? order by s.sort, s.id, si.sort""")
                .params(menu).query((rs, n) -> new Row(rs.getObject("id", UUID.class), rs.getString("name"),
                        rs.getObject("menu_item_id", UUID.class))).list();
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
        names.forEach((id, name) -> out.add(new SectionView(name, List.copyOf(items.getOrDefault(id, List.of())))));
        return out;
    }

    private static HoursView hours(Window w) {
        List<String> days = new ArrayList<>();
        for (int i = 0; i < DAYS.size(); i++) {
            if ((w.daysMask() & (1 << i)) != 0) {
                days.add(DAYS.get(i));
            }
        }
        return new HoursView(days, w.start().format(HH_MM), w.end().format(HH_MM));
    }
}
