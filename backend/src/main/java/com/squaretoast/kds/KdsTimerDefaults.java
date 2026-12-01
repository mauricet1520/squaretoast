package com.squaretoast.kds;

/** K1 timer thresholds a location has until it sets its own: yellow at 8 minutes, red at 15. */
public final class KdsTimerDefaults {

    public static final int WARN_S = 480;
    public static final int LATE_S = 900;

    private KdsTimerDefaults() {}
}
