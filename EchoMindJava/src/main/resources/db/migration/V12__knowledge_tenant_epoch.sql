create table knowledge_tenant_epoch (
    tenant_id varchar(64) not null,
    epoch bigint not null default 0,
    updated_at timestamp(6) not null default current_timestamp(6)
        on update current_timestamp(6),
    primary key (tenant_id),
    constraint chk_knowledge_tenant_epoch_nonnegative check (epoch >= 0)
);
