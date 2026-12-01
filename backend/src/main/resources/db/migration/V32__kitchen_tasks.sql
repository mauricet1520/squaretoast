-- K3 (docs/plans/kds-ops.md §10.3): stations, expo and station bump.

-- A station is a prep line or an expo screen. send_to: where its items show (its own screen, expo, or both).
alter table kds_station add column kind text not null default 'PREP' check (kind in ('PREP', 'EXPO'));
alter table kds_station add column send_to text not null default 'BOTH' check (send_to in ('STATION', 'EXPO', 'BOTH'));
alter table kds_station add column sort_no int not null default 0;

-- An item can go to several stations. menu_item.kds_station_id still routes too, for one release (back office).
create table menu_item_station (
    menu_item_id uuid not null references menu_item (id),
    station_id   uuid not null references kds_station (id),
    primary key (menu_item_id, station_id)
);
insert into menu_item_station (menu_item_id, station_id)
select id, kds_station_id from menu_item where kds_station_id is not null;

-- The station a kitchen screen starts on. A default, not a wall: stations in one location share one kitchen.
alter table device add column kds_station_id uuid references kds_station (id);

-- One piece of kitchen work: a line at one station. Made at commit; current state here, history in the event table.
create table kitchen_task (
    id             uuid primary key,
    order_line_id  uuid not null references order_line (id),
    station_id     uuid not null references kds_station (id),
    state          text not null default 'WAITING' check (state in ('WAITING', 'COOKING', 'DONE')),
    version        bigint not null default 0,
    unique (order_line_id, station_id)
);
create index kitchen_task_open on kitchen_task (station_id) where state <> 'DONE';

create table kitchen_task_event (
    seq        bigserial primary key,
    task_id    uuid not null references kitchen_task (id),
    from_state text not null check (from_state in ('WAITING', 'COOKING', 'DONE')),
    to_state   text not null check (to_state in ('WAITING', 'COOKING', 'DONE')),
    device_id  uuid,
    at         timestamptz not null default now(),
    check (from_state <> to_state)
);
create index kitchen_task_event_task on kitchen_task_event (task_id);

create trigger kitchen_task_event_append_only before update or delete on kitchen_task_event
    for each row execute function reject_append_only_mutation();
create trigger kitchen_task_event_no_truncate before truncate on kitchen_task_event
    for each statement execute function reject_append_only_mutation();
