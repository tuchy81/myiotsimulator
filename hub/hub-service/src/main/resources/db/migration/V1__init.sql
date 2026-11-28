-- C11 레지스트리
create table site (
    site_code             varchar(32) primary key,
    name                  text,
    broker_endpoint       text        not null,
    status                varchar(16) not null default 'ACTIVE',
    topics_provisioned_at timestamptz,
    created_at            timestamptz not null default now()
);

create table edge_node (
    edge_node_id   varchar(32) primary key,
    site_code      varchar(32) not null references site (site_code),
    description    text,
    status         varchar(16) not null default 'REGISTERED',
    cert_serial    text,
    cert_not_after timestamptz,
    created_at     timestamptz not null default now()
);

create table device (
    edge_node_id varchar(32) not null references edge_node (edge_node_id),
    device_id    varchar(32) not null,
    protocol     text,
    description  text,
    status       varchar(16) not null default 'DISCOVERED',
    first_seen   timestamptz,
    last_birth   timestamptz,
    primary key (edge_node_id, device_id)
);

create table issued_cert (
    serial     text primary key,
    subject_cn text        not null,
    san_uri    text,
    kind       varchar(16) not null,
    site_code  varchar(32),
    not_before timestamptz not null,
    not_after  timestamptz not null,
    revoked_at timestamptz,
    issued_by  text
);

-- C09: BIRTH 메트릭 정의 (alias → name). device_id ''는 노드(NBIRTH)
create table device_birth (
    site_code    varchar(32) not null,
    edge_node_id varchar(32) not null,
    device_id    varchar(32) not null,
    metrics      jsonb       not null,
    birth_ts     bigint,
    updated_at   timestamptz not null default now(),
    primary key (site_code, edge_node_id, device_id)
);

-- C13-lite
create sequence asset_seq start 733;

create table asset (
    asset_id     varchar(16) primary key,
    display_name text        not null,
    site         text,
    area         text,
    line         text,
    slug         text,
    created_at   timestamptz not null default now()
);

create table std_metric (
    metric_id varchar(64) primary key,
    uns_name  text,
    data_type varchar(16) not null default 'float',
    unit      text,
    kind      varchar(8)  not null default 'state'
);

create table metric_binding (
    id            bigserial primary key,
    edge_node_id  varchar(32)      not null,
    device_id     varchar(32)      not null,
    source_metric text             not null,
    asset_id      varchar(16)      not null references asset (asset_id),
    metric_id     varchar(64)      not null references std_metric (metric_id),
    value_scale   double precision not null default 1,
    value_offset  double precision not null default 0,
    valid_from    timestamptz      not null,
    valid_to      timestamptz,
    created_at    timestamptz      not null default now()
);
create index metric_binding_device_key on metric_binding (edge_node_id, device_id, source_metric);
create index metric_binding_asset_key on metric_binding (asset_id, metric_id);

-- C10
create table write_policy (
    asset_id  varchar(16) not null references asset (asset_id),
    metric_id varchar(64) not null references std_metric (metric_id),
    min_value double precision,
    max_value double precision,
    enabled   boolean     not null default true,
    primary key (asset_id, metric_id)
);

create table kill_switch (
    scope      varchar(40) primary key, -- GLOBAL 또는 사이트 코드
    enabled    boolean     not null,
    updated_by text,
    updated_at timestamptz not null default now()
);

create table command (
    command_id   uuid primary key,
    site         varchar(32),
    edge_node_id varchar(32),
    device_id    varchar(32),
    tag          text,
    asset_id     varchar(16),
    metric_id    varchar(64),
    action       varchar(16) not null,
    value_json   text,
    ttl_sec      int         not null,
    status       varchar(16) not null,
    reason_code  varchar(32),
    reason       text,
    requested_by text        not null,
    jws          text,
    created_at   timestamptz not null default now(),
    sent_at      timestamptz,
    updated_at   timestamptz not null default now()
);
create index command_created on command (created_at desc);

create table command_stage (
    id             bigserial primary key,
    command_id     uuid        not null references command (command_id),
    stage          varchar(16) not null,
    reason_code    varchar(32),
    readback_value text,
    edge_ts        bigint,
    plc_ts         bigint,
    received_at    timestamptz not null default now(),
    unique (command_id, stage)
);

-- 위험 동작 감사 (콘솔)
create table audit_log (
    id     bigserial primary key,
    ts     timestamptz not null default now(),
    actor  text        not null,
    action text        not null,
    target text,
    detail text
);
