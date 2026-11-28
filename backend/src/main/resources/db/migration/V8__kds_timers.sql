-- K1 (docs/plans/kds-ops.md): ticket timers and colour alerts.

-- When the kitchen first got the course. Kept when a course is held and fired again, so the timer never resets.
alter table course add column fired_at timestamptz;
update course c set fired_at = (select min(x.at) from course_transition x where x.course_id = c.id and x.to_state = 'FIRE')
where c.state in ('FIRE', 'PREPPING', 'READY', 'SERVED');

-- Yellow and red timer thresholds: one location default (station null) and optional per-station overrides.
create table kds_alert_policy (
    location_id   uuid not null references location (id),
    station_id    uuid references kds_station (id),
    warn_after_s  int  not null check (warn_after_s > 0),
    late_after_s  int  not null,
    check (late_after_s > warn_after_s),
    unique nulls not distinct (location_id, station_id)
);
