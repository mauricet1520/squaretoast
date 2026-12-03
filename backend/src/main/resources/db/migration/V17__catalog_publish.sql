-- Slice B7: publishing copies the catalog (B5/B6) into each store's own menu rows (V1), which the POS, KDS and QR
-- read. catalog_publication remembers which store row each catalog row became, so a republish updates in place.

alter table merchant add column catalog_version bigint not null default 0;
alter table location add column menu_version bigint not null default 0;

create table catalog_publication (
    catalog_kind  text not null check (catalog_kind in ('ITEM', 'GROUP', 'OPTION')),
    catalog_id    uuid not null,
    location_id   uuid not null references location (id),
    store_row_id  uuid not null unique,
    primary key (catalog_kind, catalog_id, location_id)
);

create table publish_run (
    id               uuid primary key,
    merchant_id      uuid not null references merchant (id),
    location_id      uuid not null references location (id),
    catalog_version  bigint not null,
    actor_user_id    uuid not null references app_user (id),
    published_at     timestamptz not null default now(),
    added            int not null check (added >= 0),
    changed          int not null check (changed >= 0),
    deactivated      int not null check (deactivated >= 0)
);
create index publish_run_location on publish_run (location_id, published_at);

-- A publication links a catalog row and a store row of the same merchant, and the store row is at that location.
create function catalog_publication_same_merchant() returns trigger language plpgsql as $$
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
    else
        catalog_merchant := (select g.merchant_id from catalog_modifier_option o
                             join catalog_modifier_group g on g.id = o.group_id where o.id = new.catalog_id);
        store_location := (select g.location_id from modifier_option o
                           join modifier_group g on g.id = o.modifier_group_id where o.id = new.store_row_id);
    end if;
    if catalog_merchant is distinct from loc_merchant or store_location is distinct from new.location_id then
        raise exception 'publication crosses merchants or locations';
    end if;
    return new;
end $$;
create trigger catalog_publication_same_merchant before insert or update on catalog_publication
    for each row execute function catalog_publication_same_merchant();

-- Every change that can alter what a store would get bumps the merchant's catalog_version, so a publish made from
-- a stale preview is refused (412). Done in the database so no write path can forget it.
create function bump_catalog_version() returns trigger language plpgsql as $$
declare
    r record;
    m uuid;
begin
    if tg_op = 'DELETE' then
        r := old;
    else
        r := new;
    end if;
    if tg_table_name in ('catalog_item', 'catalog_modifier_group', 'price_level', 'location', 'location_group') then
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
    end if;
    if m is not null then
        update merchant set catalog_version = catalog_version + 1 where id = m;
    end if;
    return null;
end $$;

create trigger catalog_item_bump after insert or update or delete on catalog_item
    for each row execute function bump_catalog_version();
create trigger catalog_price_override_bump after insert or update or delete on catalog_price_override
    for each row execute function bump_catalog_version();
create trigger catalog_price_level_price_bump after insert or update or delete on catalog_price_level_price
    for each row execute function bump_catalog_version();
create trigger price_level_bump after insert or update or delete on price_level
    for each row execute function bump_catalog_version();
create trigger location_price_level_bump after update of price_level_id, currency on location
    for each row when (old.price_level_id is distinct from new.price_level_id or old.currency is distinct from new.currency)
    execute function bump_catalog_version();
create trigger location_group_bump after insert or update or delete on location_group
    for each row execute function bump_catalog_version();
create trigger location_group_member_bump after insert or update or delete on location_group_member
    for each row execute function bump_catalog_version();
create trigger catalog_modifier_group_bump after insert or update or delete on catalog_modifier_group
    for each row execute function bump_catalog_version();
create trigger catalog_modifier_option_bump after insert or update or delete on catalog_modifier_option
    for each row execute function bump_catalog_version();
create trigger catalog_item_modifier_group_bump after insert or update or delete on catalog_item_modifier_group
    for each row execute function bump_catalog_version();
create trigger catalog_option_price_override_bump after insert or update or delete on catalog_option_price_override
    for each row execute function bump_catalog_version();
