package com.squaretoast.domain.discount;

import com.squaretoast.domain.order.SplitAllocator;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * Slice B12: works out discount cents on a check's lines. Each discount takes from what is left at its turn: item
 * discounts first (in the order given), then check discounts, which are spread over the lines in proportion to what each
 * line has left. Percent is in ppm, rounded half-up to the cent. Nothing goes below zero.
 */
public final class DiscountCalculator {

    public static final long FULL_PPM = 1_000_000;

    private DiscountCalculator() {}

    /** One discount on the check: on line {@code lineIndex}, or on the whole check when it is null. */
    public record Applied(@Nullable Integer lineIndex, boolean percent, long value) {
        public Applied {
            if (lineIndex != null && lineIndex < 0) {
                throw new IllegalArgumentException("line index must not be negative");
            }
            if (value < 0 || (percent && value > FULL_PPM)) {
                throw new IllegalArgumentException("discount value out of range");
            }
        }

        public static Applied itemPercent(int lineIndex, long ppm) {
            return new Applied(lineIndex, true, ppm);
        }

        public static Applied itemAmount(int lineIndex, long cents) {
            return new Applied(lineIndex, false, cents);
        }

        public static Applied checkPercent(long ppm) {
            return new Applied(null, true, ppm);
        }

        public static Applied checkAmount(long cents) {
            return new Applied(null, false, cents);
        }
    }

    /** Cents taken by each discount (in the order given) and in total from each line. */
    public record Result(List<Long> perDiscount, List<Long> perLine) {}

    /** {@code amount × ppm / 1,000,000}, rounded half-up to the cent. */
    public static long percentOf(long amountCents, long ppm) {
        if (amountCents < 0 || ppm < 0 || ppm > FULL_PPM) {
            throw new IllegalArgumentException("amount or percent out of range");
        }
        BigInteger[] qr = BigInteger.valueOf(amountCents).multiply(BigInteger.valueOf(ppm))
                .divideAndRemainder(BigInteger.valueOf(FULL_PPM));
        long cents = qr[0].longValueExact();
        return qr[1].shiftLeft(1).compareTo(BigInteger.valueOf(FULL_PPM)) >= 0 ? cents + 1 : cents;
    }

    public static Result apply(List<Long> lineAmounts, List<Applied> discounts) {
        long[] left = new long[lineAmounts.size()];
        for (int i = 0; i < left.length; i++) {
            if (lineAmounts.get(i) < 0) {
                throw new IllegalArgumentException("line amounts must not be negative");
            }
            left[i] = lineAmounts.get(i);
        }
        for (Applied d : discounts) {
            if (d.lineIndex() != null && d.lineIndex() >= left.length) {
                throw new IllegalArgumentException("no such line");
            }
        }
        long[] perDiscount = new long[discounts.size()];
        long[] perLine = new long[left.length];
        for (int k = 0; k < discounts.size(); k++) {
            Integer line = discounts.get(k).lineIndex();
            if (line != null) {
                long off = take(left[line], discounts.get(k));
                left[line] -= off;
                perLine[line] += off;
                perDiscount[k] = off;
            }
        }
        for (int k = 0; k < discounts.size(); k++) {
            if (discounts.get(k).lineIndex() != null) {
                continue;
            }
            long total = 0;
            List<Long> weights = new ArrayList<>(left.length);
            for (long l : left) {
                total += l;
                weights.add(l);
            }
            long off = take(total, discounts.get(k));
            perDiscount[k] = off;
            if (off > 0) {
                List<Long> spread = SplitAllocator.allocate(off, weights);
                for (int i = 0; i < left.length; i++) {
                    left[i] -= spread.get(i);
                    perLine[i] += spread.get(i);
                }
            }
        }
        return new Result(boxed(perDiscount), boxed(perLine));
    }

    private static long take(long available, Applied d) {
        long off = d.percent() ? percentOf(available, d.value()) : d.value();
        return Math.min(off, available);
    }

    private static List<Long> boxed(long[] values) {
        List<Long> out = new ArrayList<>(values.length);
        for (long v : values) {
            out.add(v);
        }
        return List.copyOf(out);
    }
}
