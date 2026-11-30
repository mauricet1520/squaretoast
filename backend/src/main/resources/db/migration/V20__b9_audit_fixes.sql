-- Slice B9 audit fixes.

-- A job's default wage is money, so it carries its currency. Today every store is USD.
-- named "currency" like every money column, so the currency allowlist check covers it
alter table job add column currency char(3) not null default 'USD' references currency (code);

-- One open assignment per person, job and store: a second one is a wage change, not a new job.
create unique index employee_job_one_open on employee_job (employee_id, job_id, location_id) where ended_at is null;

-- Sign-in rows stay inside one business: the device is at the row's store, and the person works for that business.
create function staff_rows_same_store() returns trigger language plpgsql as $$
begin
    if (select location_id from device where id = new.device_id) is distinct from new.location_id then
        raise exception 'device is not at this location' using errcode = 'check_violation';
    end if;
    -- nested, not "and": plpgsql would read new.employee_id on staff_pin_attempt, which has none
    if tg_table_name = 'staff_session' then
        if (select merchant_id from employee where id = (to_jsonb(new) ->> 'employee_id')::uuid)
           is distinct from (select merchant_id from location where id = new.location_id) then
            raise exception 'employee and location belong to different merchants' using errcode = 'check_violation';
        end if;
    end if;
    return new;
end $$;
create trigger staff_session_same_store before insert or update on staff_session
    for each row execute function staff_rows_same_store();
create trigger staff_pin_attempt_same_store before insert or update on staff_pin_attempt
    for each row execute function staff_rows_same_store();

create index staff_session_device on staff_session (device_id, expires_at);
