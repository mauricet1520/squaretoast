package com.squaretoast.admin;

import org.jspecify.annotations.Nullable;

/** Slice B5: which price an item sells for at a location. (RED skeleton: not built yet.) */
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
        throw new UnsupportedOperationException("B5 not built");
    }
}
