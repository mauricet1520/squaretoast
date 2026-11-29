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
}
