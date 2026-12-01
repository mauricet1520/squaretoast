-- K8 (docs/plans/kds-ops.md §10.8): fire by prep time. Items of a course start so that they finish together.

-- How long an item takes, in seconds. Null: no prep time, starts as soon as its course fires.
alter table menu_item add column prep_s int check (prep_s between 0 and 7200);

-- When a task starts: first fire + (longest prep on the course - own prep). Set once, at the course's first fire,
-- so holding, firing again or recalling never moves it. Null until the course fires.
alter table kitchen_task add column fire_at timestamptz;
create index kitchen_task_due on kitchen_task (fire_at) where state = 'WAITING';
