-- Slice B11a: a store's tip-pool rule, and pool eligibility judged on the jobs held during the pool's period.

-- Append-only: the newest row per store is in force, older rows stay for the pools that used them.
create table tip_policy (
    id           uuid primary key,
    location_id  uuid not null references location (id),
    basis        text not null check (basis in ('HOURS', 'POINTS')),
    created_by   uuid not null references app_user (id),
    created_at   timestamptz not null default now()
);
create index tip_policy_location on tip_policy (location_id, created_at desc);

create table tip_policy_job (
    policy_id  uuid not null references tip_policy (id),
    job_id     uuid not null references job (id),
    points     int  not null check (points between 1 and 1000),
    primary key (policy_id, job_id)
);

create function tip_policy_frozen() returns trigger language plpgsql as $$
begin
    raise exception 'tip policies are history and never change' using errcode = 'check_violation';
end $$;

create trigger tip_policy_no_change before update or delete on tip_policy
    for each row execute function tip_policy_frozen();
create trigger tip_policy_job_no_change before update or delete on tip_policy_job
    for each row execute function tip_policy_frozen();

-- FLSA: a manager or supervisor job never receives, and the job belongs to the store's business.
create function tip_policy_job_rules() returns trigger language plpgsql as $$
declare
    j job%rowtype;
begin
    select * into j from job where id = new.job_id;
    if j.merchant_id is distinct from (select l.merchant_id from tip_policy p join location l on l.id = p.location_id
                                       where p.id = new.policy_id) then
        raise exception 'job % is not of this business', new.job_id using errcode = 'check_violation';
    end if;
    if j.is_manager or j.is_supervisor then
        raise exception 'job % is a manager or supervisor job; FLSA bars it from tip pools', new.job_id
            using errcode = 'check_violation';
    end if;
    return new;
end $$;

create trigger tip_policy_job_rules before insert on tip_policy_job
    for each row execute function tip_policy_job_rules();

-- Same rule as V19, but judged on the jobs held at the store during the pool's period, so a pool for a past day still
-- pays someone who has left since, and still bars someone who was a manager that day.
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
      and a.started_at < p_end and (a.ended_at is null or a.ended_at > p_start)
    for share of a, j;
    select bool_or(j.is_manager or j.is_supervisor), bool_or(j.boh), string_agg(j.name, ', ' order by j.name)
    into barred, boh, jobs
    from employee_job a join job j on j.id = a.job_id
    where a.employee_id = e.id and a.location_id = pool_location
      and a.started_at < p_end and (a.ended_at is null or a.ended_at > p_start);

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
