package com.squaretoast.domain.kitchen;

import java.time.Duration;
import java.time.Instant;
import org.jspecify.annotations.Nullable;

/**
 * K9: how busy the kitchen is, and what that means for a new order. Capacity is per 15-minute bucket; every full
 * bucket of work ahead adds 15 minutes to the quote and pushes an online order's start back by 15 minutes. With no
 * capacity set, every order is accepted at the location's base quote. The same answer serves every channel.
 *
 * @param openItems  items on fired courses not yet done (by quantity)
 * @param openOrders orders with such items
 * @param delayUntil when the kitchen has room again; null when it has room now
 */
public record KitchenLoad(int openItems, int openOrders, int quoteMinutes, boolean acceptNow, @Nullable Instant delayUntil) {

    public static final int BUCKET_MINUTES = 15;

    public static KitchenLoad of(int openItems, int openOrders, @Nullable Integer itemsPer15m, @Nullable Integer ordersPer15m,
                                 int baseQuoteMinutes, Instant now) {
        if (openItems < 0 || openOrders < 0) {
            throw new IllegalArgumentException("open work cannot be negative");
        }
        if ((itemsPer15m != null && itemsPer15m <= 0) || (ordersPer15m != null && ordersPer15m <= 0)) {
            throw new IllegalArgumentException("capacity must be positive when set");
        }
        if (baseQuoteMinutes <= 0) {
            throw new IllegalArgumentException("base quote must be positive");
        }
        int buckets = Math.max(bucketsAhead(openItems, itemsPer15m), bucketsAhead(openOrders, ordersPer15m));
        boolean accept = buckets == 0;
        return new KitchenLoad(openItems, openOrders, baseQuoteMinutes + BUCKET_MINUTES * buckets, accept,
                accept ? null : now.plus(Duration.ofMinutes((long) BUCKET_MINUTES * buckets)));
    }

    /** Full buckets of work ahead: 0 while the current bucket still has room. */
    private static int bucketsAhead(int open, @Nullable Integer perBucket) {
        return perBucket == null ? 0 : open / perBucket;
    }
}
