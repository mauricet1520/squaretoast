package com.squaretoast.domain.labor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.squaretoast.domain.labor.RegularRateCalculator.Worked;
import com.squaretoast.domain.labor.RegularRateCalculator.WeekPay;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Slice B10: a week's pay under the FLSA. Hours at every rate the person worked add up; past 40 hours the premium is
 * half the weighted-average regular rate, where a tipped rate counts at the store's full minimum wage (CLAUDE.md 5).
 * Time is in seconds and the week is rounded up once, to the cent, in the worker's favour.
 */
class RegularRateCalculatorTest {

    private static final long HOUR = 3600;

    private static Worked plain(long seconds, long wage) {
        return new Worked(seconds, wage, false, wage);
    }

    @Test
    void blendedRateAcrossTwoJobs() {
        // 30h at $15 + 20h at $20: straight $850, regular rate $17, premium 0.5 x 17 x 10h = $85
        WeekPay p = RegularRateCalculator.week(List.of(plain(30 * HOUR, 1500), plain(20 * HOUR, 2000)));
        assertThat(p.totalSeconds()).isEqualTo(50 * HOUR);
        assertThat(p.overtimeSeconds()).isEqualTo(10 * HOUR);
        assertThat(p.regularRateCents()).isEqualTo(1700);
        assertThat(p.totalCents()).isEqualTo(93_500);
    }

    @Test
    void oneJobTwoWagesInAWeek() {
        // a raise mid-week: 20h at $10 + 25h at $12 = $500; rate 500/45 = 11.111; premium 0.5 x 11.111 x 5 = 27.7778
        WeekPay p = RegularRateCalculator.week(List.of(plain(20 * HOUR, 1000), plain(25 * HOUR, 1200)));
        assertThat(p.totalCents()).as("527.7778 rounds up once").isEqualTo(52_778);
        assertThat(p.regularRateCents()).as("shown rounded up").isEqualTo(1112);
    }

    @Test
    void tippedRowCountsAtFullMinimum() {
        // 45h tipped at $2.13 cash, federal $7.25: same as OvertimeCalculator's 113.975 -> 113.98
        WeekPay p = RegularRateCalculator.week(List.of(new Worked(45 * HOUR, 213, true, 725)));
        assertThat(p.totalCents()).isEqualTo(11_398);
        assertThat(p.totalCents()).isEqualTo(OvertimeCalculator.weeklyCashWagesCents(new TippedWage(725, 213), 4500));
        assertThat(p.regularRateCents()).as("the regular rate is the full minimum, not the cash wage").isEqualTo(725);
    }

    @Test
    void tippedAndUntippedRowsAtStoresWithDifferentMinimums() {
        // 20h tipped at $2.13 (min $7.25) + 25h at $16.90 untipped: straight 42.60 + 422.50 = 465.10;
        // rate (20 x 7.25 + 25 x 16.90) / 45 = 567.50 / 45 = 12.6111; premium 0.5 x 12.6111 x 5 = 31.5278 -> 496.6278
        WeekPay p = RegularRateCalculator.week(List.of(new Worked(20 * HOUR, 213, true, 725), plain(25 * HOUR, 1690)));
        assertThat(p.totalCents()).isEqualTo(49_663);
    }

    @Test
    void oneSecondOverFortyHours() {
        // $10/h: straight 40h + 1s = 400.002778; premium 0.5 x 10 / 3600 = 0.001389 -> 400.004167 -> $400.01
        WeekPay p = RegularRateCalculator.week(List.of(plain(40 * HOUR + 1, 1000)));
        assertThat(p.overtimeSeconds()).isEqualTo(1);
        assertThat(p.totalCents()).isEqualTo(40_001);
    }

    @Test
    void roundsUpOnceInWorkersFavour() {
        // three seconds-long rows at $10/h, 0.2778 cents each: 0.8333 -> 1 cent, not 3
        WeekPay p = RegularRateCalculator.week(List.of(plain(1, 1000), plain(1, 1000), plain(1, 1000)));
        assertThat(p.totalCents()).isEqualTo(1);
        assertThat(p.overtimeSeconds()).isZero();
    }

    @Test
    void emptyWeekIsZero() {
        WeekPay p = RegularRateCalculator.week(List.of());
        assertThat(p.totalSeconds()).isZero();
        assertThat(p.totalCents()).isZero();
        assertThat(p.regularRateCents()).isZero();
    }

    @Test
    void inputsAreValidated() {
        assertThatThrownBy(() -> new Worked(-1, 1000, false, 1000)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Worked(HOUR, -1, false, 1000)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new Worked(HOUR, 726, true, 725)).as("tipped cash above the minimum")
                .isInstanceOf(IllegalArgumentException.class);
    }
}
