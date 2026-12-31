-- C11 장치 레지스트리·섀도 (구현 사양서 B09, 아키텍처 §7.7 O-09). 스키마 c11.
-- edge·enroll_token·cert·cert_event 는 사이트 콘솔 간이 레지스트리(l35-dmz/spec04-site-stack/console V1·V2)와 같은 열이다.
-- 지금(O-09 결정 전)은 사이트 콘솔이 1차 레지스트리이고, 이 테이블은 C20 의 Registry 구현을 바꿀 때 옮겨 올 자리다.
create table edge (
  edge_node_id  varchar(32) primary key,
  group_id      varchar(32) not null,              -- 사이트 코드
  ring          varchar(16) not null,
  org           varchar(128),
  description   text,
  status        varchar(16) not null default 'REGISTERED',   -- REGISTERED | ENROLLED | DISABLED
  registered_at bigint not null,
  registered_by varchar(64)
);
create table enroll_token (
  id           bigserial primary key,
  edge_node_id varchar(32) not null references edge(edge_node_id) on delete cascade,
  token_hash   char(64) not null unique,           -- SHA-256 hex. 원문은 저장하지 않는다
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
  issued_via    varchar(16),                        -- enroll | reenroll
  revoked_at    bigint,
  revoke_reason text,
  replaced_by   varchar(64),
  replaced_at   bigint
);
create index cert_edge on cert(edge_node_id);
create table cert_event (
  id              bigserial primary key,
  ts              bigint not null,
  edge_node_id    varchar(64),
  action          varchar(16) not null,
  result          varchar(16) not null,
  http_status     int,
  reason          text,
  serial          varchar(64),
  not_after       bigint,
  remote_addr     varchar(64),
  token_id        bigint,
  key_fp          varchar(64),
  replaced_serial varchar(64)
);
-- 섀도 (엣지별). desired 는 C11 이 쓰고 iiot.device.shadow.desired.{site} 로 낸다 (아웃박스: desired_published_at).
create table shadow (
  edge_node_id         varchar(32) primary key,
  site                 varchar(32) not null,
  desired              text,                          -- JSON {version, ts, scanIntervalMs, logLevel}
  desired_version      bigint not null default 0,
  desired_at           bigint,
  desired_by           varchar(64),
  desired_published_at bigint,
  reported             text,                          -- JSON {version, ts, applied, rejected, agentVersion}
  reported_version     bigint,
  reported_at          bigint
);
create table audit (
  id     bigserial primary key,
  ts     bigint not null,
  actor  varchar(64),
  action varchar(64) not null,
  target varchar(256),
  detail text
);
