package com.squaretoast.domain.kitchen;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.LocalTime;
import java.util.List;
import org.junit.jupiter.api.Test;

/** K10 (docs/plans/kds-ops.md): speed-of-service numbers in whole seconds, no floating point. */
class SpeedStatsTest {

    @Test
    void countAverageMedianNinetiethAndLate() {
        SpeedStats s = SpeedStats.of(List.of(1200L, 300L, 600L), 900);
        assertThat(s.count()).isEqualTo(3);
        assertThat(s.avgSeconds()).isEqualTo(700);
        assertThat(s.p50Seconds()).isEqualTo(600);  // nearest rank
        assertThat(s.p90Seconds()).isEqualTo(1200);
        assertThat(s.late()).isEqualTo(1);
    }

    @Test
    void atTheLateTimeCountsAsLateAsOnTheScreen() {
        assertThat(SpeedStats.of(List.of(900L, 899L), 900).late()).isEqualTo(1);
    }

    @Test
    void theAverageRoundsToTheNearestSecond() {
        assertThat(SpeedStats.of(List.of(1L, 2L), 900).avgSeconds()).isEqualTo(2); // 1.5 rounds up
        assertThat(SpeedStats.of(List.of(1L, 1L, 2L), 900).avgSeconds()).isEqualTo(1); // 1.33 rounds down
    }

    @Test
    void noTicketsIsAllZero() {
        SpeedStats s = SpeedStats.of(List.of(), 900);
        assertThat(List.of(s.count(), s.late())).containsOnly(0);
        assertThat(List.of(s.avgSeconds(), s.p50Seconds(), s.p90Seconds())).containsOnly(0L);
    }

    @Test
    void aNegativeDurationIsRejected() {
        assertThatThrownBy(() -> SpeedStats.of(List.of(-1L), 900)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void daypartsFollowTheLocationsLocalClock() {
        assertThat(Daypart.of(LocalTime.of(5, 0))).isEqualTo(Daypart.BREAKFAST);
        assertThat(Daypart.of(LocalTime.of(10, 59))).isEqualTo(Daypart.BREAKFAST);
        assertThat(Daypart.of(LocalTime.of(11, 0))).isEqualTo(Daypart.LUNCH);
        assertThat(Daypart.of(LocalTime.of(16, 0))).isEqualTo(Daypart.DINNER);
        assertThat(Daypart.of(LocalTime.of(21, 59))).isEqualTo(Daypart.DINNER);
        assertThat(Daypart.of(LocalTime.of(22, 0))).isEqualTo(Daypart.LATE_NIGHT);
        assertThat(Daypart.of(LocalTime.of(4, 59))).isEqualTo(Daypart.LATE_NIGHT);
    }
}
