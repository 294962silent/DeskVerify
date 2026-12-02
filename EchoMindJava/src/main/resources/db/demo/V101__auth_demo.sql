-- Demo password for every account: Demo123!
update app_user
set email = 'customer@acme.test',
    password_hash = '$2a$10$wcgt0.0ST2ZtlNE4Dtbnm.bvk/caiaQ56xwZ.BorZ6EZpKqIvQFKu'
where id = 'demo-acme-user';

update app_user
set email = 'customer@globex.test',
    password_hash = '$2a$10$wcgt0.0ST2ZtlNE4Dtbnm.bvk/caiaQ56xwZ.BorZ6EZpKqIvQFKu'
where id = 'demo-globex-user';

update app_user
set email = 'customer@initech.test',
    password_hash = '$2a$10$wcgt0.0ST2ZtlNE4Dtbnm.bvk/caiaQ56xwZ.BorZ6EZpKqIvQFKu'
where id = 'demo-initech-user';

insert into app_user(id, display_name, email, password_hash, status, created_at) values
    ('demo-acme-agent', 'Acme Support Agent', 'agent@acme.test',
        '$2a$10$wcgt0.0ST2ZtlNE4Dtbnm.bvk/caiaQ56xwZ.BorZ6EZpKqIvQFKu', 'ACTIVE', '2025-01-01 00:00:00'),
    ('demo-acme-admin', 'Acme Tenant Admin', 'admin@acme.test',
        '$2a$10$wcgt0.0ST2ZtlNE4Dtbnm.bvk/caiaQ56xwZ.BorZ6EZpKqIvQFKu', 'ACTIVE', '2025-01-01 00:00:00');

insert into tenant_membership(tenant_id, user_id, status, created_at) values
    ('acme', 'demo-acme-agent', 'ACTIVE', '2025-01-01 00:00:00'),
    ('acme', 'demo-acme-admin', 'ACTIVE', '2025-01-01 00:00:00');

insert into role_binding(tenant_id, user_id, role_name) values
    ('acme', 'demo-acme-agent', 'SUPPORT_AGENT'),
    ('acme', 'demo-acme-admin', 'TENANT_ADMIN');
