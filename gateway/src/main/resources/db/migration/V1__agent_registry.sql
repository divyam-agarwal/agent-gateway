-- Agent registry (M2). One row per (tenant, OAuth client id); the same client id in two tenants is two
-- agents. Rows are never deleted: revocation is a status change, so history stays for the audit trail.
create table agent (
    tenant_id    varchar(32)  not null,
    client_id    varchar(255) not null,
    display_name varchar(200) not null,
    owner_sub    varchar(255) not null,
    status       varchar(16)  not null check (status in ('ACTIVE', 'REVOKED')),
    created_at   timestamptz  not null,
    updated_at   timestamptz  not null,
    updated_by   varchar(255) not null,
    primary key (tenant_id, client_id)
);
