package com.squaretoast.domain.kitchen;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Test;

/** K9 (docs/plans/kds-ops.md): kitchen load turns into a quote time and accept-now or delay-until, per 15-min bucket. */
class KitchenLoadTest {

    private static final Instant NOW = Instant.parse("2026-11-30T18:00:00Z");

    @Test
    void withNoCapacitySetEveryOrderIsAcceptedAtTheBaseQuote() {
        KitchenLoad l = KitchenLoad.of(40, 12, null, null, 15, NOW);
        assertThat(l.acceptNow()).isTrue();
        assertThat(l.quoteMinutes()).isEqualTo(15);
        assertThat(l.delayUntil()).isNull();
        assertThat(l.openItems()).isEqualTo(40);
        assertThat(l.openOrders()).isEqualTo(12);
    }

    @Test
    void underCapacityTheCurrentBucketStillHasRoom() {
        KitchenLoad l = KitchenLoad.of(19, 4, 20, 5, 15, NOW);
        assertThat(l.acceptNow()).isTrue();
        assertThat(l.quoteMinutes()).isEqualTo(15);
    }

    @Test
    void aFullBucketPushesTheQuoteAndDelaysByFifteenMinutesPerBucket() {
        KitchenLoad full = KitchenLoad.of(20, 1, 20, null, 15, NOW);
        assertThat(full.acceptNow()).isFalse();
        assertThat(full.quoteMinutes()).isEqualTo(30);
        assertThat(full.delayUntil()).isEqualTo(NOW.plus(Duration.ofMinutes(15)));

        KitchenLoad slammed = KitchenLoad.of(45, 1, 20, null, 15, NOW);
        assertThat(slammed.quoteMinutes()).isEqualTo(45);
        assertThat(slammed.delayUntil()).isEqualTo(NOW.plus(Duration.ofMinutes(30)));
    }

    @Test
    void theStricterOfItemsAndOrdersWins() {
        KitchenLoad l = KitchenLoad.of(5, 10, 20, 5, 15, NOW); // items fine, orders two buckets deep
        assertThat(l.acceptNow()).isFalse();
        assertThat(l.quoteMinutes()).isEqualTo(45);
    }

    @Test
    void theBaseQuoteIsTheLocationsOwn() {
        assertThat(KitchenLoad.of(0, 0, 20, 5, 25, NOW).quoteMinutes()).isEqualTo(25);
    }

    @Test
    void impossibleInputsAreRejected() {
        assertThatThrownBy(() -> KitchenLoad.of(-1, 0, null, null, 15, NOW)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> KitchenLoad.of(0, 0, 0, null, 15, NOW)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> KitchenLoad.of(0, 0, null, null, 0, NOW)).isInstanceOf(IllegalArgumentException.class);
    }
}
