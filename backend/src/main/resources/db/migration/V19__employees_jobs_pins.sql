-- Slice B9: one person (employee) per business, many job assignments across stores, a POS PIN, staff sessions.
-- The FLSA flags move from the person to the job; the tip-pool triggers now read the person's open jobs at the
-- pool's store. The triggers are replaced before the old columns are dropped (plpgsql would accept the drop and
-- then fail on every write).

-- ---------------------------------------------------------------------------------------------------------------
-- Jobs, defined once per business.
-- ---------------------------------------------------------------------------------------------------------------
create table job (
    id                  uuid primary key,
    merchant_id         uuid not null references merchant (id),
    name                text not null check (length(btrim(name)) between 1 and 80),
    tipped              boolean not null default false,
    is_manager          boolean not null default false,
    is_supervisor       boolean not null default false,
    boh                 boolean not null default false,
    default_wage_cents  bigint not null default 0 check (default_wage_cents >= 0),
    version             bigint not null default 0,
    archived_at         timestamptz
);
create unique index job_live_name on job (merchant_id, lower(btrim(name))) where archived_at is null;

-- ---------------------------------------------------------------------------------------------------------------
-- The person belongs to the business.
-- ---------------------------------------------------------------------------------------------------------------
alter table employee
    add column merchant_id  uuid references merchant (id),
    add column app_user_id  uuid references app_user (id),
    add column pin_hmac     bytea check (octet_length(pin_hmac) = 32),
    add column pin_key_id   text,
    add column archived_at  timestamptz,
    add column version      bigint not null default 0,
    add check ((pin_hmac is null) = (pin_key_id is null));
update employee e set merchant_id = l.merchant_id from location l where l.id = e.location_id;
alter table employee alter column merchant_id set not null;
create unique index employee_app_user on employee (app_user_id);
-- Nulls are distinct, so people without a PIN never clash.
create unique index employee_pin on employee (merchant_id, pin_hmac);

-- ---------------------------------------------------------------------------------------------------------------
-- An assignment: a person doing a job at a store, with its own wage. Ended, never deleted.
-- ---------------------------------------------------------------------------------------------------------------
create table employee_job (
    id                 uuid primary key,
    employee_id        uuid not null references employee (id),
    job_id             uuid not null references job (id),
    location_id        uuid not null references location (id),
    wage_cents         bigint not null check (wage_cents >= 0),
    currency           char(3) not null references currency (code),
    wage_needs_review  boolean not null default false,
    ended_at           timestamptz,
    version            bigint not null default 0
);
create index employee_job_person on employee_job (employee_id) where ended_at is null;
create index employee_job_store on employee_job (location_id) where ended_at is null;
create index employee_job_job on employee_job (job_id) where ended_at is null;

-- Backfill: one job per distinct (merchant, role, flags), a suffix when a name repeats; tipped is never guessed.
-- Each old row becomes one assignment at its store, paid the state's full minimum and flagged for review.
create temporary table b9_job_map on commit drop as
select gen_random_uuid() as id, merchant_id, role, is_manager, is_supervisor, boh,
       case when n = 1 then left(btrim(role), 80) else left(btrim(role), 72) || ' (' || n || ')' end as name
from (select merchant_id, role, is_manager, is_supervisor, boh,
             row_number() over (partition by merchant_id, lower(btrim(role)) order by is_manager, is_supervisor, boh) as n
      from (select distinct e.merchant_id, e.role, e.is_manager, e.is_supervisor, e.boh from employee e) d) r;

insert into job (id, merchant_id, name, is_manager, is_supervisor, boh)
select id, merchant_id, name, is_manager, is_supervisor, boh from b9_job_map;

insert into employee_job (id, employee_id, job_id, location_id, wage_cents, currency, wage_needs_review)
select gen_random_uuid(), e.id, m.id, e.location_id, p.min_wage_cents, l.currency, true
from employee e
join b9_job_map m on m.merchant_id = e.merchant_id and m.role = e.role and m.is_manager = e.is_manager
                 and m.is_supervisor = e.is_supervisor and m.boh = e.boh
join location l on l.id = e.location_id
join state_compliance_profile p on p.state_code = l.state_code;

-- ---------------------------------------------------------------------------------------------------------------
-- FLSA tip pools, judged on jobs. A person is barred from a pool at a store if any open job of theirs there is a
-- manager or supervisor job, if they are a 20%+ owner in active management, or (tip-credit store) any job is BOH.
-- ---------------------------------------------------------------------------------------------------------------

-- True when the person sits in an open pool at the store.
create function b9_in_open_pool(person uuid, store uuid) returns boolean language sql stable as $$
    select exists (select 1 from tip_pool_member m join tip_pool p on p.id = m.pool_id
                   where m.employee_id = person and p.location_id = store and p.closed_at is null)
$$;

create or replace function enforce_tip_pool_eligibility() returns trigger language plpgsql as $$
declare
    e employee%rowtype;
    pool_location uuid;
    pool_merchant uuid;
    tip_credit boolean;
    barred boolean;
    boh boolean;
    jobs text;
begin
    -- FOR SHARE on the person, their jobs there and the store: a concurrent promotion, new job, owner change or
    -- tip-credit switch waits for this insert and then sees the new member (and the reverse).
    select * into e from employee where id = new.employee_id for share;
    select p.location_id, l.merchant_id, l.uses_tip_credit into pool_location, pool_merchant, tip_credit
    from tip_pool p join location l on l.id = p.location_id
    where p.id = new.pool_id
    for share of l;

    perform 1 from employee_job a join job j on j.id = a.job_id
    where a.employee_id = e.id and a.location_id = pool_location and a.ended_at is null
    for share of a, j;
    select bool_or(j.is_manager or j.is_supervisor), bool_or(j.boh), string_agg(j.name, ', ' order by j.name)
    into barred, boh, jobs
    from employee_job a join job j on j.id = a.job_id
    where a.employee_id = e.id and a.location_id = pool_location and a.ended_at is null;

    if e.merchant_id is distinct from pool_merchant or jobs is null then
        raise exception 'employee % does not work at the pool''s location', e.id using errcode = 'check_violation';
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

-- Owner fields stay on the person; the business never changes.
create or replace function enforce_employee_pool_eligibility() returns trigger language plpgsql as $$
begin
    if new.merchant_id <> old.merchant_id then
        raise exception 'employee % cannot move to another business', new.id using errcode = 'check_violation';
    end if;
    if new.owner_equity_bps >= 2000 and new.owner_active_mgmt
       and exists (select 1 from tip_pool_member m join tip_pool p on p.id = m.pool_id
                   where m.employee_id = new.id and p.closed_at is null) then
        raise exception 'employee % is in an open tip pool; this change would make them ineligible under FLSA', new.id
            using errcode = 'check_violation';
    end if;
    return new;
end $$;

-- The app user link stays inside the business.
create function employee_same_merchant() returns trigger language plpgsql as $$
begin
    if new.app_user_id is not null
       and (select merchant_id from app_user where id = new.app_user_id) is distinct from new.merchant_id then
        raise exception 'employee and app user belong to different merchants' using errcode = 'check_violation';
    end if;
    return new;
end $$;
create trigger employee_same_merchant before insert or update on employee
    for each row execute function employee_same_merchant();

-- The lowest wage an open assignment may pay at a store for a job.
create function b9_wage_floor(store uuid, is_tipped boolean) returns bigint language sql stable as $$
    select case when is_tipped and l.uses_tip_credit then p.min_cash_wage_cents else p.min_wage_cents end
    from location l join state_compliance_profile p on p.state_code = l.state_code where l.id = store
$$;

create function enforce_employee_job() returns trigger language plpgsql as $$
declare
    j job%rowtype;
    person_merchant uuid;
    store_merchant uuid;
    tip_credit boolean;
begin
    if tg_op = 'UPDATE' and (new.employee_id <> old.employee_id or new.location_id <> old.location_id) then
        raise exception 'an assignment cannot move to another person or store' using errcode = 'check_violation';
    end if;
    if tg_op = 'UPDATE' and old.ended_at is not null then
        if new.ended_at is null then
            raise exception 'an ended assignment cannot reopen' using errcode = 'check_violation';
        end if;
        return new; -- history: nothing else to check
    end if;
    -- FOR UPDATE on the person conflicts with a pool insert's FOR SHARE, so the two cannot both win.
    select merchant_id into person_merchant from employee where id = new.employee_id for update;
    select l.merchant_id, l.uses_tip_credit into store_merchant, tip_credit from location l where l.id = new.location_id for share;
    select * into j from job where id = new.job_id for share;
    if person_merchant is distinct from j.merchant_id or person_merchant is distinct from store_merchant then
        raise exception 'person, job and store belong to different merchants' using errcode = 'check_violation';
    end if;
    if tg_op = 'INSERT' and j.archived_at is not null then
        raise exception 'job % is archived', j.id using errcode = 'check_violation';
    end if;
    if new.ended_at is not null then
        -- ending: refused while it would leave a pool member with no job at the pool's store
        if b9_in_open_pool(new.employee_id, new.location_id) and not exists (
                select 1 from employee_job a where a.employee_id = new.employee_id and a.location_id = new.location_id
                and a.ended_at is null and a.id <> new.id) then
            raise exception 'employee % is in an open tip pool at this store', new.employee_id using errcode = 'check_violation';
        end if;
        return new;
    end if;
    if new.wage_cents < b9_wage_floor(new.location_id, j.tipped) then
        raise exception 'wage % is below the floor at this store', new.wage_cents using errcode = 'check_violation';
    end if;
    if b9_in_open_pool(new.employee_id, new.location_id)
       and (j.is_manager or j.is_supervisor or (j.boh and tip_credit)) then
        raise exception 'employee % is in an open tip pool; this job would make them ineligible under FLSA', new.employee_id
            using errcode = 'check_violation';
    end if;
    return new;
end $$;
create trigger employee_job_rules before insert or update on employee_job
    for each row execute function enforce_employee_job();

create function enforce_job_change() returns trigger language plpgsql as $$
begin
    if new.merchant_id <> old.merchant_id then
        raise exception 'a job cannot move to another business' using errcode = 'check_violation';
    end if;
    if ((new.is_manager and not old.is_manager) or (new.is_supervisor and not old.is_supervisor) or (new.boh and not old.boh))
       and exists (
            select 1 from employee_job a
            join tip_pool_member m on m.employee_id = a.employee_id
            join tip_pool p on p.id = m.pool_id and p.location_id = a.location_id and p.closed_at is null
            join location l on l.id = a.location_id
            where a.job_id = new.id and a.ended_at is null
              and ((new.is_manager and not old.is_manager) or (new.is_supervisor and not old.is_supervisor)
                   or (new.boh and not old.boh and l.uses_tip_credit))) then
        raise exception 'job % is held by someone in an open tip pool; FLSA bars this change', new.id
            using errcode = 'check_violation';
    end if;
    if old.tipped and not new.tipped and exists (
            select 1 from employee_job a where a.job_id = new.id and a.ended_at is null
            and a.wage_cents < b9_wage_floor(a.location_id, false)) then
        raise exception 'job % pays a cash wage somewhere; raise those wages first', new.id using errcode = 'check_violation';
    end if;
    return new;
end $$;
create trigger job_rules before update on job
    for each row execute function enforce_job_change();

-- Same store rules as V3, on jobs; turning tip credit off is refused while someone is paid the cash wage there.
create or replace function enforce_location_tip_credit() returns trigger language plpgsql as $$
begin
    if new.uses_tip_credit and not (select tip_credit_allowed from state_compliance_profile
                                    where state_code = new.state_code) then
        raise exception 'state % does not allow a tip credit', new.state_code using errcode = 'check_violation';
    end if;
    if tg_op = 'UPDATE' and new.uses_tip_credit and not old.uses_tip_credit and exists (
            select 1 from tip_pool p
            join tip_pool_member m on m.pool_id = p.id
            where p.location_id = new.id and p.closed_at is null
              and (m.boh_snapshot or exists (select 1 from employee_job a join job j on j.id = a.job_id
                                             where a.employee_id = m.employee_id and a.location_id = new.id
                                               and a.ended_at is null and j.boh))) then
        raise exception 'location % has BOH staff in an open tip pool; cannot start taking a tip credit', new.id
            using errcode = 'check_violation';
    end if;
    if tg_op = 'UPDATE' and old.uses_tip_credit and not new.uses_tip_credit and exists (
            select 1 from employee_job a join state_compliance_profile p on p.state_code = new.state_code
            where a.location_id = new.id and a.ended_at is null and a.wage_cents < p.min_wage_cents) then
        raise exception 'location % pays a cash wage; raise those wages before ending the tip credit', new.id
            using errcode = 'check_violation';
    end if;
    return new;
end $$;

alter table employee
    drop column location_id,
    drop column role,
    drop column is_manager,
    drop column is_supervisor,
    drop column boh;

-- ---------------------------------------------------------------------------------------------------------------
-- POS sign-in: short sessions bound to one device, and the attempts that drive the lock.
-- ---------------------------------------------------------------------------------------------------------------
create table staff_session (
    id           uuid primary key,
    employee_id  uuid not null references employee (id),
    device_id    uuid not null references device (id),
    location_id  uuid not null references location (id),
    token_hash   bytea not null unique check (octet_length(token_hash) = 32),
    created_at   timestamptz not null default now(),
    expires_at   timestamptz not null,
    revoked_at   timestamptz
);
create index staff_session_person on staff_session (employee_id) where revoked_at is null;

create table staff_pin_attempt (
    id           bigint generated always as identity primary key,
    device_id    uuid not null references device (id),
    location_id  uuid not null references location (id),
    at           timestamptz not null default now(),
    ok           boolean not null
);
create index staff_pin_attempt_device on staff_pin_attempt (device_id, at);
create index staff_pin_attempt_store on staff_pin_attempt (location_id, at);

-- ---------------------------------------------------------------------------------------------------------------
-- Permissions and audit.
-- ---------------------------------------------------------------------------------------------------------------
alter table role_permission drop constraint role_permission_permission_check;
alter table role_permission add constraint role_permission_permission_check check (permission in ('MENU_EDIT',
    'MENU_PUBLISH', 'PRICE_EDIT', 'DISCOUNT_APPLY_MANAGER', 'VOID', 'REPORTS_SALES', 'REPORTS_LABOR', 'TIPS_MANAGE',
    'TIME_EDIT', 'STAFF_MANAGE', 'LOCATION_EDIT', 'AUDIT_READ', 'WAGE_EDIT'));

create or replace function audit_event_same_merchant() returns trigger language plpgsql as $fn$
begin
    if new.location_id is not null
            and (select merchant_id from location where id = new.location_id) is distinct from new.merchant_id then
        raise exception 'audit location is from another merchant';
    end if;
    if new.actor_user_id is not null
            and (select merchant_id from app_user where id = new.actor_user_id) is distinct from new.merchant_id then
        raise exception 'audit actor is from another merchant';
    end if;
    if new.actor_employee_id is not null
            and (select merchant_id from employee where id = new.actor_employee_id) is distinct from new.merchant_id then
        raise exception 'audit actor is from another merchant';
    end if;
    if new.approver_user_id is not null
            and (select merchant_id from app_user where id = new.approver_user_id) is distinct from new.merchant_id then
        raise exception 'audit approver is from another merchant';
    end if;
    return new;
end $fn$;
