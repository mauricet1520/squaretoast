package com.squaretoast.admin;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Slice B11: whether a stretch of time at a store falls on a day whose tips are closed. Each day's {@code tip_pool_day}
 * row is taken FOR SHARE, so a time edit or punch and a close of the same day never interleave: the close holds the row
 * FOR UPDATE while it reads the hours.
 */
@Component
class TipPoolDays {

    /** A longer stretch is cut off here; no real entry spans more than a few days. */
    private static final int MAX_DAYS = 31;

    private final JdbcClient db;

    TipPoolDays(JdbcClient db) {
        this.db = db;
    }

    /** True when any local day from {@code from} to {@code to} (or just {@code from}) has a closed pool at the store. */
    boolean closed(UUID store, Instant from, @Nullable Instant to) {
        ZoneId zone = ZoneId.of(db.sql("select timezone from location where id = ?").params(store).query(String.class).single());
        LocalDate first = from.atZone(zone).toLocalDate();
        // the end is exclusive: a shift ending at midnight does not touch the next day
        LocalDate last = (to == null || !to.isAfter(from) ? from : to.minusNanos(1)).atZone(zone).toLocalDate();
        List<LocalDate> days = new ArrayList<>();
        for (LocalDate d = first; !d.isAfter(last) && days.size() < MAX_DAYS; d = d.plusDays(1)) {
            days.add(d);
        }
        boolean closed = false;
        for (LocalDate d : days) {
            db.sql("insert into tip_pool_day(location_id, business_date) values (?, ?) on conflict do nothing").params(store, d)
                    .update();
            db.sql("select location_id from tip_pool_day where location_id = ? and business_date = ? for share").params(store, d)
                    .query(UUID.class).single();
            closed |= db.sql("select count(*) from tip_pool where location_id = ? and business_date = ? and closed_at is not null")
                    .params(store, d).query(Long.class).single() > 0;
        }
        return closed;
    }
}
