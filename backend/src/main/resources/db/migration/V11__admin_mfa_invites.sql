-- Slice B1b/B1c: TOTP second factor for every back-office user, recovery codes, pending sessions and one-time
-- setup links. TOTP secrets are stored sealed (AES-256-GCM, key from squaretoast.mfa.key, id in *_key_id).

alter table app_user
    add column mfa_secret_enc   bytea,
    add column mfa_key_id       text,
    add column mfa_enabled_at   timestamptz,
    -- The last 30 s step a code was accepted for; a code for that step or an older one is refused (no replay).
    add column mfa_last_step    bigint,
    -- Re-enroll: the new secret, waiting for its first code.
    add column mfa_pending_enc  bytea,
    add constraint app_user_mfa_whole check (
        (mfa_secret_enc is null) = (mfa_enabled_at is null)
        and (mfa_secret_enc is null and mfa_pending_enc is null) = (mfa_key_id is null));

-- Which proof failed. Code failures get their own account-wide cap that a good login does not clear.
alter table admin_login_attempt
    add column factor text not null default 'password' check (factor in ('password', 'code'));
create index admin_login_attempt_code on admin_login_attempt (email_lower, at) where factor = 'code' and not ok;

create table mfa_recovery_code (
    user_id    uuid not null references app_user (id),
    code_hash  bytea not null check (length(code_hash) = 32),
    used_at    timestamptz,
    primary key (user_id, code_hash)
);

-- A pending session has passed the password only: it lives 5 minutes and reaches nothing but the code route.
alter table admin_session
    add column pending       boolean not null default false,
    add column mfa_failures  int not null default 0 check (mfa_failures between 0 and 5);

create table admin_invite (
    token_hash   bytea primary key check (length(token_hash) = 32),
    kind         text not null check (kind in ('OWNER', 'ENROLL')),
    merchant_id  uuid not null references merchant (id),
    email        text not null check (length(email) <= 254),
    user_id      uuid references app_user (id),
    secret_enc   bytea,
    key_id       text,
    failures     int not null default 0 check (failures between 0 and 5),
    created_by   uuid references app_user (id),
    created_at   timestamptz not null default now(),
    expires_at   timestamptz not null,
    used_at      timestamptz,
    check ((kind = 'ENROLL') = (user_id is not null)),
    check ((secret_enc is null) = (key_id is null))
);
create index admin_invite_user on admin_invite (user_id);

create function admin_invite_same_merchant() returns trigger language plpgsql as $fn$
begin
    if new.user_id is not null
       and not exists (select 1 from app_user where id = new.user_id and merchant_id = new.merchant_id) then
        raise exception 'invite user is from another merchant';
    end if;
    return new;
end $fn$;
create trigger admin_invite_same_merchant before insert or update on admin_invite
    for each row execute function admin_invite_same_merchant();
