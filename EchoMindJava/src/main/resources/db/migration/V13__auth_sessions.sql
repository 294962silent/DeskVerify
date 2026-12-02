alter table app_user
    add column email varchar(255) null after display_name,
    add column password_hash varchar(100) null after email;

create unique index uk_app_user_email on app_user(email);

create table refresh_token (
    id varchar(64) primary key,
    tenant_id varchar(64) not null,
    user_id varchar(128) not null,
    token_hash char(64) not null,
    issued_at timestamp(6) not null,
    expires_at timestamp(6) not null,
    revoked_at timestamp(6) null,
    replaced_by varchar(64) null,
    constraint fk_refresh_token_membership foreign key (tenant_id, user_id)
        references tenant_membership(tenant_id, user_id)
);

create unique index uk_refresh_token_hash on refresh_token(token_hash);
create index idx_refresh_token_user on refresh_token(tenant_id, user_id, expires_at);
create index idx_refresh_token_expiry on refresh_token(expires_at);
