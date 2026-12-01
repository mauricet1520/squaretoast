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

    /**
     * Cook time per station: a task's first start to its last finish, counted only when that finish was the station's
     * own bump (not expo or the course finishing everything). A recall and re-bump counts in full; so does a hold
     * pause in between. Late uses the station's own late time when it has one.
     */
    public record StationSpeed(String station, SpeedStats cook) {}
}
