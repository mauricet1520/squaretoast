package com.squaretoast.domain.discount;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.squaretoast.domain.discount.DiscountCalculator.Applied;
import com.squaretoast.domain.discount.DiscountCalculator.Result;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.EnumSet;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Slice B12: discount cents are integers. Percent is in ppm and rounds half-up to the cent. Item discounts come first,
 * then check discounts on what is left, spread over the lines to the cent. Nothing goes below zero.
 */
class DiscountCalculatorTest {

    @Test
    void pctUsesPpmAndRoundsHalfUpToCent() {
        // 12.5% of 1004 = 125.5 -> 126; 12.5% of 1003 = 125.375 -> 125
        assertThat(DiscountCalculator.percentOf(1004, 125_000)).isEqualTo(126);
        assertThat(DiscountCalculator.percentOf(1003, 125_000)).isEqualTo(125);
        assertThat(DiscountCalculator.percentOf(999, 1_000_000)).isEqualTo(999);
        assertThat(DiscountCalculator.percentOf(999, 0)).isZero();
        Result r = DiscountCalculator.apply(List.of(1004L), List.of(Applied.itemPercent(0, 125_000)));
        assertThat(r.perDiscount()).containsExactly(126L);
        assertThat(r.perLine()).containsExactly(126L);
        assertThatThrownBy(() -> DiscountCalculator.percentOf(100, 1_000_001)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> DiscountCalculator.percentOf(100, -1)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void neverExceedsLineOrCheck() {
        Result item = DiscountCalculator.apply(List.of(500L, 700L), List.of(Applied.itemAmount(0, 900)));
        assertThat(item.perDiscount()).containsExactly(500L);
        assertThat(item.perLine()).containsExactly(500L, 0L);
        Result check = DiscountCalculator.apply(List.of(500L, 700L), List.of(Applied.checkAmount(5_000)));
        assertThat(check.perDiscount()).containsExactly(1200L);
        assertThat(check.perLine()).containsExactly(500L, 700L);
        assertThatThrownBy(() -> Applied.checkAmount(-1)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void itemDiscountsBeforeCheckDiscounts() {
        // the check discount is listed first but works on what the item discount left: (1000 - 200) + 1000 = 1800 -> 10% = 180
        Result r = DiscountCalculator.apply(List.of(1000L, 1000L),
                List.of(Applied.checkPercent(100_000), Applied.itemAmount(0, 200)));
        assertThat(r.perDiscount()).containsExactly(180L, 200L);
        assertThat(r.perLine()).containsExactly(200L + 80L, 100L);
    }

    @Test
    void checkDiscountSpreadsToTheCent() {
        Result r = DiscountCalculator.apply(List.of(100L, 100L, 100L), List.of(Applied.checkAmount(100)));
        assertThat(r.perLine()).containsExactly(34L, 33L, 33L);
        assertThat(r.perLine().stream().mapToLong(Long::longValue).sum()).isEqualTo(100);
        Result zero = DiscountCalculator.apply(List.of(0L, 0L), List.of(Applied.checkPercent(500_000)));
        assertThat(zero.perDiscount()).containsExactly(0L);
        assertThat(zero.perLine()).containsExactly(0L, 0L);
    }

    @Test
    void stackedDiscountsStopAtZero() {
        Result r = DiscountCalculator.apply(List.of(1000L), List.of(Applied.itemPercent(0, 600_000),
                Applied.itemPercent(0, 600_000), Applied.itemAmount(0, 500), Applied.checkAmount(100)));
        // 60% of 1000 = 600; 60% of what is left (400) = 240; 160 left, so 500 off gives 160; nothing left for the check
        assertThat(r.perDiscount()).containsExactly(600L, 240L, 160L, 0L);
        assertThat(r.perLine()).containsExactly(1000L);
        assertThatThrownBy(() -> DiscountCalculator.apply(List.of(1000L), List.of(Applied.itemAmount(1, 5))))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> DiscountCalculator.apply(List.of(-1L), List.of())).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void scheduleUsesStoreTimezoneAndCrossesMidnight() {
        ZoneId ny = ZoneId.of("America/New_York");
        DiscountSchedule happyHour = new DiscountSchedule(EnumSet.of(DayOfWeek.FRIDAY), LocalTime.of(16, 0), LocalTime.of(18, 0));
        // Friday 2026-11-20 17:00 in New York is 22:00 UTC
        assertThat(happyHour.isOpen(Instant.parse("2026-11-20T22:00:00Z"), ny)).isTrue();
        assertThat(happyHour.isOpen(Instant.parse("2026-11-20T23:00:00Z"), ny)).as("18:00 is the end, exclusive").isFalse();
        assertThat(happyHour.isOpen(Instant.parse("2026-11-20T17:00:00Z"), ny)).as("12:00 local").isFalse();
        assertThat(happyHour.isOpen(Instant.parse("2026-11-21T22:00:00Z"), ny)).as("Saturday").isFalse();

        DiscountSchedule lateNight = new DiscountSchedule(EnumSet.of(DayOfWeek.FRIDAY), LocalTime.of(22, 0), LocalTime.of(2, 0));
        // Saturday 01:00 local belongs to Friday's window
        assertThat(lateNight.isOpen(Instant.parse("2026-11-21T06:00:00Z"), ny)).isTrue();
        assertThat(lateNight.isOpen(Instant.parse("2026-11-21T04:00:00Z"), ny)).as("Friday 23:00").isTrue();
        assertThat(lateNight.isOpen(Instant.parse("2026-11-20T06:00:00Z"), ny)).as("Friday 01:00 is Thursday's night").isFalse();

        DiscountSchedule everyDay = new DiscountSchedule(EnumSet.noneOf(DayOfWeek.class), LocalTime.of(11, 0), LocalTime.of(14, 0));
        assertThat(everyDay.isOpen(Instant.parse("2026-11-22T17:00:00Z"), ny)).as("no days listed means every day").isTrue();
        assertThatThrownBy(() -> new DiscountSchedule(EnumSet.noneOf(DayOfWeek.class), LocalTime.NOON, LocalTime.NOON))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
