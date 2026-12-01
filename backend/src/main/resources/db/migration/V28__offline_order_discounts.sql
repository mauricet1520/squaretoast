-- Slice B12c: a discount the POS applied offline arrives later with the POS's own id for it. The same id replays the
-- same answer; other content under that id is refused, so a retry can never apply a discount twice.
create table offline_order_discount (
    device_id          uuid  not null references device (id),
    client_id          uuid  not null,
    hash               text  not null check (hash ~ '^[0-9a-f]{64}$'),
    order_discount_id  uuid  not null unique references order_discount (id),
    primary key (device_id, client_id)
);
