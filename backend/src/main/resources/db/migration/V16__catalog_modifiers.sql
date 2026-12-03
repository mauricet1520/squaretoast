-- Slice B6: modifier groups and options in the catalog, owned by the business, a group or one store, linked to
-- catalog items and priced per store. modifier_group/modifier_option stay the per-location copies the POS reads;
-- B7 publishes into them.

create table catalog_modifier_group (
    id                uuid primary key,
    merchant_id       uuid not null references merchant (id),
    owner_scope_kind  text not null check (owner_scope_kind in ('MERCHANT', 'GROUP', 'LOCATION')),
    owner_scope_id    uuid not null,
    name              text not null check (length(name) between 1 and 80),
    min_select        int not null check (min_select >= 0),
    max_select        int not null check (max_select >= 1 and max_select >= min_select),
    version           bigint not null default 0,
    archived_at       timestamptz,
    created_at        timestamptz not null default now()
);
create index catalog_modifier_group_merchant on catalog_modifier_group (merchant_id);

-- A delta may be negative ("no cheese"); the order commit check still keeps every line at zero or more.
create table catalog_modifier_option (
    id                 uuid primary key,
    group_id           uuid not null references catalog_modifier_group (id),
    name               text not null check (length(name) between 1 and 80),
    price_delta_cents  bigint not null,
    currency           char(3) not null references currency (code),
    sort               int not null default 0 check (sort >= 0),
    archived_at        timestamptz,
    created_at         timestamptz not null default now()
);
create index catalog_modifier_option_group on catalog_modifier_option (group_id);

create table catalog_item_modifier_group (
    item_id   uuid not null references catalog_item (id),
    group_id  uuid not null references catalog_modifier_group (id),
    sort      int not null default 0 check (sort >= 0),
    primary key (item_id, group_id)
);
create index catalog_item_modifier_group_group on catalog_item_modifier_group (group_id);

create table catalog_option_price_override (
    option_id          uuid not null references catalog_modifier_option (id),
    location_id        uuid not null references location (id),
    price_delta_cents  bigint not null,
    primary key (option_id, location_id)
);

-- Everything stays inside one merchant, whatever the API does (as V9 and V15).
create function catalog_modifier_group_same_merchant() returns trigger language plpgsql as $$
begin
    if new.merchant_id is distinct from (case new.owner_scope_kind
            when 'MERCHANT' then (select id from merchant where id = new.owner_scope_id)
            when 'GROUP' then (select merchant_id from location_group where id = new.owner_scope_id)
            when 'LOCATION' then (select merchant_id from location where id = new.owner_scope_id) end) then
        raise exception 'modifier group owner scope belongs to another merchant';
    end if;
    return new;
end $$;
create trigger catalog_modifier_group_same_merchant before insert or update on catalog_modifier_group
    for each row execute function catalog_modifier_group_same_merchant();

create function catalog_item_modifier_group_same_merchant() returns trigger language plpgsql as $$
begin
    if (select merchant_id from catalog_item where id = new.item_id)
        is distinct from (select merchant_id from catalog_modifier_group where id = new.group_id) then
        raise exception 'item and modifier group belong to different merchants';
    end if;
    return new;
end $$;
create trigger catalog_item_modifier_group_same_merchant before insert or update on catalog_item_modifier_group
    for each row execute function catalog_item_modifier_group_same_merchant();

create function catalog_option_price_override_same_merchant() returns trigger language plpgsql as $$
begin
    if (select g.merchant_id from catalog_modifier_option o join catalog_modifier_group g on g.id = o.group_id
        where o.id = new.option_id)
        is distinct from (select merchant_id from location where id = new.location_id) then
        raise exception 'modifier option and location belong to different merchants';
    end if;
    return new;
end $$;
create trigger catalog_option_price_override_same_merchant before insert or update on catalog_option_price_override
    for each row execute function catalog_option_price_override_same_merchant();

-- An option never moves to another group (that would carry it to another merchant).
create function catalog_modifier_option_group_fixed() returns trigger language plpgsql as $$
begin
    if new.group_id is distinct from old.group_id then
        raise exception 'a modifier option cannot change group';
    end if;
    return new;
end $$;
create trigger catalog_modifier_option_group_fixed before update of group_id on catalog_modifier_option
    for each row execute function catalog_modifier_option_group_fixed();

-- A group's or item's owner never changes (its links, options and overrides were checked against it).
create function catalog_owner_fixed() returns trigger language plpgsql as $$
begin
    if new.merchant_id is distinct from old.merchant_id or new.owner_scope_kind is distinct from old.owner_scope_kind
        or new.owner_scope_id is distinct from old.owner_scope_id then
        raise exception 'a catalog owner scope cannot change';
    end if;
    return new;
end $$;
create trigger catalog_modifier_group_owner_fixed before update on catalog_modifier_group
    for each row execute function catalog_owner_fixed();
create trigger catalog_item_owner_fixed before update on catalog_item
    for each row execute function catalog_owner_fixed();
