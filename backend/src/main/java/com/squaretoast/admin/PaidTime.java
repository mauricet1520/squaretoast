package com.squaretoast.admin;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Slice B10 break rules, shared by the time list, the week preview and tip pools (B11). The server decides pay, not the
 * device: a break of 20 minutes or less is paid whatever its flag; one is unpaid only when it lasts 30 minutes or more
 * and was declared unpaid; 21 to 29 minutes is doubtful and wants a manager's look.
 */
final class PaidTime {

    static final Duration SHORT_BREAK = Duration.ofMinutes(20);
    static final Duration MEAL_BREAK = Duration.ofMinutes(30);

    private PaidTime() {}

    record Brk(UUID entryId, Instant startedAt, @Nullable Instant endedAt, boolean declaredUnpaid) {

        boolean unpaid() {
            return endedAt != null && declaredUnpaid && Duration.between(startedAt, endedAt).compareTo(MEAL_BREAK) >= 0;
        }

        boolean doubtful() {
            if (endedAt == null) {
                return false;
            }
            Duration d = Duration.between(startedAt, endedAt);
            return d.compareTo(SHORT_BREAK) > 0 && d.compareTo(MEAL_BREAK) < 0;
        }
    }

    static Map<UUID, List<Brk>> breaksOf(JdbcClient db, List<UUID> entries) {
        Map<UUID, List<Brk>> out = new HashMap<>();
        if (entries.isEmpty()) {
            return out;
        }
        db.sql("select time_entry_id, started_at, ended_at, declared_unpaid from time_break where time_entry_id = any(?::uuid[])"
                        + " order by started_at")
                .params((Object) entries.stream().map(UUID::toString).toArray(String[]::new))
                .query((rs, n) -> {
                    java.sql.Timestamp end = rs.getTimestamp(3);
                    return new Brk(rs.getObject(1, UUID.class), rs.getTimestamp(2).toInstant(), end == null ? null : end.toInstant(),
                            rs.getBoolean(4));
                })
                .list().forEach(b -> out.computeIfAbsent(b.entryId(), k -> new ArrayList<>()).add(b));
        return out;
    }

    /** Seconds from {@code from} to {@code until}, less the unpaid breaks inside that span. */
    static long paidSeconds(Instant from, Instant until, List<Brk> breaks) {
        long secs = Duration.between(from, until).toSeconds();
        for (Brk b : breaks) {
            Instant end = b.endedAt();
            if (end == null || !b.unpaid()) {
                continue;
            }
            Instant s = b.startedAt().isAfter(from) ? b.startedAt() : from;
            Instant e = end.isBefore(until) ? end : until;
            if (e.isAfter(s)) {
                secs -= Duration.between(s, e).toSeconds();
            }
        }
        return secs;
    }
}
