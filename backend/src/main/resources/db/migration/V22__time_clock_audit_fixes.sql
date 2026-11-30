-- Slice B10 audit fixes: a time entry never opens on an ended job or for an archived person, even when the end
-- committed between the clock-in's checks and its insert (the FOR SHARE lock makes the trigger see the committed end).
create or replace function time_entry_rules() returns trigger language plpgsql as $$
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
    if tg_op = 'INSERT' and new.clock_out is null then
        if a.ended_at is not null then
            raise exception 'the job has ended' using errcode = 'check_violation';
        end if;
        if (select archived_at from employee where id = new.employee_id) is not null then
            raise exception 'the person is archived' using errcode = 'check_violation';
        end if;
    end if;
    return new;
end $$;
