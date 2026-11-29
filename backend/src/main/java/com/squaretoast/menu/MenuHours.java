package com.squaretoast.menu;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.zone.ZoneOffsetTransition;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * Slice B8: when a menu is open. Each window is (days, start, end) in the store's local time; day mask bit 0 is
 * Monday. A window whose end is before its start crosses midnight and belongs to the day it starts. Each window on
 * each day becomes a real interval of instants: a start or end inside a skipped hour falls on the moment the clock
 * jumps, and one inside a repeated hour counts at its first occurrence. No windows means always open.
 */
public final class MenuHours {

    /** One opening window. {@code daysMask} is 1..127, bit 0 = Monday. */
    public record Window(int daysMask, LocalTime start, LocalTime end) {}

    private record Span(Instant start, Instant end) {}

    /** Days before and after today that are scanned; a week plus the overnight spill-over covers every window. */
    private static final int BACK = 1;
    private static final int AHEAD = 8;

    private MenuHours() {}

    public static boolean openAt(List<Window> windows, Instant now, ZoneId zone) {
        if (windows.isEmpty()) {
            return true;
        }
        for (Span s : merged(windows, now, zone)) {
            if (!now.isBefore(s.start()) && now.isBefore(s.end())) {
                return true;
            }
        }
        return false;
    }

    /** The next moment the menu opens or closes after {@code now}, or null if it never changes (always open, or never). */
    public static @Nullable Instant nextChangeAt(List<Window> windows, Instant now, ZoneId zone) {
        if (windows.isEmpty()) {
            return null;
        }
        for (Span s : merged(windows, now, zone)) {
            if (now.isBefore(s.start())) {
                return s.start();
            }
            if (now.isBefore(s.end())) {
                return s.end();
            }
        }
        return null;
    }

    /** Whether bit {@code day} (1 = Monday .. 7 = Sunday) is set. */
    static boolean hasDay(int mask, int isoDay) {
        return (mask & (1 << (isoDay - 1))) != 0;
    }

    private static List<Span> merged(List<Window> windows, Instant now, ZoneId zone) {
        LocalDate today = LocalDate.ofInstant(now, zone);
        List<Span> spans = new ArrayList<>();
        for (Window w : windows) {
            if (w.start().equals(w.end())) {
                continue;
            }
            for (int i = -BACK; i <= AHEAD; i++) {
                LocalDate day = today.plusDays(i);
                if (!hasDay(w.daysMask(), day.getDayOfWeek().getValue())) {
                    continue;
                }
                LocalDate endDay = w.end().isAfter(w.start()) ? day : day.plusDays(1);
                Instant start = instant(day.atTime(w.start()), zone);
                Instant end = instant(endDay.atTime(w.end()), zone);
                if (end.isAfter(start)) {
                    spans.add(new Span(start, end));
                }
            }
        }
        spans.sort(Comparator.comparing(Span::start));
        List<Span> out = new ArrayList<>();
        for (Span s : spans) {
            if (!out.isEmpty() && !s.start().isAfter(out.getLast().end())) {
                Span last = out.removeLast();
                out.add(new Span(last.start(), s.end().isAfter(last.end()) ? s.end() : last.end()));
            } else {
                out.add(s);
            }
        }
        return out;
    }

    /** A local time as an instant: in a gap, the moment the clock jumps; in an overlap, the first occurrence. */
    private static Instant instant(LocalDateTime local, ZoneId zone) {
        ZoneOffsetTransition t = zone.getRules().getTransition(local);
        if (t != null && t.isGap()) {
            return t.getInstant();
        }
        return local.atZone(zone).toInstant(); // atZone keeps the earlier offset in an overlap
    }
}
