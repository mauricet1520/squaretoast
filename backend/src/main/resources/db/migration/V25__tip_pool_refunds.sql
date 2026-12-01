-- Slice B11c: a tip refunded after its pool closed is recorded once, in the day's next adjustment pool. Shares already
-- paid are never taken back.
create table tip_pool_refund (
    pool_id     uuid   not null references tip_pool (id),
    payment_id  uuid   not null unique references payment (id),
    tip_cents   bigint not null check (tip_cents >= 0),
    primary key (pool_id, payment_id)
);

alter table tip_pool add column refunded_cents bigint not null default 0 check (refunded_cents >= 0);

create trigger tip_pool_refund_frozen before insert or update or delete on tip_pool_refund
    for each row execute function enforce_tip_pool_payment_frozen();
create trigger tip_pool_refund_no_truncate before truncate on tip_pool_refund
    for each statement execute function enforce_tip_pool_payment_frozen();
