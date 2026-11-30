-- K9 (docs/plans/kds-ops.md): what the kitchen can turn out per 15 minutes, and its base quote for new orders.
-- No row, or a null capacity, means no limit: every order is accepted at the base quote (15 minutes by default).
create table kitchen_capacity (
    location_id     uuid primary key references location (id),
    items_per_15m   int check (items_per_15m > 0),
    orders_per_15m  int check (orders_per_15m > 0),
    base_quote_min  int not null default 15 check (base_quote_min between 1 and 240)
);
