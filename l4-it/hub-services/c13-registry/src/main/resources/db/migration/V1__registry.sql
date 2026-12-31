-- C13 자산·태그 레지스트리 (구현 사양서 B09, 아키텍처 §4.1·§8.5). 스키마 c13.
-- asset_node: 5단 (1 기업, 2 사이트, 3 구역, 4 라인, 5 자산). 5단의 id 는 자산 ID (AST-6자리).
create table asset_node (
  id         varchar(64) primary key,
  parent_id  varchar(64) references asset_node(id),
  level      smallint not null check (level between 1 and 5),
  name       varchar(128) not null,
  segment    varchar(64) not null,                -- UNS 경로 조각 (소문자·숫자·-)
  updated_at bigint not null,
  updated_by varchar(64)
);
create unique index asset_node_segment on asset_node (coalesce(parent_id, ''), segment);

create table std_metric (
  metric_id   varchar(64) primary key,             -- 예: WELD_CURRENT
  name        varchar(128) not null,
  unit        varchar(32),                         -- 표준 단위
  data_type   varchar(16) not null,                -- Double | Int64 | Boolean | String
  segment     varchar(64) not null,                -- UNS 경로 끝 조각 (예: current)
  description text,
  updated_at  bigint not null,
  updated_by  varchar(64)
);

-- 장비 키 → 자산 키. 유효기간 [valid_from, valid_to) (밀리초, valid_to 없음 = 지금까지). C09 는 레코드 ts 시점의 행을 쓴다.
create table metric_binding (
  id            bigserial primary key,
  site          varchar(32) not null,
  edge_node_id  varchar(32) not null,
  device_id     varchar(32) not null,
  source_metric varchar(256) not null,
  asset_id      varchar(64) not null references asset_node(id),
  metric_id     varchar(64) not null references std_metric(metric_id),
  unit          varchar(32),                       -- 비우면 std_metric.unit
  valid_from    bigint not null default 0,
  valid_to      bigint,
  updated_at    bigint not null,
  updated_by    varchar(64),
  check (valid_to is null or valid_to > valid_from)
);
create index metric_binding_source on metric_binding (site, edge_node_id, device_id, source_metric);
create index metric_binding_asset on metric_binding (asset_id, metric_id);

create table uns_policy (
  metric_id     varchar(64) primary key references std_metric(metric_id),
  kind          varchar(16) not null,              -- STATE (retain) | EVENT
  retain        boolean not null,
  republish_sec int,                               -- 상태형 10분 재발행 (아키텍처 §8.5)
  expire_sec    int,                               -- 30분 만료
  updated_at    bigint not null,
  updated_by    varchar(64)
);

create table aas_binding (
  asset_id          varchar(64) not null references asset_node(id),
  metric_id         varchar(64) not null references std_metric(metric_id),
  shell_id          varchar(256) not null,         -- urn:hhi:aas:{assetId}
  submodel_id_short varchar(64) not null,          -- OperationalData
  id_short          varchar(64) not null,          -- WeldingCurrent
  semantic_id       varchar(256),
  updated_at        bigint not null,
  updated_by        varchar(64),
  primary key (asset_id, metric_id)
);

-- 변경 기록 = iiot.registry.change 아웃박스. 같은 트랜잭션에서 쓰고, 발행기가 published_at 을 채운다.
create table change_log (
  id           bigserial primary key,
  ts           bigint not null,
  tbl          varchar(32) not null,
  op           varchar(8) not null,                -- UPSERT | DELETE
  pk           varchar(256) not null,
  actor        varchar(64),
  data         text not null,                      -- JSON
  published_at bigint
);
create index change_log_unpublished on change_log (id) where published_at is null;
