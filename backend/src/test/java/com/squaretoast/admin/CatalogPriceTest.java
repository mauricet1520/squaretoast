package com.squaretoast.admin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.squaretoast.admin.CatalogPrice.Resolved;
import com.squaretoast.admin.CatalogPrice.Source;
import java.lang.reflect.RecordComponent;
import org.junit.jupiter.api.Test;

/** Slice B5: the most specific price wins (location override, then price level, then base), always in long cents. */
class CatalogPriceTest {

    @Test
    void overrideBeatsPriceLevelBeatsBase() {
        assertThat(CatalogPrice.resolve("USD", "USD", 1299, 1499L, 1599L)).isEqualTo(new Resolved(1599, "USD", Source.OVERRIDE));
        assertThat(CatalogPrice.resolve("USD", "USD", 1299, 1499L, null)).isEqualTo(new Resolved(1499, "USD", Source.LEVEL));
        assertThat(CatalogPrice.resolve("USD", "USD", 1299, null, null)).isEqualTo(new Resolved(1299, "USD", Source.BASE));
        assertThat(CatalogPrice.resolve("USD", "USD", 1299, null, 0L))
                .as("a zero override is a real price (a comped item), not a missing one")
                .isEqualTo(new Resolved(0, "USD", Source.OVERRIDE));
    }

    @Test
    void priceIsLongCentsWithCurrencyMatchingLocation() {
        RecordComponent cents = Resolved.class.getRecordComponents()[0];
        assertThat(cents.getName()).isEqualTo("priceCents");
        assertThat(cents.getType()).isEqualTo(long.class);

        assertThat(CatalogPrice.resolve("USD", "USD", Long.MAX_VALUE, null, null).priceCents()).isEqualTo(Long.MAX_VALUE);
        assertThatThrownBy(() -> CatalogPrice.resolve("USD", "CAD", 1299, null, null))
                .isInstanceOf(CatalogPrice.CurrencyMismatch.class);
        assertThatThrownBy(() -> CatalogPrice.resolve("USD", "USD", -1, null, null)).isInstanceOf(IllegalArgumentException.class);
    }
}
