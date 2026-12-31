-- v2.2 (B14 (4)(6), B04 개발 대체): 등록 꾸러미·재발급·폐기 반영·토큰 사용 기록.
-- cert_event: 토큰 사용 기록(토큰 ID, CSR 공개키 지문)과 갱신 때 대체된 인증서. C20(est-proxy)이 쓴다.
alter table cert_event add column token_id bigint;
alter table cert_event add column key_fp varchar(64);              -- CSR 공개키(SubjectPublicKeyInfo DER)의 SHA-256 hex
alter table cert_event add column replaced_serial varchar(64);     -- action=replace: 새 인증서로 대체된 이전 일련번호
-- cert: 갱신으로 대체된 인증서 (폐기와 다르다. 폐기 반영(B04)이 되면 폐기 목록에 넣을 대상)
alter table cert add column replaced_by varchar(64);
alter table cert add column replaced_at bigint;
-- 폐기 반영 (개발 대체, B04): EMQX banned 에 올린 엣지. 새 인증서가 발급되면 콘솔이 풀고 행을 지운다.
create table edge_ban (
  edge_node_id varchar(32) primary key,
  banned_at    bigint not null,
  banned_by    varchar(64),
  reason       text
);
