-- Kafka 콘솔 저장소 (스펙 05 §6.1): 사이트, 적용 이력, 감사 기록, 경보
create table site (
    site_code         varchar(32) primary key,
    status            varchar(16) not null,          -- ACTIVE | STOPPED
    created_at        timestamptz not null default now(),
    created_by        text,
    stopped_at        timestamptz,
    first_received_at timestamptz,                   -- iiot.raw.{site} 첫 레코드 확인 시각
    last_received_at  timestamptz,                   -- iiot.raw.{site} 의 가장 최근 레코드 시각
    raw_records       bigint not null default 0
);

create table apply_history (
    id      bigserial primary key,
    ts      timestamptz not null default now(),
    actor   text not null,
    kind    varchar(32) not null,                    -- TOPICS | ACLS | PARTITIONS | SITE | INSTALL
    summary text,
    detail  text
);

create table audit_log (
    id      bigserial primary key,
    ts      timestamptz not null default now(),
    actor   text not null,
    role    text,
    action  varchar(64) not null,
    target  text,
    result  varchar(16) not null default 'OK',       -- OK | FAILED | DENIED
    detail  text
);
create index audit_log_ts on audit_log (ts desc);

create table alert (
    id          bigserial primary key,
    rule        varchar(48) not null,
    target      text not null,
    severity    varchar(8) not null,                 -- WARN | CRIT
    message     text,
    state       varchar(12) not null,                -- FIRING | RESOLVED
    first_at    timestamptz not null default now(),
    last_at     timestamptz not null default now(),
    resolved_at timestamptz,
    acked_by    text,
    acked_at    timestamptz
);
create unique index alert_firing on alert (rule, target) where state = 'FIRING';
