package com.squaretoast.kds;

import com.squaretoast.domain.kitchen.SpeedStats;
import java.util.List;
import java.util.Map;

/**
 * K10: speed of service for one location over a time range (by when tickets first fired). Daypart keys are
 * {@link com.squaretoast.domain.kitchen.Daypart} names; channel keys are the order's fulfillment channel. Only
 * dayparts and channels with tickets appear.
 */
public record SpeedReport(SpeedStats fireToReady, SpeedStats readyToServed, Map<String, SpeedStats> byDaypart,
                          Map<String, SpeedStats> byChannel, List<StationSpeed> stations) {

    /** Cook time per station: a task's first start to its last finish (a recall and re-bump counts in full). */
    public record StationSpeed(String station, SpeedStats cook) {}
}
