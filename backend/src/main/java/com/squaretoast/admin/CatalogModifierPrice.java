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
}
