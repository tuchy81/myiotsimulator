-- C14 시계열 테이블 (구현 사양서 B09, 아키텍처 §5.1 T5a). 스키마 c14.
-- 제품 미정(O-10·I-09): 지금은 PostgreSQL 일반 테이블. hub.c14.timescale=true 이고 확장이 있으면 기동 때 hypertable 로 바꾼다.
-- 멱등 키 = (asset_id, metric_id, ts_ms) (B02 "P5·허브 변경"). 같은 구간을 다시 적재해도 행이 늘지 않는다.
create table std_value (
  asset_id      varchar(64) not null,
  metric_id     varchar(64) not null,
  ts_ms         bigint not null,
  value_d       double precision,
  value_i       bigint,
  value_b       boolean,
  value_s       varchar(4096),
  quality       varchar(16) not null,
  unit          varchar(32),
  is_historical boolean not null,
  site          varchar(32),
  edge_node_id  varchar(32),
  device_id     varchar(32),
  source_metric varchar(256),
  ingested_at   bigint not null,
  primary key (asset_id, metric_id, ts_ms)
);
create index std_value_ts on std_value (ts_ms);
