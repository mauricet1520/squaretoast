package com.squaretoast.admin;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import org.junit.jupiter.api.Test;

/** Slice B6: an option's price change is its store override, else its base delta; a line never goes below zero. */
class CatalogModifierPriceTest {

    @Test
    void overrideBeatsBaseDelta() {
        assertThat(CatalogModifierPrice.delta(100, 150L)).isEqualTo(150);
        assertThat(CatalogModifierPrice.delta(100, null)).isEqualTo(100);
        assertThat(CatalogModifierPrice.delta(100, 0L)).as("a zero override is a real price, not a missing one").isZero();
        assertThat(CatalogModifierPrice.delta(-50, null)).isEqualTo(-50);
    }

    @Test
    void negativeDeltaAllowedButFinalLineNeverBelowZero() {
        assertThat(CatalogModifierPrice.line(1299, List.of(150L, -50L))).isEqualTo(1399);
        assertThat(CatalogModifierPrice.line(50, List.of(-50L))).as("exactly zero is fine").isZero();
        assertThat(CatalogModifierPrice.line(1299, List.of())).isEqualTo(1299);

        assertThatThrownBy(() -> CatalogModifierPrice.line(40, List.of(-50L)))
                .isInstanceOf(CatalogModifierPrice.BelowZero.class);
        assertThatThrownBy(() -> CatalogModifierPrice.line(-1, List.of()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> CatalogModifierPrice.line(Long.MAX_VALUE, List.of(1L)))
                .as("overflow is an error, never a wrapped price")
                .isInstanceOf(ArithmeticException.class);
    }

    /** Slice B7: the cheapest line a guest could build picks every required option and any extra negative ones. */
    @Test
    void cheapestLinePicksRequiredAndNegativeOptions() {
        var swaps = new CatalogModifierPrice.Choice(0, 2, List.of(100L, -30L, -20L, -10L));
        assertThat(CatalogModifierPrice.cheapest(500, List.of(swaps))).as("the two most negative, up to max").isEqualTo(450);

        var temp = new CatalogModifierPrice.Choice(1, 1, List.of(200L, 300L));
        assertThat(CatalogModifierPrice.cheapest(500, List.of(temp))).as("one is required, the cheapest").isEqualTo(700);

        var sides = new CatalogModifierPrice.Choice(2, 3, List.of(50L, 0L, 25L, -5L));
        assertThat(CatalogModifierPrice.cheapest(500, List.of(swaps, sides))).isEqualTo(500 - 50 + (-5 + 0));
        assertThat(CatalogModifierPrice.cheapest(500, List.of())).isEqualTo(500);

        assertThatThrownBy(() -> CatalogModifierPrice.cheapest(100, List.of(new CatalogModifierPrice.Choice(0, 1, List.of(-150L)))))
                .isInstanceOf(CatalogModifierPrice.BelowZero.class);
    }

    @Test
    void groupWithFewerOptionsThanItsMinimumCannotBeAnswered() {
        assertThatThrownBy(() -> CatalogModifierPrice.cheapest(500, List.of(new CatalogModifierPrice.Choice(2, 2, List.of(100L)))))
                .isInstanceOf(IllegalArgumentException.class)
                .isNotInstanceOf(CatalogModifierPrice.BelowZero.class);
    }
}
