-- K9/K10 audit (docs/plans/kds-ops.md).

-- Station cook time counts only work a station bumped itself; an expo or course bump that finishes everything is not
-- a station's time. Older rows: false (not counted).
alter table kitchen_task_event add column by_station boolean not null default false;

-- Speed-of-service and load queries walk history per course and per location.
create index course_transition_course on course_transition (course_id, to_state, at);
create index orders_location on orders (location_id);
create index course_fired on course (fired_at) where fired_at is not null;
