package com.squaretoast.domain.kitchen;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;

/**
 * K10: one speed-of-service figure over a set of durations, in whole seconds (no floating point). Percentiles are
 * nearest-rank; the average rounds half up. A duration at or past {@code lateAfterSeconds} is late, as on the screen.
 */
public record SpeedStats(int count, long avgSeconds, long p50Seconds, long p90Seconds, int late) {

    public static final SpeedStats NONE = new SpeedStats(0, 0, 0, 0, 0);

    public static SpeedStats of(Collection<Long> seconds, long lateAfterSeconds) {
        if (seconds.isEmpty()) {
            return NONE;
        }
        List<Long> sorted = new ArrayList<>(seconds);
        Collections.sort(sorted);
        long sum = 0;
        int late = 0;
        for (long s : sorted) {
            if (s < 0) {
                throw new IllegalArgumentException("a duration cannot be negative");
            }
            sum += s;
            if (s >= lateAfterSeconds) {
                late++;
            }
        }
        int n = sorted.size();
        return new SpeedStats(n, (2 * sum + n) / (2L * n), rank(sorted, 50), rank(sorted, 90), late);
    }

    /** Nearest rank: the smallest value with at least {@code pct}% of the values at or below it. */
    private static long rank(List<Long> sorted, int pct) {
        int idx = (pct * sorted.size() + 99) / 100 - 1;
        return sorted.get(Math.max(0, idx));
    }
}
