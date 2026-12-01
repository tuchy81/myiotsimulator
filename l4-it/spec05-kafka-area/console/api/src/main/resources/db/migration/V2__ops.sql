-- 스펙 05 v1.1: 운영 보강 (§5.1 어긋남 검사, §5.2 관리자 계정 사용 기록, §6.3 사이트 폐기, §6.4 경보, §6.6 운영 조작)
alter table audit_log add column reason text;                 -- 사유 (운영 조작은 필수)

-- 브리지 인증서 (콘솔은 발급하지 않는다. 만료일을 보려고 등록만 받는다)
alter table site add column bridge_cert_pem text;
alter table site add column bridge_cert_subject text;
alter table site add column bridge_cert_not_after timestamptz;
alter table site add column bridge_cert_registered_by text;
alter table site add column bridge_cert_registered_at timestamptz;

-- 콘솔이 관리자(슈퍼유저) 인증서를 꺼내 쓴 구간 (§5.2: 사용자, 시각, 사유). 감사 기록에도 같은 내용이 남는다
create table admin_session (
    id         bigserial primary key,
    actor      text not null,
    role       text,
    operation  varchar(64) not null,
    target     text,
    reason     text,
    started_at timestamptz not null,
    ended_at   timestamptz,
    result     varchar(16)
);
create index admin_session_time on admin_session (started_at, ended_at);

-- 콘솔 밖에서 관리자 계정이 쓰인 흔적 (브로커 authorizer 감사 로그에서 찾은 것. 분·호스트·요청 단위로 묶는다)
create table admin_use_event (
    id        bigserial primary key,
    minute    timestamptz not null,
    host      text not null,
    request   text not null,
    hits      integer not null default 1,
    first_at  timestamptz not null,
    last_at   timestamptz not null,
    sample    text,
    unique (minute, host, request)
);
create index admin_use_event_last on admin_use_event (last_at desc);

-- 토픽 크기 표본 (K3 의 7일 추세, 토픽 크기 급증 경보)
create table topic_size_sample (
    topic      text not null,
    ts         timestamptz not null,
    size_bytes bigint not null,
    end_offset bigint not null
);
create index topic_size_sample_idx on topic_size_sample (topic, ts);

-- 사람이 해야 하는 후속 조치 (예: 사이트 폐기 뒤 사내 PKI 에 브리지 인증서 폐기 요청)
create table followup (
    id         bigserial primary key,
    kind       varchar(32) not null,
    target     text not null,
    note       text,
    created_at timestamptz not null default now(),
    created_by text,
    done_at    timestamptz,
    done_by    text
);
