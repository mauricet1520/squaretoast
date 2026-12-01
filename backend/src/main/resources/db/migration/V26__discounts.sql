-- Slice B12a: discount rules owned by the business, a group or one store (like catalog items). Live when saved; an
-- order keeps a frozen copy of what it used (B12b), so editing a rule never changes an order.
create table discount (
    id                uuid primary key,
    merchant_id       uuid not null references merchant (id),
    owner_scope_kind  text not null check (owner_scope_kind in ('MERCHANT', 'GROUP', 'LOCATION')),
    owner_scope_id    uuid not null,
    name              text not null check (length(name) between 1 and 80),
    kind              text not null check (kind in ('PCT', 'AMOUNT', 'OPEN_PCT', 'OPEN_AMOUNT')),
    pct_ppm           bigint check (pct_ppm between 1 and 1000000),
    amount_cents      bigint check (amount_cents > 0),
    max_pct_ppm       bigint check (max_pct_ppm between 1 and 1000000),
    max_amount_cents  bigint check (max_amount_cents > 0),
    currency          char(3) references currency (code),
    applies_to        text not null check (applies_to in ('CHECK', 'ITEM')),
    comp              boolean not null default false,
    needs_approval    boolean not null default false,
    schedule_days     int check (schedule_days between 0 and 127),  -- bit 0 = Monday .. bit 6 = Sunday; 0 = every day
    schedule_start    time,
    schedule_end      time,
    archived_at       timestamptz,
    version           bigint not null default 0,
    created_at        timestamptz not null default now(),
    check ((kind = 'PCT') = (pct_ppm is not null)),
    check ((kind = 'AMOUNT') = (amount_cents is not null)),
    check ((kind = 'OPEN_PCT') = (max_pct_ppm is not null)),
    check ((kind = 'OPEN_AMOUNT') = (max_amount_cents is not null)),
    check ((kind in ('AMOUNT', 'OPEN_AMOUNT')) = (currency is not null)),
    check (not comp or (applies_to = 'ITEM' and kind = 'PCT' and pct_ppm = 1000000 and needs_approval)),
    check (num_nonnulls(schedule_days, schedule_start, schedule_end) in (0, 3)),
    check (schedule_start is distinct from schedule_end or schedule_start is null)
);
create index discount_merchant on discount (merchant_id);

-- An ITEM discount may be limited to these catalog items; none listed means any item.
create table discount_item (
    discount_id      uuid not null references discount (id),
    catalog_item_id  uuid not null references catalog_item (id),
    primary key (discount_id, catalog_item_id)
);

create function discount_item_same_merchant() returns trigger language plpgsql as $$
begin
    if (select merchant_id from discount where id = new.discount_id)
            is distinct from (select merchant_id from catalog_item where id = new.catalog_item_id) then
        raise exception 'discount and catalog item belong to different merchants' using errcode = 'check_violation';
    end if;
    if (select applies_to from discount where id = new.discount_id) <> 'ITEM' then
        raise exception 'only an item discount lists items' using errcode = 'check_violation';
    end if;
    return new;
end $$;
create trigger discount_item_same_merchant before insert or update on discount_item
    for each row execute function discount_item_same_merchant();
