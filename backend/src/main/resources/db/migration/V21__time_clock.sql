-- Slice B10: the time clock. Workweek settings on the business, wage history on assignments, time entries with the
-- wage in force when they started, breaks, and a punch log that makes POS punches idempotent and keeps offline
-- punches that did not fit for a manager.

-- ---------------------------------------------------------------------------------------------------------------
-- The business's workweek: a fixed 168 hours (FLSA), starting at local midnight on workweek_start_dow (0 = Sunday)
-- in the business's own time zone. Entries on or before time_locked_through are closed to edits.
-- ---------------------------------------------------------------------------------------------------------------
alter table merchant
    add column timezone            text not null default 'America/New_York',
    add column workweek_start_dow  smallint not null default 0 check (workweek_start_dow between 0 and 6),
    add column time_locked_through date;

do $$
begin
    if exists (select 1 from location group by merchant_id having count(distinct timezone) > 1) then
        raise exception 'a business has stores in different time zones: set merchant.timezone by hand before B10';
    end if;
end $$;
update merchant m set timezone = l.timezone
from (select merchant_id, min(timezone) as timezone from location group by merchant_id) l
where l.merchant_id = m.id;

-- ---------------------------------------------------------------------------------------------------------------
-- Wage history: an assignment's wage now changes by adding a rate row, so a raise never reprices past weeks.
-- ---------------------------------------------------------------------------------------------------------------
alter table employee_job
    add column started_at       timestamptz not null default now(),
    add column overtime_exempt  boolean not null default false;

create table employee_job_rate (
    id               bigint generated always as identity primary key,
    employee_job_id  uuid not null references employee_job (id),
    effective_from   timestamptz not null default now(),
    wage_cents       bigint not null check (wage_cents >= 0),
    currency         char(3) not null references currency (code),
    overtime_exempt  boolean not null
);
create index employee_job_rate_by_job on employee_job_rate (employee_job_id, effective_from);

insert into employee_job_rate (employee_job_id, effective_from, wage_cents, currency, overtime_exempt)
select id, started_at, wage_cents, currency, overtime_exempt from employee_job;

create function employee_job_rate_history() returns trigger language plpgsql as $$
begin
    if tg_op = 'INSERT' or new.wage_cents is distinct from old.wage_cents
       or new.overtime_exempt is distinct from old.overtime_exempt or new.currency is distinct from old.currency then
        insert into employee_job_rate (employee_job_id, wage_cents, currency, overtime_exempt)
        values (new.id, new.wage_cents, new.currency, new.overtime_exempt);
    end if;
    return null;
end $$;
create trigger employee_job_rate_history after insert or update on employee_job
    for each row execute function employee_job_rate_history();

create function employee_job_rate_frozen() returns trigger language plpgsql as $$
begin
    raise exception 'wage history is append-only' using errcode = 'check_violation';
end $$;
create trigger employee_job_rate_frozen before update or delete on employee_job_rate
    for each row execute function employee_job_rate_frozen();

-- ---------------------------------------------------------------------------------------------------------------
-- Time entries. The wage, tipped flag, the store's full minimum wage and exemption are copied in at clock-in.
-- ---------------------------------------------------------------------------------------------------------------
create table time_entry (
    id               uuid primary key,
    employee_id      uuid not null references employee (id),
    employee_job_id  uuid not null references employee_job (id),
    location_id      uuid not null references location (id),
    device_id        uuid references device (id),
    clock_in         timestamptz not null,
    clock_out        timestamptz,
    source           text not null check (source in ('POS', 'OFFLINE', 'ADMIN')),
    wage_cents       bigint not null check (wage_cents >= 0),
    currency         char(3) not null references currency (code),
    tipped           boolean not null,
    min_wage_cents   bigint not null check (min_wage_cents >= 0),
    overtime_exempt  boolean not null default false,
    needs_review     boolean not null default false,
    review_reason    text,
    voided_at        timestamptz,
    void_reason      text,
    created_at       timestamptz not null default now(),
    version          bigint not null default 0,
    check (clock_out is null or clock_out >= clock_in),
    check ((voided_at is null) = (void_reason is null))
);
-- Nobody is clocked in twice, anywhere in the business.
create unique index time_entry_one_open on time_entry (employee_id) where clock_out is null and voided_at is null;
create index time_entry_person_time on time_entry (employee_id, clock_in);
create index time_entry_store_time on time_entry (location_id, clock_in);

create function time_entry_rules() returns trigger language plpgsql as $$
declare
    a employee_job%rowtype;
begin
    -- FOR SHARE: a clock-in cannot race with ending the job or archiving the person
    select * into a from employee_job where id = new.employee_job_id for share;
    if a.employee_id is distinct from new.employee_id or a.location_id is distinct from new.location_id then
        raise exception 'time entry does not match its assignment' using errcode = 'check_violation';
    end if;
    if new.device_id is not null
       and (select location_id from device where id = new.device_id) is distinct from new.location_id then
        raise exception 'device is not at this location' using errcode = 'check_violation';
    end if;
    return new;
end $$;
create trigger time_entry_rules before insert or update on time_entry
    for each row execute function time_entry_rules();

-- Ending a job, or archiving (which ends every job), is refused while the person is clocked in on it.
create function employee_job_not_clocked_in() returns trigger language plpgsql as $$
begin
    if new.ended_at is not null and old.ended_at is null and exists (
        select 1 from time_entry where employee_job_id = new.id and clock_out is null and voided_at is null) then
        raise exception 'clocked in on this job' using errcode = 'check_violation';
    end if;
    return new;
end $$;
create trigger employee_job_not_clocked_in before update on employee_job
    for each row execute function employee_job_not_clocked_in();

-- ---------------------------------------------------------------------------------------------------------------
-- Breaks lie inside their entry and never overlap. The server decides pay from the length (§16), not the device.
-- ---------------------------------------------------------------------------------------------------------------
create table time_break (
    id               uuid primary key,
    time_entry_id    uuid not null references time_entry (id),
    started_at       timestamptz not null,
    ended_at         timestamptz,
    declared_unpaid  boolean not null default false,
    check (ended_at is null or ended_at >= started_at)
);
create index time_break_entry on time_break (time_entry_id);
create unique index time_break_one_open on time_break (time_entry_id) where ended_at is null;

create function time_break_rules() returns trigger language plpgsql as $$
declare
    e time_entry%rowtype;
begin
    select * into e from time_entry where id = new.time_entry_id for update;
    if new.started_at < e.clock_in or coalesce(new.ended_at, new.started_at) > coalesce(e.clock_out, 'infinity') then
        raise exception 'break outside its time entry' using errcode = 'check_violation';
    end if;
    if exists (select 1 from time_break b where b.time_entry_id = new.time_entry_id and b.id <> new.id
               and tstzrange(b.started_at, coalesce(b.ended_at, 'infinity')) &&
                   tstzrange(new.started_at, coalesce(new.ended_at, 'infinity'))) then
        raise exception 'breaks overlap' using errcode = 'check_violation';
    end if;
    return new;
end $$;
create trigger time_break_rules before insert or update on time_break
    for each row execute function time_break_rules();

-- ---------------------------------------------------------------------------------------------------------------
-- Every POS punch, live or replayed from offline. (device_id, client_id) makes a retry the same punch; a punch that
-- did not fit (applied = false) or looks odd stays here with needs_review for a manager.
-- ---------------------------------------------------------------------------------------------------------------
create table punch (
    id              uuid primary key,
    device_id       uuid not null references device (id),
    client_id       uuid not null,
    employee_id     uuid not null references employee (id),
    location_id     uuid not null references location (id),
    kind            text not null check (kind in ('IN', 'OUT', 'BREAK_START', 'BREAK_END')),
    source          text not null check (source in ('POS', 'OFFLINE')),
    body_hash       bytea not null check (octet_length(body_hash) = 32),
    at              timestamptz not null,
    queued_at       timestamptz,
    received_at     timestamptz not null default now(),
    applied         boolean not null,
    time_entry_id   uuid references time_entry (id),
    needs_review    boolean not null default false,
    review_reason   text,
    resolved_at     timestamptz,
    unique (device_id, client_id)
);
create index punch_review on punch (location_id) where needs_review and resolved_at is null;
create index punch_person on punch (employee_id, at);

create function punch_same_store() returns trigger language plpgsql as $$
begin
    if (select location_id from device where id = new.device_id) is distinct from new.location_id
       or (select merchant_id from employee where id = new.employee_id)
          is distinct from (select merchant_id from location where id = new.location_id) then
        raise exception 'punch outside its store' using errcode = 'check_violation';
    end if;
    return new;
end $$;
create trigger punch_same_store before insert or update on punch
    for each row execute function punch_same_store();
