package com.squaretoast.menu;

import static org.assertj.core.api.Assertions.assertThat;

import com.squaretoast.menu.MenuHours.Window;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Slice B8: a menu's hours are windows of (days, start, end) in the store's time zone. Day mask bit 0 is Monday. A
 * window whose end is before its start crosses midnight and belongs to the day it starts. Each window is turned into
 * real instants: a start in a skipped hour opens when the clock jumps, a boundary in a repeated hour counts once.
 */
class MenuHoursTest {

    private static final ZoneId NY = ZoneId.of("America/New_York");
    private static final int MON = 1;
    private static final int THU = 1 << 3;
    private static final int FRI = 1 << 4;
    private static final int SAT = 1 << 5;
    private static final int SUN = 1 << 6;
    private static final int WEEKDAYS = 0b0011111;
    private static final int EVERY_DAY = 0b1111111;

    private static Window w(int days, String start, String end) {
        return new Window(days, LocalTime.parse(start), LocalTime.parse(end));
    }

    private static Instant t(String utc) {
        return Instant.parse(utc);
    }

    @Test
    void evaluatesInLocationTimezoneAcrossDst() {
        List<Window> lunch = List.of(w(EVERY_DAY, "11:00", "15:00"));
        // 2026-03-08 is the US spring-forward day: 15:30Z is 11:30 EDT (open); a day before, 15:30Z was 10:30 EST.
        assertThat(MenuHours.openAt(lunch, t("2026-03-08T15:30:00Z"), NY)).isTrue();
        assertThat(MenuHours.openAt(lunch, t("2026-03-07T15:30:00Z"), NY)).isFalse();
        assertThat(MenuHours.openAt(lunch, t("2026-03-07T16:30:00Z"), NY)).as("11:30 EST").isTrue();
        assertThat(MenuHours.openAt(lunch, t("2026-03-08T19:00:00Z"), NY)).as("15:00 EDT, end is exclusive").isFalse();
    }

    @Test
    void startInSkippedHourOpensAfterTheGap() {
        // On 2026-03-08 New York jumps from 02:00 EST to 03:00 EDT (07:00Z); 02:30 never happens.
        List<Window> late = List.of(w(SUN, "02:30", "04:00"));
        assertThat(MenuHours.openAt(late, t("2026-03-08T06:59:00Z"), NY)).as("01:59 EST").isFalse();
        assertThat(MenuHours.openAt(late, t("2026-03-08T07:00:00Z"), NY)).as("03:00 EDT").isTrue();
        assertThat(MenuHours.nextChangeAt(late, t("2026-03-08T06:59:00Z"), NY)).isEqualTo(t("2026-03-08T07:00:00Z"));
    }

    @Test
    void boundaryInRepeatedHourCountsOnce() {
        // On 2026-11-01 New York repeats 01:00-02:00 (first EDT, 05:00Z-06:00Z; then EST, 06:00Z-07:00Z).
        List<Window> early = List.of(w(SUN, "00:00", "01:30"));
        assertThat(MenuHours.openAt(early, t("2026-11-01T05:15:00Z"), NY)).as("first 01:15").isTrue();
        assertThat(MenuHours.nextChangeAt(early, t("2026-11-01T05:00:00Z"), NY)).isEqualTo(t("2026-11-01T05:30:00Z"));
        assertThat(MenuHours.openAt(early, t("2026-11-01T06:15:00Z"), NY)).as("second 01:15, already closed").isFalse();
    }

    @Test
    void overnightWindowCrossesMidnight() {
        List<Window> fridayLate = List.of(w(FRI, "22:00", "02:00"));
        // 2026-12-04 is a Friday; New York is UTC-5 in December.
        assertThat(MenuHours.openAt(fridayLate, t("2026-12-05T03:30:00Z"), NY)).as("Fri 22:30").isTrue();
        assertThat(MenuHours.openAt(fridayLate, t("2026-12-05T06:00:00Z"), NY)).as("Sat 01:00").isTrue();
        assertThat(MenuHours.openAt(fridayLate, t("2026-12-05T08:00:00Z"), NY)).as("Sat 03:00").isFalse();
        assertThat(MenuHours.openAt(fridayLate, t("2026-12-05T02:00:00Z"), NY)).as("Fri 21:00").isFalse();
        assertThat(MenuHours.openAt(fridayLate, t("2026-12-04T04:00:00Z"), NY)).as("Thu 23:00, not a Friday").isFalse();
        assertThat(MenuHours.openAt(List.of(w(THU, "22:00", "02:00")), t("2026-12-04T06:00:00Z"), NY))
                .as("Fri 01:00 belongs to Thursday's window").isTrue();
        assertThat(MenuHours.openAt(List.of(w(FRI, "22:00", "00:00")), t("2026-12-05T04:59:00Z"), NY))
                .as("an end of 00:00 means until midnight").isTrue();
    }

    @Test
    void overnightSundayWrapsToMonday() {
        List<Window> sundayLate = List.of(w(SUN, "22:00", "02:00"));
        // 2026-12-07 is a Monday: 06:00Z is Mon 01:00 in New York.
        assertThat(MenuHours.openAt(sundayLate, t("2026-12-07T06:00:00Z"), NY)).isTrue();
        assertThat(MenuHours.openAt(List.of(w(MON, "22:00", "02:00")), t("2026-12-07T06:00:00Z"), NY))
                .as("Mon 01:00 is not inside Monday's own window").isFalse();
    }

    @Test
    void noWindowsMeansAlwaysOpen() {
        assertThat(MenuHours.openAt(List.of(), t("2026-12-07T06:00:00Z"), NY)).isTrue();
        assertThat(MenuHours.nextChangeAt(List.of(), t("2026-12-07T06:00:00Z"), NY)).isNull();
    }

    @Test
    void nextChangeAtIsTheNextBoundary() {
        List<Window> lunch = List.of(w(WEEKDAYS, "11:00", "15:00"));
        // Fri 2026-12-04 16:00 EST is 21:00Z: closed, next opens Mon 2026-12-07 11:00 EST = 16:00Z.
        assertThat(MenuHours.nextChangeAt(lunch, t("2026-12-04T21:00:00Z"), NY)).isEqualTo(t("2026-12-07T16:00:00Z"));
        // Fri 12:00 EST (17:00Z): open, closes at 15:00 EST = 20:00Z.
        assertThat(MenuHours.nextChangeAt(lunch, t("2026-12-04T17:00:00Z"), NY)).isEqualTo(t("2026-12-04T20:00:00Z"));
        // Two touching windows make one open stretch: the change is when the second ends.
        List<Window> joined = List.of(w(FRI, "11:00", "15:00"), w(FRI, "15:00", "18:00"));
        assertThat(MenuHours.nextChangeAt(joined, t("2026-12-04T17:00:00Z"), NY)).isEqualTo(t("2026-12-04T23:00:00Z"));
        assertThat(MenuHours.nextChangeAt(List.of(w(SAT, "00:00", "00:00")), t("2026-12-04T17:00:00Z"), NY))
                .as("start equal to end is refused by the API; here it is simply never open").isNull();
    }
}
