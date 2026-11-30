-- 사이트 콘솔 DB (스펙 04 §8.1 저장: 등록 정보, 토큰, 인증서 이력, 감사 기록). 시각은 epoch ms.
-- C20(est-proxy)이 edge·enroll_token·cert·cert_event를 직접 읽고 쓴다.
create table edge (
  edge_node_id      varchar(32) primary key,
  group_id          varchar(32) not null,
  ring              varchar(16) not null,
  org               varchar(128),
  description       text,
  status            varchar(16) not null default 'REGISTERED',   -- REGISTERED | ENROLLED | DISABLED
  registered_at     bigint not null,
  registered_by     varchar(64),
  config_yaml       text,
  config_valid      boolean,
  config_errors     text,
  config_updated_at bigint,
  config_updated_by varchar(64),
  published_digest  varchar(80),
  published_at      bigint
);
create table enroll_token (
  id           bigserial primary key,
  edge_node_id varchar(32) not null references edge(edge_node_id) on delete cascade,
  token_hash   char(64) not null unique,          -- SHA-256 hex. 원문은 저장하지 않는다
  created_at   bigint not null,
  created_by   varchar(64),
  expires_at   bigint not null,
  used_at      bigint,
  revoked_at   bigint
);
create table cert (
  serial        varchar(64) primary key,
  edge_node_id  varchar(32) not null,
  subject       varchar(256),
  not_before    bigint not null,
  not_after     bigint not null,
  issued_via    varchar(16),                       -- enroll | reenroll
  revoked_at    bigint,
  revoke_reason text
);
create index cert_edge on cert(edge_node_id);
create table cert_event (
  id           bigserial primary key,
  ts           bigint not null,
  edge_node_id varchar(64),
  action       varchar(16) not null,               -- enroll | reenroll | revoke
  result       varchar(16) not null,               -- OK | DENIED | ERROR
  http_status  int,
  reason       text,
  serial       varchar(64),
  not_after    bigint,
  remote_addr  varchar(64)
);
create table config_publish (
  id            bigserial primary key,
  edge_node_id  varchar(32) not null,
  digest        varchar(80) not null,
  reference     varchar(256) not null,
  signature_tag varchar(128),
  published_at  bigint not null,
  published_by  varchar(64)
);
create table audit (
  id     bigserial primary key,
  ts     bigint not null,
  actor  varchar(64),
  role   varchar(16),
  action varchar(128) not null,
  target varchar(256),
  detail text,
  result varchar(8) not null                        -- OK | FAIL
);
create index audit_ts on audit(ts desc);
create table alert (
  id        bigserial primary key,
  ts        bigint not null,
  last_ts   bigint not null,
  severity  varchar(8) not null,                    -- INFO | WARN | CRIT
  kind      varchar(32) not null,
  source    varchar(128),
  message   text,
  count     int not null default 1,
  acked_by  varchar(64),
  acked_at  bigint
);
create table wizard_step (
  step    varchar(16) primary key,
  status  varchar(8) not null,
  detail  text,
  checks  text,
  ran_at  bigint,
  ran_by  varchar(64)
);
create table ext_source (
  name         varchar(24) primary key,
  username     varchar(32) not null unique,
  virtual_edge varchar(32) not null unique,
  device_id    varchar(32) not null,
  enabled      boolean not null default true,
  mapping      text not null,
  created_at   bigint not null,
  created_by   varchar(64)
);
create table setting (
  k varchar(64) primary key,
  v text
);
