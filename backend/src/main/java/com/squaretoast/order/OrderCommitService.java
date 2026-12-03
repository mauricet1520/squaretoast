package com.squaretoast.order;

import com.squaretoast.domain.menu.InvalidModifierSelectionException;
import com.squaretoast.domain.menu.InventoryDemand;
import com.squaretoast.domain.menu.LineDemand;
import com.squaretoast.domain.menu.MenuItem;
import com.squaretoast.domain.menu.ModifierSelection;
import com.squaretoast.menu.AvailabilityEvents;
import com.squaretoast.menu.LocationMenu;
import com.squaretoast.menu.MenuRepository;
import com.squaretoast.realtime.RealtimePublisher;
import com.squaretoast.realtime.Topics;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.SortedMap;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Commits an order in one transaction: OPEN -> COMMITTED, modifier rules checked, and inventory decremented in
 * ascending id order with a guarded UPDATE. Any shortfall throws and rolls the whole order back (plan §4).
 */
@Service
public class OrderCommitService {

    private final JdbcClient jdbc;
    private final MenuRepository menus;
    private final RealtimePublisher realtime;

    OrderCommitService(JdbcClient jdbc, MenuRepository menus, RealtimePublisher realtime) {
        this.jdbc = jdbc;
        this.menus = menus;
        this.realtime = realtime;
    }

    @Transactional
    public void commit(UUID orderId) {
        commit(orderId, null);
    }

    /** Commits only an order of {@code location}; another location's order is reported as not found. */
    @Transactional
    public void commitAt(UUID orderId, UUID location) {
        commit(orderId, location);
    }

    private void commit(UUID orderId, @Nullable UUID onlyAt) {
        // Row lock on the order first: a second commit of the same order waits here, then finds it not OPEN.
        Optional<UUID> found = jdbc.sql("""
                update orders set status = 'COMMITTED', committed_at = now(), version = version + 1
                where id = ? and status = 'OPEN' and (cast(? as uuid) is null or location_id = ?) returning location_id""")
                .params(Arrays.asList(orderId, onlyAt, onlyAt)).query(UUID.class).optional();
        if (found.isEmpty()) {
            boolean exists = jdbc.sql("select count(*) from orders where id = ? and (cast(? as uuid) is null or location_id = ?)")
                    .params(Arrays.asList(orderId, onlyAt, onlyAt)).query(Long.class).single() > 0;
            throw exists ? new CommitException.Conflict("ORDER_NOT_OPEN", null) : new CommitException.NotFound(orderId);
        }
        UUID location = found.get();
        LocationMenu menu = menus.load(location).orElseThrow();

        List<Placed> placed = lines(orderId, menu);
        SortedMap<UUID, Long> demand = InventoryDemand.of(placed.stream().map(Placed::demand).toList());
        for (Map.Entry<UUID, Long> d : demand.entrySet()) {
            int updated = jdbc.sql("""
                    update inventory_item
                    set on_hand = case when tracked then on_hand - :qty else on_hand end, version = version + 1
                    where id = :id and location_id = :loc and not manually_86ed and (not tracked or on_hand >= :qty)""")
                    .param("qty", d.getValue()).param("id", d.getKey()).param("loc", location)
                    .update();
            if (updated == 0) {
                boolean manual = jdbc.sql("select manually_86ed from inventory_item where id = ? and location_id = ?")
                        .params(d.getKey(), location).query(Boolean.class).optional().orElse(false);
                throw new CommitException.Conflict(manual ? "ITEM_86ED" : "OVERSOLD", d.getKey());
            }
        }
        // B13: what one unit of each line took, so a void restocks exactly that even after a recipe edit
        for (Placed p : placed) {
            LineDemand one = new LineDemand(p.demand().item(), 1, p.demand().optionIds());
            for (Map.Entry<UUID, Long> d : InventoryDemand.of(List.of(one)).entrySet()) {
                jdbc.sql("insert into order_line_consumption(line_id, inventory_item_id, qty_per_unit) values (?, ?, ?)")
                        .params(p.lineId(), d.getKey(), d.getValue()).update();
            }
        }
        if (!demand.isEmpty()) {
            realtime.publish(location, AvailabilityEvents.TOPIC,
                    () -> AvailabilityEvents.payload(menus.load(location).orElseThrow(), demand.keySet()));
        }
        boolean guestOrder = jdbc.sql("select origin_device_id is null from orders where id = ?")
                .params(orderId).query(Boolean.class).single();
        if (guestOrder) { // Slice 13: every POS drops its Accept button and shows the new check
            realtime.publish(location, Topics.ORDER, () -> new Accepted(orderId, "ACCEPTED"));
        }
    }

    /** What the POS and kitchen hear when staff accept a guest QR order. */
    record Accepted(UUID orderId, String status) {}

    private record Placed(UUID lineId, LineDemand demand) {}

    private List<Placed> lines(UUID orderId, LocationMenu menu) {
        record Line(UUID id, UUID menuItemId, int qty) {}
        // B13: a void made before the commit (a guest order not yet accepted) lowers what the commit takes
        List<Line> lines = jdbc.sql("""
                select l.id, l.menu_item_id,
                       l.qty - coalesce((select sum(v.qty) from order_line_void v where v.line_id = l.id), 0) as qty
                from order_line l where l.order_id = ? order by l.id""")
                .param(orderId)
                .query((rs, n) -> new Line(rs.getObject("id", UUID.class), rs.getObject("menu_item_id", UUID.class), rs.getInt("qty")))
                .list().stream().filter(l -> l.qty() > 0).toList();
        // Structural limits first (plan S7-6): a line priced below zero would break the check's balance.
        boolean negative = jdbc.sql("""
                select exists (select 1 from order_line l where l.order_id = ? and l.unit_price_cents
                    + coalesce((select sum(m.price_delta_cents) from order_line_modifier m where m.order_line_id = l.id), 0) < 0)""")
                .param(orderId).query(Boolean.class).single();
        if (lines.size() > OrderLimits.MAX_LINES || negative || lines.stream().anyMatch(l -> l.qty() > OrderLimits.MAX_QTY)) {
            throw new CommitException.Rejected("INVALID_LINE", null);
        }
        Map<UUID, List<UUID>> chosen = new HashMap<>();
        jdbc.sql("""
                select m.order_line_id, m.modifier_option_id
                from order_line_modifier m join order_line l on l.id = m.order_line_id
                where l.order_id = ? order by m.id""")
                .param(orderId)
                .query((rs, n) -> chosen.computeIfAbsent(rs.getObject("order_line_id", UUID.class), k -> new ArrayList<>())
                        .add(rs.getObject("modifier_option_id", UUID.class)))
                .list();

        List<Placed> result = new ArrayList<>();
        for (Line line : lines) {
            MenuItem item = menu.item(line.menuItemId())
                    .orElseThrow(() -> new CommitException.Rejected("ITEM_NOT_AT_LOCATION", null));
            if (!item.active()) {
                throw new CommitException.Rejected("ITEM_INACTIVE", null);
            }
            List<UUID> options = chosen.getOrDefault(line.id(), List.of());
            try {
                ModifierSelection.validate(item, options);
            } catch (InvalidModifierSelectionException e) {
                throw new CommitException.Rejected("INVALID_MODIFIERS", e.reason().name());
            }
            result.add(new Placed(line.id(), new LineDemand(item, line.qty(), options)));
        }
        return result;
    }
}
