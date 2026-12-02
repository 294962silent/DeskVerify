create table conversation (
    tenant_id varchar(64) not null,
    conversation_id varchar(128) not null,
    user_id varchar(128) not null,
    title varchar(120) not null,
    status varchar(32) not null,
    message_count int not null default 0,
    last_message_at timestamp(6) not null,
    created_at timestamp(6) not null default current_timestamp(6),
    updated_at timestamp(6) not null default current_timestamp(6) on update current_timestamp(6),
    deleted_at timestamp(6) null,
    primary key (tenant_id, conversation_id),
    constraint fk_conversation_membership foreign key (tenant_id, user_id)
        references tenant_membership(tenant_id, user_id)
);

create index idx_conversation_user_recent
    on conversation(tenant_id, user_id, deleted_at, last_message_at, conversation_id);

create table conversation_message (
    tenant_id varchar(64) not null,
    conversation_id varchar(128) not null,
    message_id varchar(64) not null,
    user_id varchar(128) not null,
    role varchar(16) not null,
    status varchar(16) not null,
    content mediumtext not null,
    request_id varchar(64) null,
    intent varchar(64) null,
    agent_type varchar(64) null,
    citations_json json null,
    created_at timestamp(6) not null default current_timestamp(6),
    primary key (tenant_id, conversation_id, message_id),
    constraint fk_message_conversation foreign key (tenant_id, conversation_id)
        references conversation(tenant_id, conversation_id)
);

create index idx_message_timeline
    on conversation_message(tenant_id, conversation_id, created_at, message_id);
