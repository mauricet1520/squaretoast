-- Slice B8: catalog menus (named, ordered sections of catalog items) with opening hours and channels, and the
-- store copies that B7's publish writes. Hours are local wall-clock times in location.timezone; dow_mask bit 0 is
-- Monday. A window whose end is before its start crosses midnight. No windows means always open.

create table catalog_menu (
    id                uuid primary key,
    merchant_id       uuid not null references merchant (id),
    owner_scope_kind  text not null check (owner_scope_kind in ('MERCHANT', 'GROUP', 'LOCATION')),
    owner_scope_id    uuid not null,
    name              text not null check (length(name) between 1 and 80),
    version           bigint not null default 0,
    archived_at       timestamptz,
    created_at        timestamptz not null default now()
);
create index catalog_menu_merchant on catalog_menu (merchant_id);

create table catalog_menu_section (
    id       uuid primary key,
    menu_id  uuid not null references catalog_menu (id),
    name     text not null check (length(name) between 1 and 80),
    sort     int not null check (sort >= 0),
    unique (menu_id, sort)
);

create table catalog_menu_section_item (
    section_id  uuid not null references catalog_menu_section (id),
    item_id     uuid not null references catalog_item (id),
    sort        int not null check (sort >= 0),
    primary key (section_id, item_id)
);
create index catalog_menu_section_item_item on catalog_menu_section_item (item_id);

create table catalog_menu_hours (
    menu_id      uuid not null references catalog_menu (id),
    dow_mask     int not null check (dow_mask between 1 and 127),
    start_local  time not null,
    end_local    time not null,
    check (start_local <> end_local)
);
create index catalog_menu_hours_menu on catalog_menu_hours (menu_id);

create table catalog_menu_channel (
    menu_id  uuid not null references catalog_menu (id),
    channel  text not null check (channel in ('POS', 'QR')),
    primary key (menu_id, channel)
);

-- Store side: what the POS and QR read. Menus are turned off, never deleted; their child rows hold no order history,
-- so publish replaces them as a whole.
create table menu (
    id           uuid primary key,
    location_id  uuid not null references location (id),
    name         text not null,
    active       boolean not null default true
);
create index menu_location on menu (location_id);

create table menu_section (
    id       uuid primary key,
    menu_id  uuid not null references menu (id),
    name     text not null,
    sort     int not null check (sort >= 0)
);
create index menu_section_menu on menu_section (menu_id);

create table menu_section_item (
    section_id    uuid not null references menu_section (id),
    menu_item_id  uuid not null references menu_item (id),
    sort          int not null check (sort >= 0),
    primary key (section_id, menu_item_id)
);

create table menu_hours (
    menu_id      uuid not null references menu (id),
    dow_mask     int not null check (dow_mask between 1 and 127),
    start_local  time not null,
    end_local    time not null,
    check (start_local <> end_local)
);
create index menu_hours_menu on menu_hours (menu_id);

create table menu_channel (
    menu_id  uuid not null references menu (id),
    channel  text not null check (channel in ('POS', 'QR')),
    primary key (menu_id, channel)
);

-- Tenant and location guards.
create function catalog_menu_same_merchant() returns trigger language plpgsql as $$
begin
    if new.merchant_id is distinct from (case new.owner_scope_kind
            when 'MERCHANT' then (select id from merchant where id = new.owner_scope_id)
            when 'GROUP' then (select merchant_id from location_group where id = new.owner_scope_id)
            when 'LOCATION' then (select merchant_id from location where id = new.owner_scope_id) end) then
        raise exception 'menu owner scope belongs to another merchant';
    end if;
    return new;
end $$;
create trigger catalog_menu_same_merchant before insert or update on catalog_menu
    for each row execute function catalog_menu_same_merchant();
create trigger catalog_menu_owner_fixed before update on catalog_menu
    for each row execute function catalog_owner_fixed();

create function catalog_menu_section_item_same_merchant() returns trigger language plpgsql as $$
begin
    if (select merchant_id from catalog_item where id = new.item_id)
        is distinct from (select m.merchant_id from catalog_menu_section s join catalog_menu m on m.id = s.menu_id
                          where s.id = new.section_id) then
        raise exception 'menu and item belong to different merchants';
    end if;
    return new;
end $$;
create trigger catalog_menu_section_item_same_merchant before insert or update on catalog_menu_section_item
    for each row execute function catalog_menu_section_item_same_merchant();

create function menu_section_item_same_location() returns trigger language plpgsql as $$
begin
    if (select location_id from menu_item where id = new.menu_item_id)
        is distinct from (select m.location_id from menu_section s join menu m on m.id = s.menu_id where s.id = new.section_id) then
        raise exception 'menu and item are at different locations';
    end if;
    return new;
end $$;
create trigger menu_section_item_same_location before insert or update on menu_section_item
    for each row execute function menu_section_item_same_location();

-- Publications now also map catalog menus to store menus.
alter table catalog_publication drop constraint catalog_publication_catalog_kind_check;
alter table catalog_publication add constraint catalog_publication_catalog_kind_check
    check (catalog_kind in ('ITEM', 'GROUP', 'OPTION', 'MENU'));

create or replace function catalog_publication_same_merchant() returns trigger language plpgsql as $$
declare
    loc_merchant uuid := (select merchant_id from location where id = new.location_id);
    catalog_merchant uuid;
    store_location uuid;
begin
    if new.catalog_kind = 'ITEM' then
        catalog_merchant := (select merchant_id from catalog_item where id = new.catalog_id);
        store_location := (select location_id from menu_item where id = new.store_row_id);
    elsif new.catalog_kind = 'GROUP' then
        catalog_merchant := (select merchant_id from catalog_modifier_group where id = new.catalog_id);
        store_location := (select location_id from modifier_group where id = new.store_row_id);
    elsif new.catalog_kind = 'OPTION' then
        catalog_merchant := (select g.merchant_id from catalog_modifier_option o
                             join catalog_modifier_group g on g.id = o.group_id where o.id = new.catalog_id);
        store_location := (select g.location_id from modifier_option o
                           join modifier_group g on g.id = o.modifier_group_id where o.id = new.store_row_id);
    elsif new.catalog_kind = 'MENU' then
        catalog_merchant := (select merchant_id from catalog_menu where id = new.catalog_id);
        store_location := (select location_id from menu where id = new.store_row_id);
    end if;
    if catalog_merchant is null or catalog_merchant is distinct from loc_merchant
        or store_location is distinct from new.location_id then
        raise exception 'publication crosses merchants or locations';
    end if;
    return new;
end $$;

-- Menu changes bump the merchant's catalog_version too, so a publish from a stale preview is refused.
create or replace function bump_catalog_version() returns trigger language plpgsql as $$
declare
    r record;
    m uuid;
begin
    if tg_op = 'DELETE' then
        r := old;
    else
        r := new;
    end if;
    if tg_table_name in ('catalog_item', 'catalog_modifier_group', 'price_level', 'location', 'location_group',
                         'catalog_menu') then
        m := r.merchant_id;
    elsif tg_table_name in ('catalog_price_override', 'catalog_price_level_price', 'catalog_item_modifier_group') then
        m := (select merchant_id from catalog_item where id = r.item_id);
    elsif tg_table_name = 'catalog_modifier_option' then
        m := (select merchant_id from catalog_modifier_group where id = r.group_id);
    elsif tg_table_name = 'catalog_option_price_override' then
        m := (select g.merchant_id from catalog_modifier_option o join catalog_modifier_group g on g.id = o.group_id
              where o.id = r.option_id);
    elsif tg_table_name = 'location_group_member' then
        m := (select merchant_id from location_group where id = r.group_id);
    elsif tg_table_name in ('catalog_menu_section', 'catalog_menu_hours', 'catalog_menu_channel') then
        m := (select merchant_id from catalog_menu where id = r.menu_id);
    elsif tg_table_name = 'catalog_menu_section_item' then
        m := (select cm.merchant_id from catalog_menu_section s join catalog_menu cm on cm.id = s.menu_id
              where s.id = r.section_id);
    end if;
    if m is not null then
        update merchant set catalog_version = catalog_version + 1 where id = m;
    end if;
    return null;
end $$;

create trigger catalog_menu_bump after insert or update or delete on catalog_menu
    for each row execute function bump_catalog_version();
create trigger catalog_menu_section_bump after insert or update or delete on catalog_menu_section
    for each row execute function bump_catalog_version();
create trigger catalog_menu_section_item_bump after insert or update or delete on catalog_menu_section_item
    for each row execute function bump_catalog_version();
create trigger catalog_menu_hours_bump after insert or update or delete on catalog_menu_hours
    for each row execute function bump_catalog_version();
create trigger catalog_menu_channel_bump after insert or update or delete on catalog_menu_channel
    for each row execute function bump_catalog_version();
