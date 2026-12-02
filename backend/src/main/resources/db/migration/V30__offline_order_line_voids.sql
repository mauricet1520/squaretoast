-- Slice B13c: a void the POS made offline (before the kitchen send) arrives later with the POS's own id for it. The
-- same id replays the same answer; other content under that id is refused, so a retry never voids twice.
create table offline_order_line_void (
    device_id           uuid  not null references device (id),
    client_id           uuid  not null,
    hash                text  not null check (hash ~ '^[0-9a-f]{64}$'),
    order_line_void_id  uuid  not null unique references order_line_void (id),
    primary key (device_id, client_id)
);
