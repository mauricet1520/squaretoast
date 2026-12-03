package com.squaretoast.domain.labor;

import java.math.BigInteger;
import java.util.List;

/**
 * Slice B10: one person's pay for one workweek under the FLSA. Every rate they worked is paid straight time (the cash
 * wage for a tipped rate). Hours past 40, summed across every job and store of the business, earn a premium of half
 * the regular rate. The regular rate is the average of the week's rates weighted by time worked, where a tipped rate
 * counts at the full minimum wage of its store, never the cash wage (CLAUDE.md 5). Exact rational arithmetic in
 * seconds, rounded up once to the cent, in the worker's favour. Bonuses and paid-out service charges are not modelled.
 */
public final class RegularRateCalculator {

    private static final long WEEKLY_THRESHOLD_SECONDS = 40L * 3600;
    private static final BigInteger HOUR = BigInteger.valueOf(3600);

    private RegularRateCalculator() {}

    /**
     * Time worked at one rate in the week. {@code wageCents} is the hourly wage paid (the cash wage when tipped);
     * {@code minWageCents} is the store's full minimum wage, used for the regular rate of a tipped rate.
     */
    public record Worked(long seconds, long wageCents, boolean tipped, long minWageCents) {
        public Worked {
            if (seconds < 0 || wageCents < 0 || minWageCents < 0) {
                throw new IllegalArgumentException("negative time or wage");
            }
            if (tipped && wageCents > minWageCents) {
                throw new IllegalArgumentException("tipped cash wage above the minimum: " + wageCents + " / " + minWageCents);
            }
        }

        long regularRateCents() {
            return tipped ? minWageCents : wageCents;
        }
    }

    /** The week: time, overtime, the regular rate per hour (rounded up, for display) and the pay, rounded up once. */
    public record WeekPay(long totalSeconds, long overtimeSeconds, long regularRateCents, long totalCents) {}

    public static WeekPay week(List<Worked> rows) {
        long total = 0;
        BigInteger straight = BigInteger.ZERO; // cent-seconds
        BigInteger weighted = BigInteger.ZERO; // cent-seconds at the regular rate
        for (Worked w : rows) {
            total = Math.addExact(total, w.seconds());
            BigInteger s = BigInteger.valueOf(w.seconds());
            straight = straight.add(s.multiply(BigInteger.valueOf(w.wageCents())));
            weighted = weighted.add(s.multiply(BigInteger.valueOf(w.regularRateCents())));
        }
        if (total == 0) {
            return new WeekPay(0, 0, 0, 0);
        }
        long overtime = Math.max(0, total - WEEKLY_THRESHOLD_SECONDS);
        BigInteger t = BigInteger.valueOf(total);
        // pay = straight / 3600 + 0.5 x (weighted / total) x overtime / 3600 = (2 x straight x total + weighted x overtime) / (7200 x total)
        BigInteger numerator = straight.multiply(t).shiftLeft(1).add(weighted.multiply(BigInteger.valueOf(overtime)));
        BigInteger denominator = HOUR.multiply(t).shiftLeft(1);
        return new WeekPay(total, overtime, ceilDiv(weighted, t), ceilDiv(numerator, denominator));
    }

    private static long ceilDiv(BigInteger n, BigInteger d) {
        BigInteger[] qr = n.divideAndRemainder(d);
        return (qr[1].signum() > 0 ? qr[0].add(BigInteger.ONE) : qr[0]).longValueExact();
    }
}
