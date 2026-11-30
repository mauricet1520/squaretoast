package com.squaretoast.domain.kitchen;

import java.time.LocalTime;

/** K10: the part of the day a ticket fired in, on the location's local clock. */
public enum Daypart {
    BREAKFAST, LUNCH, DINNER, LATE_NIGHT;

    /** 05:00–10:59 breakfast, 11:00–15:59 lunch, 16:00–21:59 dinner, otherwise late night. */
    public static Daypart of(LocalTime t) {
        int h = t.getHour();
        if (h >= 5 && h < 11) {
            return BREAKFAST;
        }
        if (h >= 11 && h < 16) {
            return LUNCH;
        }
        if (h >= 16 && h < 22) {
            return DINNER;
        }
        return LATE_NIGHT;
    }
}
