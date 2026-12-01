-- Slice B12b: a discount applied to an order on the POS. The value is a frozen copy of the rule (an open discount keeps
-- the value typed), so a later rule edit never changes an order. A row is never deleted: removing it sets removed_at.
create table order_discount (
    id             uuid primary key,
    order_id       uuid not null references orders (id),
    line_id        uuid references order_line (id),
    discount_id    uuid not null references discount (id),
    name_snapshot  text not null check (length(name_snapshot) between 1 and 80),
    kind           text not null check (kind in ('PCT', 'AMOUNT')),
    pct_ppm        bigint check (pct_ppm between 1 and 1000000),
    amount_cents   bigint check (amount_cents > 0),
    comp           boolean not null,
    reason         text check (length(reason) between 1 and 200),
    applied_by     uuid not null references employee (id),
    approved_by    uuid references employee (id),
    applied_at     timestamptz not null default clock_timestamp(),
    removed_at     timestamptz,
    removed_by     uuid references employee (id),
    check ((kind = 'PCT') = (pct_ppm is not null)),
    check ((kind = 'AMOUNT') = (amount_cents is not null)),
    check ((removed_at is null) = (removed_by is null)),
    check (not comp or (line_id is not null and reason is not null and approved_by is not null))
);
create index order_discount_order on order_discount (order_id);

-- The line belongs to the order; only removal may change a row; rows are never deleted.
create function enforce_order_discount() returns trigger language plpgsql as $$
begin
    if tg_op = 'DELETE' or tg_op = 'TRUNCATE' then
        raise exception 'order discounts are never deleted' using errcode = 'check_violation';
    end if;
    if new.line_id is not null and not exists (select 1 from order_line where id = new.line_id and order_id = new.order_id) then
        raise exception 'discount line is not on the order' using errcode = 'check_violation';
    end if;
    if tg_op = 'UPDATE' and (old.removed_at is not null
            or (to_jsonb(new) - 'removed_at' - 'removed_by') <> (to_jsonb(old) - 'removed_at' - 'removed_by')) then
        raise exception 'an applied discount is frozen; only its removal is recorded' using errcode = 'check_violation';
    end if;
    return new;
end $$;
create trigger order_discount_frozen before insert or update or delete on order_discount
    for each row execute function enforce_order_discount();
create trigger order_discount_no_truncate before truncate on order_discount
    for each statement execute function enforce_order_discount();

-- Approver PIN attempts. A wrong PIN for a named approver counts against that person, so a guess on a shared POS
-- cannot borrow a manager's authority. Purged after 30 days.
create table staff_approval_attempt (
    employee_id  uuid        not null references employee (id),
    device_id    uuid        not null references device (id),
    at           timestamptz not null default clock_timestamp(),
    ok           boolean     not null
);
create index staff_approval_attempt_employee on staff_approval_attempt (employee_id, at);
