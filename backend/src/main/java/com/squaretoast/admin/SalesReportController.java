package com.squaretoast.admin;

import com.squaretoast.payment.OrderTotals;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Slice B14: the sales summary for one or more stores over business dates (the local date of sale). Net = gross −
 * voids − discounts − comps; discounts, comps, service charges and tax come from {@link OrderTotals}, the same math as
 * the bills. Only orders a store accepted count. Stores add up only within one currency. A store the person cannot
 * report on refuses the whole request.
 */
@RestController
class SalesReportController {

    static final int MAX_DAYS = 92;
    static final int MAX_STORES = 200;
    private static final int BATCH = 500;

    record Report(String from, String to, List<Store> stores, List<Rollup> rollups) {}

    record Store(UUID locationId, String name, String currency, List<Map<String, Object>> days, Map<String, Object> total) {}

    record Rollup(String currency, Map<String, Object> total) {}

    private record Sold(UUID order, UUID location, LocalDate day) {}

    private record Lines(long gross, long voids, long voidsMade) {}

    private record Paid(UUID order, String method, String status, long amount, long tip, boolean claim) {}

    private record Place(UUID id, String name, String currency) {}

    /** Running figures for one store-day, one store or one currency. */
    private static final class Figures {
        long gross;
        long voids;
        long voidsMade;
        long discounts;
        long comps;
        long serviceCharges;
        long tax;
        long tendered;
        long tips;
        long pendingClaims;
        long orders;
        final Map<String, Long> byMethod = new TreeMap<>();

        void add(Figures o) {
            gross += o.gross;
            voids += o.voids;
            voidsMade += o.voidsMade;
            discounts += o.discounts;
            comps += o.comps;
            serviceCharges += o.serviceCharges;
            tax += o.tax;
            tendered += o.tendered;
            tips += o.tips;
            pendingClaims += o.pendingClaims;
            orders += o.orders;
            o.byMethod.forEach((k, v) -> byMethod.merge(k, v, Long::sum));
        }

        Map<String, Object> view(@Nullable LocalDate date) {
            long net = gross - voids - discounts - comps;
            Map<String, Object> out = new LinkedHashMap<>();
            if (date != null) {
                out.put("date", date.toString());
            }
            out.put("grossCents", gross);
            out.put("voidsCents", voids);
            out.put("voidsMadeCents", voidsMade);
            out.put("discountsCents", discounts);
            out.put("compsCents", comps);
            out.put("netCents", net);
            out.put("serviceChargesCents", serviceCharges);
            out.put("taxCents", tax);
            out.put("tenderedCents", tendered);
            out.put("tipsCents", tips);
            out.put("collectedCents", tendered + tips);
            out.put("collectedByMethod", java.util.Collections.unmodifiableMap(new TreeMap<>(byMethod)));
            out.put("pendingClaimsCents", pendingClaims);
            out.put("orders", orders);
            out.put("avgOrderCents", orders == 0 ? 0
                    : BigDecimal.valueOf(net).divide(BigDecimal.valueOf(orders), 0, RoundingMode.HALF_UP).longValueExact());
            return out;
        }
    }

    private final JdbcClient db;
    private final AdminAccess access;
    private final OrderTotals totals;

    SalesReportController(JdbcClient db, AdminAccess access, OrderTotals totals) {
        this.db = db;
        this.access = access;
        this.totals = totals;
    }

    @GetMapping(path = "/admin/reports/sales", version = "1")
    @Transactional(readOnly = true)
    Report sales(@RequestAttribute(AdminPrincipal.ATTRIBUTE) AdminPrincipal admin,
                 @RequestParam(required = false) @Nullable String locations,
                 @RequestParam String from, @RequestParam String to) {
        List<UUID> stores = stores(locations);
        LocalDate start = date(from);
        LocalDate end = date(to);
        if (end.isBefore(start) || ChronoUnit.DAYS.between(start, end) + 1 > MAX_DAYS) {
            throw AdminDenied.badRequest();
        }
        // every store is checked before anything is read: 404 for another business's store, 403 without the right
        for (UUID store : stores) {
            access.requireAtLocation(admin, store, Permission.REPORTS_SALES);
        }
        Map<UUID, Place> places = new HashMap<>();
        for (Place p : db.sql("select id, name, currency from location where id = any(?::uuid[])")
                .params((Object) array(stores))
                .query((rs, n) -> new Place(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3))).list()) {
            places.put(p.id(), p);
        }

        Map<UUID, Map<LocalDate, Figures>> byStore = new HashMap<>();
        for (UUID store : stores) {
            Map<LocalDate, Figures> days = new TreeMap<>();
            for (LocalDate d = start; !d.isAfter(end); d = d.plusDays(1)) {
                days.put(d, new Figures());
            }
            byStore.put(store, days);
            // one store at a time, so only one store's orders are held in memory at once
            add(days, store, start, end);
        }

        List<Store> out = new ArrayList<>();
        Map<String, Figures> perCurrency = new TreeMap<>();
        for (UUID store : stores) {
            Place place = places.get(store);
            if (place == null) {
                throw AdminDenied.notFound();
            }
            Figures total = new Figures();
            List<Map<String, Object>> days = new ArrayList<>();
            for (Map.Entry<LocalDate, Figures> day : java.util.Objects.requireNonNull(byStore.get(store)).entrySet()) {
                total.add(day.getValue());
                days.add(day.getValue().view(day.getKey()));
            }
            perCurrency.computeIfAbsent(place.currency(), c -> new Figures()).add(total);
            out.add(new Store(store, place.name(), place.currency(), days, total.view(null)));
        }
        List<Rollup> rollups = new ArrayList<>();
        perCurrency.forEach((currency, f) -> rollups.add(new Rollup(currency, f.view(null))));
        return new Report(start.toString(), end.toString(), out, rollups);
    }


    /** Adds one store's accepted orders to its days. A guest order never accepted is not a sale, even once voided. */
    private void add(Map<LocalDate, Figures> days, UUID store, LocalDate start, LocalDate end) {
        List<Sold> sold = db.sql("""
                select o.id, o.location_id, coalesce(o.sold_on, cast(o.opened_at at time zone l.timezone as date)) as day
                from orders o join location l on l.id = o.location_id
                where o.location_id = ? and o.committed_at is not null
                  and coalesce(o.sold_on, cast(o.opened_at at time zone l.timezone as date)) between ? and ?""")
                .params(store, start, end)
                .query((rs, n) -> new Sold(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class),
                        rs.getDate(3).toLocalDate()))
                .list();
        for (int i = 0; i < sold.size(); i += BATCH) {
            List<Sold> batch = sold.subList(i, Math.min(sold.size(), i + BATCH));
            List<UUID> ids = batch.stream().map(Sold::order).toList();
            Map<UUID, Lines> lines = lines(ids);
            Map<UUID, OrderTotals.Totals> bills = totals.of(ids);
            Map<UUID, List<Paid>> paid = payments(ids);
            for (Sold s : batch) {
                Figures f = java.util.Objects.requireNonNull(days.get(s.day()));
                Lines l = lines.getOrDefault(s.order(), new Lines(0, 0, 0));
                OrderTotals.Totals bill = bills.get(s.order());
                if (bill == null) {
                    // every counted order has a bill; a missing one would understate net and tax, so fail loudly
                    throw new IllegalStateException("no totals for order " + s.order());
                }
                f.orders++;
                f.gross += l.gross();
                f.voids += l.voids();
                f.voidsMade += l.voidsMade();
                f.discounts += bill.discounts();
                f.comps += bill.comps();
                f.serviceCharges += bill.serviceCharges();
                f.tax += bill.tax();
                for (Paid p : paid.getOrDefault(s.order(), List.of())) {
                    if (p.status().equals("SUCCEEDED")) {
                        f.tendered += p.amount() - p.tip();
                        f.tips += p.tip();
                        f.byMethod.merge(p.method(), p.amount(), Long::sum);
                    } else if (p.claim()) {
                        f.pendingClaims += p.amount();
                    }
                }
            }
        }
    }

    /** Gross, voids and the made part of voids, each at the line's unit price with its options. */
    private Map<UUID, Lines> lines(List<UUID> orders) {
        record Row(UUID order, Lines lines) {}
        Map<UUID, Lines> out = new HashMap<>();
        for (Row r : db.sql("""
                select l.order_id,
                       sum(l.qty * u.unit) as gross,
                       sum(coalesce(v.voided, 0) * u.unit) as voids,
                       sum(coalesce(v.made, 0) * u.unit) as voids_made
                from order_line l
                cross join lateral (select l.unit_price_cents + coalesce((select sum(m.price_delta_cents) from order_line_modifier m
                                                                          where m.order_line_id = l.id), 0) as unit) u
                left join lateral (select sum(x.qty) as voided, sum(x.qty) filter (where x.was_made) as made
                                   from order_line_void x where x.line_id = l.id) v on true
                where l.order_id = any(?::uuid[])
                group by l.order_id""")
                .params((Object) array(orders))
                .query((rs, n) -> new Row(rs.getObject(1, UUID.class), new Lines(rs.getLong(2), rs.getLong(3), rs.getLong(4))))
                .list()) {
            out.put(r.order(), r.lines());
        }
        return out;
    }

    /** Succeeded payments, and offline claims still waiting, by the order of their check. */
    private Map<UUID, List<Paid>> payments(List<UUID> orders) {
        Map<UUID, List<Paid>> out = new HashMap<>();
        for (Paid p : db.sql("""
                select g.order_id, p.method, p.status, p.amount_cents, p.tip_cents, p.claim_check_id is not null
                from payment p join guest_check g on g.id = coalesce(p.check_id, p.claim_check_id)
                where g.order_id = any(?::uuid[])
                  and (p.status = 'SUCCEEDED' or (p.claim_check_id is not null and p.status in ('PENDING', 'REQUIRES_ACTION')))""")
                .params((Object) array(orders))
                .query((rs, n) -> new Paid(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3), rs.getLong(4),
                        rs.getLong(5), rs.getBoolean(6)))
                .list()) {
            out.computeIfAbsent(p.order(), k -> new ArrayList<>()).add(p);
        }
        return out;
    }

    private static List<UUID> stores(@Nullable String locations) {
        if (locations == null || locations.isBlank()) {
            throw AdminDenied.badRequest();
        }
        Set<UUID> out = new LinkedHashSet<>();
        try {
            for (String id : locations.split(",", -1)) {
                out.add(UUID.fromString(id.strip()));
            }
        } catch (IllegalArgumentException e) {
            throw AdminDenied.badRequest();
        }
        if (out.size() > MAX_STORES) {
            throw AdminDenied.badRequest();
        }
        return List.copyOf(out);
    }

    private static LocalDate date(String value) {
        try {
            return LocalDate.parse(value);
        } catch (DateTimeParseException e) {
            throw AdminDenied.badRequest();
        }
    }

    private static String[] array(List<UUID> ids) {
        return ids.stream().map(UUID::toString).toArray(String[]::new);
    }
}
