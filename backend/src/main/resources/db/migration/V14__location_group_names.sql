-- Slice B4: group names are 1-80 chars and unique per merchant among live groups; an archived name can be reused.
-- (V12/V13 belong to the kitchen-operations branch.)
alter table location_group add constraint location_group_name_length check (length(name) between 1 and 80);
create unique index location_group_live_name on location_group (merchant_id, lower(name)) where archived_at is null;
