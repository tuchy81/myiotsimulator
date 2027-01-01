-- 등록 코드 (짧은 임시 번호): 콘솔이 발급하고, 엣지가 C20(est-proxy)에 내면 등록 꾸러미로 바꿔 준다.
-- 코드 원문과 토큰 원문은 저장하지 않는다: code_hash 는 정규화한 코드(대문자, 영숫자만)의 SHA-256 hex,
-- pack_json 은 토큰이 빠진 꾸러미(주소·RA CA 지문·hosts)다. 토큰은 C20 이 교환할 때 새로 만든다.
create table enroll_code (
  id               bigserial primary key,
  edge_node_id     varchar(32) not null references edge(edge_node_id) on delete cascade,
  code_hash        char(64) not null unique,
  pack_json        text not null,
  created_at       bigint not null,
  created_by       varchar(64),
  expires_at       bigint not null,
  used_at          bigint,                 -- 이 엣지에 인증서가 발급된 시각 (등록 완료)
  revoked_at       bigint,
  redeem_count     int not null default 0, -- 꾸러미로 바꿔 간 횟수 (상한 5)
  last_redeem_at   bigint,
  last_redeem_addr varchar(64)
);
create index enroll_code_edge on enroll_code(edge_node_id);
