package com.squaretoast.admin;

import java.util.List;
import org.jspecify.annotations.Nullable;

/** Slice B6: an option's price change at a store is its override there, else its base delta. Deltas may be negative,
 * but a line (item price plus its chosen options) is never below zero. Always long cents; overflow is an error. */
final class CatalogModifierPrice {

    /** The options would take the line below zero. */
    static final class BelowZero extends IllegalArgumentException {
        private static final long serialVersionUID = 1L;

        BelowZero() {
            super("a line can never be below zero");
        }
    }

    private CatalogModifierPrice() {}

    static long delta(long baseDeltaCents, @Nullable Long overrideDeltaCents) {
        return overrideDeltaCents != null ? overrideDeltaCents : baseDeltaCents;
    }

    static long line(long itemCents, List<Long> deltaCents) {
        if (itemCents < 0) {
            throw new IllegalArgumentException("item prices are never negative");
        }
        long total = itemCents;
        for (Long d : deltaCents) {
            total = Math.addExact(total, d);
        }
        if (total < 0) {
            throw new BelowZero();
        }
        return total;
    }

    /** One linked group at a store: pick at least {@code min}, at most {@code max}, from these deltas. */
    record Choice(int min, int max, List<Long> deltaCents) {}

    /** Slice B7: the cheapest line a guest could build. Each group gives its {@code min} cheapest options, plus any
     * further negative ones up to {@code max}. Throws {@link BelowZero} if that line is below zero. */
    static long cheapest(long itemCents, List<Choice> choices) {
        List<Long> picked = new java.util.ArrayList<>();
        for (Choice c : choices) {
            if (c.deltaCents().size() < c.min()) {
                throw new IllegalArgumentException("a group needs more choices than it offers");
            }
            List<Long> sorted = c.deltaCents().stream().sorted().toList();
            for (int i = 0; i < sorted.size() && i < c.max(); i++) {
                long d = sorted.get(i);
                if (i >= c.min() && d >= 0) {
                    break;
                }
                picked.add(d);
            }
        }
        return line(itemCents, picked);
    }
}
