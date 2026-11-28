-- Slice B5: one catalog item for the business, a group or one store, with a base price, price levels and
-- per-location overrides. menu_item stays the per-location copy the POS, KDS and QR read; B7 publishes into it.

create table price_level (
    id           uuid primary key,
    merchant_id  uuid not null references merchant (id),
    name         text not null check (length(name) between 1 and 80),
    archived_at  timestamptz,
    created_at   timestamptz not null default now()
);
create unique index price_level_live_name on price_level (merchant_id, lower(name)) where archived_at is null;

alter table location add column price_level_id uuid references price_level (id);

create table catalog_item (
    id                uuid primary key,
    merchant_id       uuid not null references merchant (id),
    owner_scope_kind  text not null check (owner_scope_kind in ('MERCHANT', 'GROUP', 'LOCATION')),
    owner_scope_id    uuid not null,
    name              text not null check (length(name) between 1 and 120),
    tax_category      text not null check (length(tax_category) between 1 and 40),
    temp              text not null default 'NA' check (temp in ('HOT', 'COLD', 'NA')),
    default_course    int not null default 1 check (default_course >= 1),
    base_price_cents  bigint not null check (base_price_cents >= 0),
    currency          char(3) not null references currency (code),
    version           bigint not null default 0,
    archived_at       timestamptz,
    created_at        timestamptz not null default now()
);
create index catalog_item_merchant on catalog_item (merchant_id);

create table catalog_price_level_price (
    item_id         uuid not null references catalog_item (id),
    price_level_id  uuid not null references price_level (id),
    price_cents     bigint not null check (price_cents >= 0),
    primary key (item_id, price_level_id)
);

create table catalog_price_override (
    item_id      uuid not null references catalog_item (id),
    location_id  uuid not null references location (id),
    price_cents  bigint not null check (price_cents >= 0),
    primary key (item_id, location_id)
);

-- Everything stays inside one merchant, whatever the API does (as V9).
create function catalog_item_same_merchant() returns trigger language plpgsql as $$
begin
    if new.merchant_id is distinct from (case new.owner_scope_kind
            when 'MERCHANT' then (select id from merchant where id = new.owner_scope_id)
            when 'GROUP' then (select merchant_id from location_group where id = new.owner_scope_id)
            when 'LOCATION' then (select merchant_id from location where id = new.owner_scope_id) end) then
        raise exception 'catalog item owner scope belongs to another merchant';
    end if;
    return new;
end $$;
create trigger catalog_item_same_merchant before insert or update on catalog_item
    for each row execute function catalog_item_same_merchant();

create function catalog_price_override_same_merchant() returns trigger language plpgsql as $$
begin
    if (select merchant_id from catalog_item where id = new.item_id)
        is distinct from (select merchant_id from location where id = new.location_id) then
        raise exception 'item and location belong to different merchants';
    end if;
    return new;
end $$;
create trigger catalog_price_override_same_merchant before insert or update on catalog_price_override
    for each row execute function catalog_price_override_same_merchant();

create function catalog_price_level_price_same_merchant() returns trigger language plpgsql as $$
begin
    if (select merchant_id from catalog_item where id = new.item_id)
        is distinct from (select merchant_id from price_level where id = new.price_level_id) then
        raise exception 'item and price level belong to different merchants';
    end if;
    return new;
end $$;
create trigger catalog_price_level_price_same_merchant before insert or update on catalog_price_level_price
    for each row execute function catalog_price_level_price_same_merchant();

create function location_price_level_same_merchant() returns trigger language plpgsql as $$
begin
    if new.price_level_id is not null
        and new.merchant_id is distinct from (select merchant_id from price_level where id = new.price_level_id) then
        raise exception 'location and price level belong to different merchants';
    end if;
    return new;
end $$;
create trigger location_price_level_same_merchant before insert or update of price_level_id on location
    for each row execute function location_price_level_same_merchant();
