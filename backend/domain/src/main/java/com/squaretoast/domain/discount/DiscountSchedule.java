package com.squaretoast.domain.discount;

import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.EnumSet;
import java.util.Set;

/**
 * Slice B12: when a discount may be applied, in the store's own time zone. The window runs from {@code start} to
 * {@code end} (end exclusive) on each listed day, or on every day when none is listed. An end before the start crosses
 * midnight: the early hours belong to the day the window started.
 */
public record DiscountSchedule(Set<DayOfWeek> days, LocalTime start, LocalTime end) {

    public DiscountSchedule {
        if (start.equals(end)) {
            throw new IllegalArgumentException("start and end must differ");
        }
        days = days.isEmpty() ? Set.of() : Set.copyOf(EnumSet.copyOf(days));
    }

    public boolean isOpen(Instant at, ZoneId zone) {
        ZonedDateTime local = at.atZone(zone);
        LocalTime t = local.toLocalTime();
        if (start.isBefore(end)) {
            return !t.isBefore(start) && t.isBefore(end) && onDay(local.getDayOfWeek());
        }
        if (!t.isBefore(start)) {
            return onDay(local.getDayOfWeek());
        }
        return t.isBefore(end) && onDay(local.getDayOfWeek().minus(1));
    }

    private boolean onDay(DayOfWeek d) {
        return days.isEmpty() || days.contains(d);
    }
}
