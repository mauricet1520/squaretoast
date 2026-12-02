-- Slice B13: voids before payment. A void row is never changed or deleted; a line's live quantity is its qty less the
-- sum of its voids, and that sum can never pass the line's qty.
create table order_line_void (
    id           uuid primary key,
    order_id     uuid not null references orders (id),
    line_id      uuid not null references order_line (id),
    qty          integer not null check (qty > 0),
    reason       text not null check (length(reason) between 1 and 200),
    was_made     boolean not null,
    voided_by    uuid not null references employee (id),
    approved_by  uuid references employee (id),
    voided_at    timestamptz not null default clock_timestamp()
);
create index order_line_void_line on order_line_void (line_id);
create index order_line_void_order on order_line_void (order_id);

create function enforce_order_line_void() returns trigger language plpgsql as $$
declare
    ordered integer;
    voided  bigint;
begin
    if tg_op <> 'INSERT' then
        raise exception 'a void is never changed or deleted' using errcode = 'check_violation';
    end if;
    select qty into ordered from order_line where id = new.line_id and order_id = new.order_id for update;
    if ordered is null then
        raise exception 'void line is not on the order' using errcode = 'check_violation';
    end if;
    select coalesce(sum(qty), 0) into voided from order_line_void where line_id = new.line_id;
    if voided + new.qty > ordered then
        raise exception 'void of % would pass the % left on the line', new.qty, ordered - voided using errcode = 'check_violation';
    end if;
    return new;
end $$;
create trigger order_line_void_frozen before insert or update or delete on order_line_void
    for each row execute function enforce_order_line_void();
create trigger order_line_void_no_truncate before truncate on order_line_void
    for each statement execute function enforce_order_line_void();

-- What one unit of each line took from stock at commit, so a void puts back exactly that even after a recipe edit.
create table order_line_consumption (
    line_id            uuid    not null references order_line (id),
    inventory_item_id  uuid    not null references inventory_item (id),
    qty_per_unit       bigint  not null check (qty_per_unit > 0),
    primary key (line_id, inventory_item_id)
);
