-- K11 (docs/plans/kds-ops.md §10.9): kitchen settings set in the back office, under admin auth.

-- K11a: an item's whole prep time, set on the catalog and copied to each store's menu_item.prep_s (K8) by publish.
-- Null means "start now".
alter table catalog_item add column prep_s int check (prep_s between 0 and 7200);

-- K11b: capacity edits use If-Match like the rest of the admin API.
alter table kitchen_capacity add column version bigint not null default 0;

-- K11c: kitchen printers on the store's LAN. The hub prints to them (K7b); the cloud never connects to them.
-- The host is a literal private address, checked by the API.
create table kitchen_printer (
    id           uuid primary key,
    location_id  uuid not null references location (id),
    station_id   uuid references kds_station (id),
    name         text not null check (length(name) between 1 and 60),
    host         text not null check (length(host) between 1 and 45),
    port         int  not null default 9100 check (port between 1 and 65535),
    width        int  not null default 42 check (width in (32, 42, 48)),
    mode         text not null check (mode in ('ALWAYS', 'FALLBACK', 'OFF')),
    version      bigint not null default 0
);
-- One name per store, ignoring case, so cooks and the POS banner can tell printers apart. The API caps a store at 20.
create unique index kitchen_printer_name on kitchen_printer (location_id, lower(name));
