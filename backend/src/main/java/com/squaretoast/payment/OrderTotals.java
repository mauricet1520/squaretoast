package com.squaretoast.payment;

import com.squaretoast.domain.discount.DiscountCalculator;
import com.squaretoast.domain.money.CurrencyCode;
import com.squaretoast.domain.money.Money;
import com.squaretoast.domain.order.SplitAllocator;
import com.squaretoast.domain.tax.FoodTemp;
import com.squaretoast.domain.tax.FulfillmentChannel;
import com.squaretoast.domain.tax.ServiceCharge;
import com.squaretoast.domain.tax.TaxContext;
import com.squaretoast.domain.tax.TaxEngine;
import com.squaretoast.domain.tax.TaxRule;
import com.squaretoast.domain.tax.TaxableLine;
import java.math.BigInteger;
import java.sql.Date;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * The bill math for whole orders, the one place it lives (B14): each line's live amount (after voids), the order's
 * discounts and comps worked out on the whole order (B12), then every holder's share: each check by its allocations,
 * and the part of a line no check has claimed yet. Service charges are shared across all holders at once, so the
 * shares always add up to the order's charge. Tax is worked out per holder on what it carries. A check's bill
 * ({@link CheckBalance}) is its holder's part; a report adds up every part, so the two always agree.
 */
@Component
public class OrderTotals {

    /** One holder's exact cents of one order line. */
    public record Share(UUID lineId, long cents) {}

    /** What one check (or, with {@code check} null, the unclaimed part) carries. */
    public record Part(@Nullable UUID check, long subtotal, long discounts, long comps, long serviceCharges, long tax,
                       List<Share> lines) {

        static Part empty(@Nullable UUID check) {
            return new Part(check, 0, 0, 0, 0, 0, List.of());
        }
    }

    /** An order's parts: its checks in check-id order, then the unclaimed part. */
    public record Totals(UUID order, UUID location, CurrencyCode currency, List<Part> parts) {

        public Part part(UUID check) {
            return parts.stream().filter(p -> check.equals(p.check())).findFirst().orElse(Part.empty(check));
        }

        public long discounts() {
            return parts.stream().mapToLong(Part::discounts).sum();
        }

        public long comps() {
            return parts.stream().mapToLong(Part::comps).sum();
        }

        public long serviceCharges() {
            return parts.stream().mapToLong(Part::serviceCharges).sum();
        }

        public long tax() {
            return parts.stream().mapToLong(Part::tax).sum();
        }
    }

    private record Header(UUID order, UUID location, String channel, String state, String currency, LocalDate soldOn,
                          boolean ca8080, boolean caSeparate, boolean mandatoryTaxable) {}

    private record LineRow(UUID order, UUID id, long amount, String taxCategory, String temp) {}

    private record Allocation(UUID line, UUID check, int numerator, int denominator) {}

    /** A discount applied to the order, frozen when applied (B12b). */
    private record OrderDiscount(UUID order, @Nullable UUID line, boolean percent, long value, boolean comp) {}

    private record Charge(UUID order, String kind, long amountCents, int rateBps, boolean amountIsFixed, boolean taxable) {}

    /** A holder's running figures while an order is worked out. */
    private static final class Holder {
        final @Nullable UUID check;
        long subtotal;
        long net;
        long discounts;
        long comps;
        long charges;
        final List<Share> shares = new ArrayList<>();
        final List<TaxableLine> taxable = new ArrayList<>();
        final List<ServiceCharge> serviceCharges = new ArrayList<>();

        Holder(@Nullable UUID check) {
            this.check = check;
        }
    }

    private static final int BATCH = 500;

    private final JdbcClient db;

    OrderTotals(JdbcClient db) {
        this.db = db;
    }

    /** One order's totals; empty parts for an order with no lines. */
    public Totals of(UUID order) {
        Totals t = of(List.of(order)).get(order);
        if (t == null) {
            throw new PaymentException.NotFound();
        }
        return t;
    }

    /** Many orders at once, in a few batched queries per {@value #BATCH} orders. Unknown ids are left out. */
    public Map<UUID, Totals> of(Collection<UUID> orders) {
        Map<UUID, Totals> out = new HashMap<>();
        List<UUID> ids = List.copyOf(new TreeSet<>(orders));
        Map<String, List<TaxRule>> rules = new HashMap<>();
        for (int from = 0; from < ids.size(); from += BATCH) {
            List<UUID> batch = ids.subList(from, Math.min(ids.size(), from + BATCH));
            String[] array = batch.stream().map(UUID::toString).toArray(String[]::new);
            Map<UUID, List<LineRow>> lines = group(lines(array), LineRow::order);
            Map<UUID, List<Allocation>> allocations = group(allocations(array), Allocation::line);
            Map<UUID, List<OrderDiscount>> discounts = group(discounts(array), OrderDiscount::order);
            Map<UUID, List<Charge>> charges = group(charges(array), Charge::order);
            for (Header h : headers(array)) {
                List<TaxRule> stateRules = rules.computeIfAbsent(h.state(), this::rules);
                out.put(h.order(), compute(h, lines.getOrDefault(h.order(), List.of()), allocations,
                        discounts.getOrDefault(h.order(), List.of()), charges.getOrDefault(h.order(), List.of()), stateRules));
            }
        }
        return out;
    }

    private static Totals compute(Header h, List<LineRow> lines, Map<UUID, List<Allocation>> allocations,
                                  List<OrderDiscount> discounts, List<Charge> charges, List<TaxRule> rules) {
        CurrencyCode currency = CurrencyCode.of(h.currency());

        // B12: discounts are worked out on the whole order first, then each holder takes its share of what is left.
        Map<UUID, Integer> index = new HashMap<>();
        List<Long> amounts = new ArrayList<>();
        for (LineRow line : lines) {
            index.put(line.id(), amounts.size());
            amounts.add(line.amount());
        }
        List<DiscountCalculator.Applied> applied = new ArrayList<>();
        for (OrderDiscount d : discounts) {
            UUID on = d.line();
            applied.add(new DiscountCalculator.Applied(on == null ? null : index.get(on), d.percent(), d.value()));
        }
        DiscountCalculator.Result off = DiscountCalculator.apply(amounts, applied);
        long[] compOnLine = new long[lines.size()];
        for (int k = 0; k < discounts.size(); k++) {
            Integer at = applied.get(k).lineIndex();
            if (discounts.get(k).comp() && at != null) {
                compOnLine[at] += off.perDiscount().get(k);
            }
        }

        // every check that holds any line, in check-id order, then the part no check has claimed
        // the database order (unsigned bytes, as the text sorts), not UUID.compareTo, so the odd cent lands where it always has
        TreeMap<UUID, Holder> checks = new TreeMap<>(java.util.Comparator.comparing(UUID::toString));
        for (LineRow line : lines) {
            for (Allocation a : allocations.getOrDefault(line.id(), List.of())) {
                checks.computeIfAbsent(a.check(), Holder::new);
            }
        }
        List<Holder> holders = new ArrayList<>(checks.values());
        Holder unclaimed = new Holder(null);
        holders.add(unclaimed);
        Map<UUID, Integer> holderAt = new HashMap<>();
        for (int i = 0; i < holders.size() - 1; i++) {
            holderAt.put(holders.get(i).check, i);
        }

        long orderNet = 0;
        long orderGross = 0;
        for (int i = 0; i < lines.size(); i++) {
            LineRow line = lines.get(i);
            long net = line.amount() - off.perLine().get(i);
            orderNet += net;
            orderGross += line.amount();
            long[] weights = weights(allocations.getOrDefault(line.id(), List.of()), holderAt, holders.size());
            List<Long> share = SplitAllocator.allocate(line.amount(), boxed(weights));
            List<Long> netShare = SplitAllocator.allocate(net, boxed(weights));
            List<Long> compShare = SplitAllocator.allocate(compOnLine[i], boxed(weights));
            for (int k = 0; k < holders.size(); k++) {
                if (share.get(k) > 0) {
                    Holder holder = holders.get(k);
                    long offShare = share.get(k) - netShare.get(k);
                    long comp = Math.min(offShare, compShare.get(k));
                    holder.subtotal += share.get(k);
                    holder.net += netShare.get(k);
                    holder.comps += comp;
                    holder.discounts += offShare - comp;
                    holder.shares.add(new Share(line.id(), share.get(k)));
                    holder.taxable.add(new TaxableLine(line.taxCategory(), FoodTemp.valueOf(line.temp()),
                            Money.ofCents(netShare.get(k), currency)));
                }
            }
        }

        for (Charge c : charges) {
            long orderAmount = c.amountIsFixed() ? c.amountCents() : Math.floorDiv(Math.multiplyExact(orderNet, c.rateBps()), 10_000);
            // Holders carry the charge in proportion to their share of the discounted subtotal; when discounts and comps
            // took everything, a fixed charge (a delivery fee) stays and follows the undiscounted shares instead. One
            // split over every holder at once, so the shares always add up to the charge.
            List<Long> weights = new ArrayList<>();
            for (Holder holder : holders) {
                weights.add(orderNet > 0 ? holder.net : holder.subtotal);
            }
            List<Long> shares = orderAmount == 0 || (orderNet <= 0 && orderGross == 0)
                    ? java.util.Collections.nCopies(holders.size(), 0L)
                    : SplitAllocator.allocate(orderAmount, weights);
            for (int k = 0; k < holders.size(); k++) {
                Holder holder = holders.get(k);
                holder.charges += shares.get(k);
                Money m = Money.ofCents(shares.get(k), currency);
                holder.serviceCharges.add(switch (c.kind()) {
                    case "MANDATORY" -> ServiceCharge.mandatory(m);
                    case "AUTO_GRATUITY" -> ServiceCharge.autoGratuity(m);
                    default -> ServiceCharge.deliveryFee(m, c.taxable());
                });
            }
        }

        // plan 19.6: tax by the date of sale, not the date of billing
        TaxContext ctx = new TaxContext(h.state(), h.soldOn(), FulfillmentChannel.valueOf(h.channel()), h.ca8080(),
                h.caSeparate(), h.mandatoryTaxable(), currency);
        List<Part> parts = new ArrayList<>();
        for (Holder holder : holders) {
            if (holder.check == null && holder.subtotal == 0 && holder.charges == 0) {
                continue; // nothing unclaimed
            }
            long tax = TaxEngine.compute(ctx, rules, holder.taxable, holder.serviceCharges, Money.zero(currency)).tax().cents();
            parts.add(new Part(holder.check, holder.subtotal, holder.discounts, holder.comps, holder.charges, tax,
                    List.copyOf(holder.shares)));
        }
        return new Totals(h.order(), h.location(), currency, List.copyOf(parts));
    }

    /**
     * Each holder's weight in one line: its allocation, scaled to a common denominator. A line no check holds goes
     * wholly to the unclaimed holder (the last one), as does any part the allocations leave over.
     */
    private static long[] weights(List<Allocation> allocations, Map<UUID, Integer> holderAt, int holders) {
        long[] weights = new long[holders];
        if (allocations.isEmpty()) {
            weights[holders - 1] = 1;
            return weights;
        }
        BigInteger lcm = BigInteger.ONE;
        for (Allocation a : allocations) {
            BigInteger d = BigInteger.valueOf(a.denominator());
            lcm = lcm.divide(lcm.gcd(d)).multiply(d);
        }
        BigInteger allocated = BigInteger.ZERO;
        for (Allocation a : allocations) {
            BigInteger w = lcm.divide(BigInteger.valueOf(a.denominator())).multiply(BigInteger.valueOf(a.numerator()));
            weights[java.util.Objects.requireNonNull(holderAt.get(a.check()))] = w.longValueExact();
            allocated = allocated.add(w);
        }
        if (allocated.compareTo(lcm) < 0) {
            weights[holders - 1] = lcm.subtract(allocated).longValueExact(); // the part no check has claimed yet
        }
        return weights;
    }

    private static List<Long> boxed(long[] values) {
        List<Long> out = new ArrayList<>(values.length);
        for (long v : values) {
            out.add(v);
        }
        return out;
    }

    private static <T> Map<UUID, List<T>> group(List<T> rows, java.util.function.Function<T, UUID> key) {
        Map<UUID, List<T>> out = new LinkedHashMap<>();
        for (T row : rows) {
            out.computeIfAbsent(key.apply(row), k -> new ArrayList<>()).add(row);
        }
        return out;
    }

    private List<Header> headers(String[] orders) {
        return db.sql("""
                select o.id as order_id, o.location_id, o.fulfillment_channel, l.state_code, l.currency,
                       coalesce(o.sold_on, cast(o.opened_at at time zone l.timezone as date)) as sold_on,
                       l.ca_80_80_applies, l.ca_separate_accounting_elected, p.mandatory_service_charge_taxable
                from orders o join location l on l.id = o.location_id
                join state_compliance_profile p on p.state_code = l.state_code
                where o.id = any(?::uuid[])""")
                .params((Object) orders)
                .query((rs, n) -> new Header(rs.getObject("order_id", UUID.class), rs.getObject("location_id", UUID.class),
                        rs.getString("fulfillment_channel"), rs.getString("state_code"), rs.getString("currency"),
                        rs.getDate("sold_on").toLocalDate(), rs.getBoolean("ca_80_80_applies"),
                        rs.getBoolean("ca_separate_accounting_elected"), rs.getBoolean("mandatory_service_charge_taxable")))
                .list();
    }

    /** Each line's live amount: (qty less its voids) × (unit price + its options), the options summed apart. */
    private List<LineRow> lines(String[] orders) {
        return db.sql("""
                select l.order_id, l.id,
                       (l.qty - coalesce((select sum(v.qty) from order_line_void v where v.line_id = l.id), 0))
                         * (l.unit_price_cents + coalesce((select sum(m.price_delta_cents) from order_line_modifier m
                                                           where m.order_line_id = l.id), 0)) as amount,
                       l.tax_category, l.temp
                from order_line l where l.order_id = any(?::uuid[]) order by l.order_id, l.id""")
                .params((Object) orders)
                .query((rs, n) -> new LineRow(rs.getObject("order_id", UUID.class), rs.getObject("id", UUID.class),
                        rs.getLong("amount"), rs.getString("tax_category"), rs.getString("temp")))
                .list();
    }

    private List<Allocation> allocations(String[] orders) {
        return db.sql("""
                select a.order_line_id, a.check_id, a.numerator, a.denominator
                from check_allocation a join order_line l on l.id = a.order_line_id
                where l.order_id = any(?::uuid[]) order by a.order_line_id, a.check_id""")
                .params((Object) orders)
                .query((rs, n) -> new Allocation(rs.getObject("order_line_id", UUID.class), rs.getObject("check_id", UUID.class),
                        rs.getInt("numerator"), rs.getInt("denominator")))
                .list();
    }

    /** Each order's live discounts, oldest first: the order they were applied in. */
    private List<OrderDiscount> discounts(String[] orders) {
        return db.sql("""
                select order_id, line_id, kind, pct_ppm, amount_cents, comp from order_discount
                where order_id = any(?::uuid[]) and removed_at is null order by order_id, applied_at, id""")
                .params((Object) orders)
                .query((rs, n) -> {
                    boolean percent = rs.getString("kind").equals("PCT");
                    return new OrderDiscount(rs.getObject("order_id", UUID.class), rs.getObject("line_id", UUID.class), percent,
                            rs.getLong(percent ? "pct_ppm" : "amount_cents"), rs.getBoolean("comp"));
                })
                .list();
    }

    private List<Charge> charges(String[] orders) {
        return db.sql("""
                select order_id, kind, amount_cents, rate_bps, taxable from service_charge
                where order_id = any(?::uuid[]) order by order_id, id""")
                .params((Object) orders)
                .query((rs, n) -> {
                    long amount = rs.getLong("amount_cents");
                    boolean fixed = !rs.wasNull();
                    return new Charge(rs.getObject("order_id", UUID.class), rs.getString("kind"), amount, rs.getInt("rate_bps"),
                            fixed, rs.getBoolean("taxable"));
                })
                .list();
    }

    private List<TaxRule> rules(String state) {
        return db.sql("""
                select state_code, jurisdiction_code, tax_category, fulfillment_channel, rate_ppm, effective_from, effective_to
                from tax_rule where state_code = ?""")
                .params(state)
                .query((rs, n) -> {
                    String channel = rs.getString("fulfillment_channel");
                    Date to = rs.getDate("effective_to");
                    return new TaxRule(rs.getString("state_code"), rs.getString("jurisdiction_code"),
                            rs.getString("tax_category"), channel == null ? null : FulfillmentChannel.valueOf(channel),
                            rs.getInt("rate_ppm"), rs.getDate("effective_from").toLocalDate(), to == null ? null : to.toLocalDate());
                })
                .list();
    }
}
