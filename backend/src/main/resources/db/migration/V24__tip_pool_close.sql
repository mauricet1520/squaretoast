-- Slice B11b: closing a store's tips for a business day.

-- One row per store and day, locked FOR UPDATE by a close (and, from B11c, by time edits and late tips), so they never
-- interleave.
create table tip_pool_day (
    location_id    uuid not null references location (id),
    business_date  date not null,
    primary key (location_id, business_date)
);

alter table tip_pool
    add column merchant_id    uuid references merchant (id),
    add column policy_id      uuid references tip_policy (id),
    add column business_date  date,
    add column seq            int check (seq >= 1),
    add column tips_cents     bigint check (tips_cents >= 0),
    add column currency       char(3) references currency (code),
    add column closed_by      uuid references app_user (id);
create unique index tip_pool_day_seq on tip_pool (location_id, business_date, seq);

alter table tip_pool_member
    add column seconds      bigint not null default 0 check (seconds >= 0),
    add column weight       bigint not null default 0 check (weight >= 0),
    add column share_cents  bigint not null default 0 check (share_cents >= 0);

-- Which tips went into which pool, with the amount pooled. A tip raised after close adds a row in a later pool for the
-- difference, so the rows for a payment always sum to what was pooled (less tip_pool_refund rows, V25).
create table tip_pool_payment (
    pool_id     uuid   not null references tip_pool (id),
    payment_id  uuid   not null references payment (id),
    tip_cents   bigint not null check (tip_cents >= 0),
    primary key (pool_id, payment_id)
);
create index tip_pool_payment_payment on tip_pool_payment (payment_id);

create function enforce_tip_pool_payment_frozen() returns trigger language plpgsql as $$
begin
    if tg_op = 'TRUNCATE' then
        raise exception 'pooled tips are payroll history and cannot be truncated' using errcode = 'check_violation';
    end if;
    if tg_op in ('UPDATE', 'DELETE') then
        perform assert_tip_pool_open(old.pool_id);
    end if;
    if tg_op in ('INSERT', 'UPDATE') then
        perform assert_tip_pool_open(new.pool_id);
    end if;
    if tg_op = 'DELETE' then
        return old;
    end if;
    return new;
end $$;

create trigger tip_pool_payment_frozen before insert or update or delete on tip_pool_payment
    for each row execute function enforce_tip_pool_payment_frozen();
create trigger tip_pool_payment_no_truncate before truncate on tip_pool_payment
    for each statement execute function enforce_tip_pool_payment_frozen();

-- Same rule as V23, but a job also counts as held during the period when it has worked time there. A manager may add a
-- new hire's missed first shift from before the job's start (B10), and that shift's tips are still owed.
create or replace function enforce_tip_pool_eligibility() returns trigger language plpgsql as $$
declare
    e employee%rowtype;
    pool_location uuid;
    pool_merchant uuid;
    tip_credit boolean;
    p_start timestamptz;
    p_end timestamptz;
    barred boolean;
    boh boolean;
    jobs text;
begin
    select * into e from employee where id = new.employee_id for share;
    select p.location_id, l.merchant_id, l.uses_tip_credit, p.period_start, p.period_end
    into pool_location, pool_merchant, tip_credit, p_start, p_end
    from tip_pool p join location l on l.id = p.location_id
    where p.id = new.pool_id
    for share of l;

    perform 1 from employee_job a join job j on j.id = a.job_id
    where a.employee_id = e.id and a.location_id = pool_location
      and ((a.started_at < p_end and (a.ended_at is null or a.ended_at > p_start))
           or exists (select 1 from time_entry t where t.employee_job_id = a.id and t.voided_at is null
                      and t.clock_in < p_end and coalesce(t.clock_out, 'infinity') > p_start))
    for share of a, j;
    select bool_or(j.is_manager or j.is_supervisor), bool_or(j.boh), string_agg(j.name, ', ' order by j.name)
    into barred, boh, jobs
    from employee_job a join job j on j.id = a.job_id
    where a.employee_id = e.id and a.location_id = pool_location
      and ((a.started_at < p_end and (a.ended_at is null or a.ended_at > p_start))
           or exists (select 1 from time_entry t where t.employee_job_id = a.id and t.voided_at is null
                      and t.clock_in < p_end and coalesce(t.clock_out, 'infinity') > p_start));

    if e.merchant_id is distinct from pool_merchant or jobs is null then
        raise exception 'employee % did not work at the pool''s location then', e.id using errcode = 'check_violation';
    end if;
    if barred or (e.owner_equity_bps >= 2000 and e.owner_active_mgmt) then
        raise exception 'employee % is a manager, supervisor or 20%%+ active owner; FLSA bars tip pool membership', e.id
            using errcode = 'check_violation';
    end if;
    if (new.boh_snapshot or boh) and tip_credit then
        raise exception 'BOH staff cannot join a tip pool at a tip-credit location' using errcode = 'check_violation';
    end if;
    return new;
end $$;
