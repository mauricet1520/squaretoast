package com.squaretoast.admin;

import org.jspecify.annotations.Nullable;

/** Slice B5: which price an item sells for at a location. The most specific price wins: location override, then price
 * level, then base. Always long cents, and only in the location's own currency. */
final class CatalogPrice {

    enum Source { OVERRIDE, LEVEL, BASE }

    record Resolved(long priceCents, String currency, Source source) {}

    /** The item's currency differs from the location's. */
    static final class CurrencyMismatch extends IllegalArgumentException {
        private static final long serialVersionUID = 1L;

        CurrencyMismatch() {
            super("item and location currencies differ");
        }
    }

    private CatalogPrice() {}

    static Resolved resolve(String itemCurrency, String locationCurrency, long baseCents, @Nullable Long levelCents,
                            @Nullable Long overrideCents) {
        if (baseCents < 0 || (levelCents != null && levelCents < 0) || (overrideCents != null && overrideCents < 0)) {
            throw new IllegalArgumentException("prices are never negative");
        }
        if (!itemCurrency.equals(locationCurrency)) {
            throw new CurrencyMismatch();
        }
        if (overrideCents != null) {
            return new Resolved(overrideCents, itemCurrency, Source.OVERRIDE);
        }
        if (levelCents != null) {
            return new Resolved(levelCents, itemCurrency, Source.LEVEL);
        }
        return new Resolved(baseCents, itemCurrency, Source.BASE);
    }
}
