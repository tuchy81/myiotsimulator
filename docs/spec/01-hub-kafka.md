# ① 허브 서비스 · Kafka 개발 스펙

> 메시지 형식과 토픽 규칙은 [04-contracts.md](04-contracts.md)를 따른다.

## 1. Kafka

### 1.1 클러스터 (MVP)

| 항목 | MVP | 목표 (컨셉) |
|---|---|---|
| 구성 | `apache/kafka:3.9.x` 단일 노드, KRaft combined mode | 컨트롤러 3 + 브로커 3 |
| 리스너 | `INTERNAL://kafka:9092` (net: it) | 9093 TLS |
| 기본값 | `auto.create.topics.enable=false` | 동일 |
| 프로듀서 공통 | `acks=all`, `enable.idempotence=true`, `compression.type=lz4` | 동일 |

토픽은 자동 생성하지 않는다. 허브 서비스가 기동 시 공통 토픽을 만들고, 사이트 토픽은 사이트 등록 시 만든다(§2.3 C11).

### 1.2 토픽 목록

`{site}`는 사이트 코드(= Sparkplug group_id, 예: `HHI-D01-P03`).

| 토픽 | 쓰는 쪽 | 읽는 쪽 | key | 파티션(MVP) | 보존 | 비고 |
|---|---|---|---|---|---|---|
| `iiot.raw.{site}` | C07 | C09 | `{E}/{D}` (NBIRTH는 `{E}`) | 6 | 7일 | Sparkplug 원본 바이트 + 헤더 |
| `iiot.device.lifecycle` | C07 | C12 | `{site}/{E}` | 6 | 30일 | NBIRTH·NDEATH·DBIRTH·DDEATH 원본 |
| `iiot.device.health` | C07 | C12 | `{site}/{E}` | 3 | 7일 | NDATA 원본 (`_sys/*`) |
| `iiot.cmd.result` | C07 | C10 | `commandId` | 3 | 30일 | cmd/ack JSON 원본 |
| `iiot.cmd.request.{site}` | C10 | C07 | `{D}` | 3 | 1일 | JWS compact 문자열 |
| `iiot.std.{site}` | C09 | (소비자), 허브 콘솔 | `asset_id` | 6 | 30일 | StdRecord JSON |
| `iiot.dlq.{site}` | C09 | 허브 콘솔 | 원본 key | 3 | 14일 | 원본 + 실패 헤더 |
| `iiot.device.state` | C12 | C10, 허브 콘솔 | `{site}/{E}` 또는 `{site}/{E}/{D}` | 3 | compacted | DeviceState JSON |
| `iiot.cmd.audit` | C10 | (감사) | `commandId` | 3 | 365일 | 감사 이벤트 |
| `iiot.device.shadow.*` | — | — | — | — | — | 2차 (이름만 예약) |

같은 장치의 메시지 순서는 key로 보장한다(같은 key → 같은 파티션).

### 1.3 컨슈머 그룹

| 그룹 ID | 구독 | 처리 보장 |
|---|---|---|
| `hub-c09-ingest` | `iiot\.raw\..*` (패턴) | at-least-once, 처리 후 커밋. StdRecord 중복은 소비자가 `(asset_id, metric_id, ts_ms)`로 제거 |
| `hub-c12-state` | `iiot.device.lifecycle`, `iiot.device.health` | at-least-once |
| `hub-c10-result` | `iiot.cmd.result` | at-least-once, `commandId + stage` 멱등 처리 |
| `hub-admin-*` | 콘솔 브라우저용 | 커밋하지 않는 임시 컨슈머 (assign + seek) |
| `bridge-{site}` | `iiot.cmd.request.{site}` | C07 소유. 02 문서 참조 |

## 2. 허브 서비스 (`hub/hub-service`)

MVP는 **배포 단위 1개**(Spring Boot 앱)에 C09·C10·C11·C12·C13-lite와 Admin API를 패키지로 나눠 둔다. 패키지 간에는 서로의 DB 테이블에 직접 쓰지 않고 서비스 인터페이스로만 호출해, 2차에 앱을 분리할 수 있게 한다.

```
hub-service
├─ ingest     (C09)  raw → std / dlq
├─ command    (C10)  REST → JWS → cmd.request, result 수신, 감사
├─ registry   (C11)  site / edge / device 등록, dev CA 인증서 발급, 토픽 프로비저닝
├─ state      (C12)  lifecycle + health → device.state
├─ asset      (C13-lite) asset / std_metric / metric_binding
└─ admin      콘솔용 API (Kafka 관리, 메시지 브라우저, 대시보드 집계)
```

공통: 포트 8080, DB PostgreSQL(`hub` 스키마, Flyway 마이그레이션), 인증은 §4.

### 2.1 C09 수집 (ingest)

**입력**: `iiot.raw.{site}` 레코드 (Sparkplug B 바이트 + 헤더)
**출력**: `iiot.std.{site}` (StdRecord), 실패 시 `iiot.dlq.{site}`

처리 순서:
1. 헤더 검증: `site`, `edgeNodeId`, `msgType`, `contractVer` 필수. 누락 시 DLQ `E_CONTRACT`.
2. 디코드: contracts의 `SparkplugCodec`로 Payload 디코드. 실패 시 DLQ `E_DECODE`.
3. 메시지 유형별:
   - `DBIRTH`: 메트릭 정의(name, alias, datatype, engUnit)를 `device_birth` 테이블에 upsert (key: site, edge, device). 장치 자동 발견(C11 `device` 미등록이면 `DISCOVERED` 상태로 생성). 값이 들어있는 메트릭은 DDATA와 같은 방식으로 std 발행.
   - `DDATA`: alias → name 변환. `device_birth`에 정의가 없으면 DLQ `E_NO_BIRTH`.
   - `NBIRTH`: 노드 메트릭 정의 저장. std 발행 없음.
4. 메트릭별 매핑: `asset.metric_binding`에서 `(edge_node_id, device_id, source_metric, ts)`로 유효한 바인딩 조회 → `(asset_id, metric_id)`. 없으면 해당 메트릭만 DLQ `E_UNMAPPED` (같은 메시지의 다른 메트릭은 계속 처리).
5. 단위 변환: 바인딩의 `scale`, `offset` 적용 (MVP는 선형 변환만). 결과 단위는 `std_metric.unit`.
6. StdRecord 생성 후 발행. `is_historical`은 Sparkplug 메트릭 플래그를 그대로 옮긴다.

성능 목표(MVP): 단일 인스턴스 5,000 메트릭/s, 바인딩 조회는 메모리 캐시(변경 시 무효화).

DLQ 레코드: 원본 value/key 유지, 헤더에 `dlqReason`, `dlqDetail`, `dlqTs`, `sourceTopic`, `sourcePartition`, `sourceOffset`, (메트릭 단위 실패 시) `sourceMetric` 추가.

**재처리**: 콘솔에서 DLQ 레코드 선택 → `POST /api/admin/dlq/{site}/replay` → 원본을 C09 처리 로직에 다시 넣는다(바인딩을 만든 뒤 재처리하는 용도).

### 2.2 C13-lite 자산 매핑 (asset)

| 테이블 | 주요 컬럼 | 규칙 |
|---|---|---|
| `asset` | `asset_id` PK (`AST-000731`), `display_name`, `site`, `area`, `line`, `slug` | ID 불변, 위치·조직 코드 미포함, 시퀀스로 자동 채번 |
| `std_metric` | `metric_id` PK (`WELD_CURRENT`), `uns_name`, `data_type`, `unit`, `kind`(state/event) | |
| `metric_binding` | `id`, `edge_node_id`, `device_id`, `source_metric`, `asset_id`, `metric_id`, `scale`, `offset`, `valid_from`, `valid_to` | 같은 장비 키에 대해 유효기간이 겹치면 저장 거부. N:1 허용 |

바인딩 교체(엣지 교체 시): 기존 바인딩 `valid_to = now`, 새 바인딩 `valid_from = now`. 과거 데이터(is_historical)는 ts 시점의 바인딩으로 매핑된다.

### 2.3 C11 레지스트리 (registry)

| 테이블 | 주요 컬럼 |
|---|---|
| `site` | `site_code` PK (= group_id), `name`, `broker_endpoint` (`mqtts://mqtt.p03.local:8883`), `topics_provisioned_at`, `status` |
| `edge_node` | `edge_node_id` PK, `site_code` FK, `description`, `status`(REGISTERED/ACTIVE/RETIRED), `cert_serial`, `cert_not_after` |
| `device` | (`edge_node_id`, `device_id`) PK, `protocol`, `description`, `status`(DISCOVERED/REGISTERED/RETIRED), `first_seen`, `last_birth` |
| `issued_cert` | `serial` PK, `subject_cn`, `san_uri`, `kind`(EDGE/BRIDGE/SITE_ADMIN/BROKER_SERVER), `not_before`, `not_after`, `revoked_at` |

식별자 규칙: `site_code`, `edge_node_id`, `device_id` 모두 `^[A-Z0-9-]{1,32}$` (contracts의 `IdRules`).

**사이트 등록 시 동작**
1. `site` 저장
2. Kafka AdminClient로 사이트 토픽 생성: `iiot.raw.{site}`, `iiot.cmd.request.{site}`, `iiot.std.{site}`, `iiot.dlq.{site}` (이미 있으면 설정만 검증)
3. 결과를 `topics_provisioned_at`에 기록. 실패 시 콘솔에서 "토픽 재프로비저닝" 가능

**인증서 발급 (dev CA, `CertificateIssuer`)**
- 허브가 `deploy/pki/out/ca.{crt,key}`를 마운트해 사용 (BouncyCastle)
- 발급 대상과 내용:

| kind | CN | SAN | 용도 |
|---|---|---|---|
| EDGE | `{E}` | `URI:urn:iiot:{G}:{E}` | C03 |
| BRIDGE | `bridge-{G}` | `URI:urn:iiot:{G}:bridge-{G}` | C07 |
| SITE_ADMIN | `site-admin-{G}` | `URI:urn:iiot:{G}:site-admin-{G}` | site-admin 모니터 클라이언트 |
| BROKER_SERVER | `mqtt.{site 소문자}.local` | `DNS:` 브로커 호스트명 | C06 서버 인증서 |

- 발급 전 반드시 C11 등록값과 대조한다(미등록 edge, 다른 site의 group_id는 거부). CSR을 받지 않고 서버에서 키를 생성한다(MVP, TPM 대체). 유효기간 1년.
- 결과는 ZIP 번들로 내려준다: `client.crt`, `client.key`, `ca.crt`, `.env`
- EDGE 번들의 `.env`: `IIOT_BROKER_URL`(= `site.broker_endpoint`), `IIOT_LOCAL_BUS_URL=tcp://local-bus:1883`. **group_id·edge_node_id는 넣지 않는다**(인증서에서 얻음).
- 개인키는 서버에 저장하지 않는다(다운로드 1회).

### 2.4 C12 상태 (state)

입력: `iiot.device.lifecycle`, `iiot.device.health`
출력: `iiot.device.state` (compacted) + 메모리 캐시 (콘솔 조회용)

| 이벤트 | 엣지 상태 | 장치 상태 |
|---|---|---|
| NBIRTH | ONLINE, `bdSeq` 기록 | — |
| NDEATH (bdSeq 일치) | OFFLINE (`reason=NDEATH`) | 소속 장치 전부 OFFLINE |
| NDEATH (bdSeq 불일치) | 무시 (이전 세션의 늦은 Will) | — |
| DBIRTH | — | ONLINE |
| DDEATH | — | OFFLINE |
| health 180초 무수신 | OFFLINE (`reason=HEALTH_TIMEOUT`) | 소속 장치 STALE |
| health `_sys/buffer_bytes` > 0 | ONLINE + `buffering=true` | — |

- 타임아웃 검사는 10초 주기 스케줄러.
- 상태가 바뀔 때만 발행. 기동 시 `iiot.device.state`를 처음부터 읽어 캐시를 복원한 뒤 소비를 시작한다.
- DeviceState에 최근 health 메트릭(cpu, buffer_bytes, buffer_remain_h, uptime 등)을 포함한다.

### 2.5 C10 명령 (command)

**API**

| 메서드 | 경로 | 설명 | 권한 |
|---|---|---|---|
| POST | `/api/commands` | 명령 생성·발행 | OPERATOR |
| GET | `/api/commands?site=&status=&from=&to=` | 목록 | VIEWER |
| GET | `/api/commands/{commandId}` | 상세 + stage 이력 | VIEWER |
| GET/PUT | `/api/commands/kill-switch` | 전역·사이트 킬 스위치 | ADMIN |
| GET | `/api/commands/signing-key` | 현재 kid, 공개키(PEM) | VIEWER |

요청 예:
```json
{ "target": { "assetId": "AST-000731", "metricId": "WELD_CURRENT" },
  "action": "WRITE", "value": 240.0, "ttlSec": 10, "reason": "용접 조건 조정" }
```
`target`은 자산 키(권장) 또는 장비 키(`site`, `edgeNodeId`, `deviceId`, `tag`) 중 하나.

**처리 체인 (`CommandGate`)**
1. G1 권한: 요청자 역할 OPERATOR 이상
2. 킬 스위치: 전역 또는 대상 site가 켜져 있으면 거부 (`E_KILL_SWITCH`)
3. 역조회: 자산 키 → 현재 유효한 `metric_binding` → 장비 키. 없으면 `E_NO_BINDING`
4. `write_policy` 검사: `(asset_id, metric_id)`가 쓰기 허용 목록에 있고 값이 `min~max` 범위인지 (`E_POLICY`)
5. 대상 상태: `iiot.device.state` 캐시에서 엣지 OFFLINE이면 거부 (`E_TARGET_OFFLINE`)
6. 서명: Ed25519 JWS compact (04 문서 §5), `exp = iat + ttlSec`
7. 발행: `iiot.cmd.request.{site}`, key=`{D}`, 헤더 `edgeNodeId`, `commandId`
8. 상태 `SENT`, `iiot.cmd.audit`에 기록

**결과 처리**: `iiot.cmd.result` 수신 → stage 갱신. 상태 전이:

```
CREATED → REJECTED_HUB (게이트 실패, 발행 안 함)
CREATED → SENT → RECEIVED → EXECUTED → VERIFIED
                 └─▶ REJECTED (엣지 거부, reasonCode)
SENT ──(2초 내 RECEIVED 없음)──▶ NO_ACK
RECEIVED ──(ttl+5초 내 최종 stage 없음)──▶ TIMEOUT
```

**DB**: `command`(id, target, value, status, requested_by, jws, created_at, …), `command_stage`(command_id, stage, reason_code, edge_ts, received_at), `write_policy`(asset_id, metric_id, min, max, enabled), `kill_switch`(scope, enabled, updated_by, updated_at).

### 2.6 Admin API (콘솔 백엔드)

| 영역 | 엔드포인트 (prefix `/api/admin`) | 설명 |
|---|---|---|
| 클러스터 | `GET /kafka/cluster` | 브로커 목록, 컨트롤러, under-replicated 파티션 수 |
| 토픽 | `GET /kafka/topics`, `GET /kafka/topics/{name}` | 파티션, RF, retention, 파티션별 end offset, 크기 |
| 토픽 | `POST /kafka/topics/provision?site=` | 사이트 토픽 생성·검증 |
| 메시지 | `GET /kafka/topics/{name}/messages?partition=&offset=&limit=50&decode=sparkplug\|json\|raw` | 임시 컨슈머로 조회, 헤더 포함 |
| 메시지 | `GET /kafka/topics/{name}/tail` (SSE) | 실시간 tail, 콘솔 탭이 닫히면 종료 |
| 컨슈머 그룹 | `GET /kafka/groups`, `GET /kafka/groups/{id}` | 멤버, 파티션별 lag |
| DLQ | `GET /dlq/{site}`, `POST /dlq/{site}/replay` | 사유별 집계, 재처리 |
| 대시보드 | `GET /overview` | 사이트별 수집량(msg/s), 엣지 ONLINE/OFFLINE 수, DLQ 비율, 최근 경보 |
| 최신값 | `GET /std/latest?site=&assetId=` | C09가 유지하는 최신값 캐시 (key별 마지막 1건 + 최근 300건 링버퍼) |

레지스트리·자산·명령은 각 도메인 API(`/api/registry/**`, `/api/assets/**`, `/api/commands/**`)를 콘솔이 직접 쓴다.

## 3. 허브 콘솔 (`consoles/hub-console`)

L4 IT망 운영자용. hub-service의 API만 호출한다. 기본 포트 3000 (compose에서 nginx로 정적 서빙 + `/api` 프록시).

### 3.1 화면 목록

| # | 화면 | 주요 내용 | 주요 동작 |
|---|---|---|---|
| H1 | 대시보드 | Kafka 상태 카드(브로커, URP), 사이트별 수집량 추이(최근 1시간), 엣지 ONLINE/OFFLINE/버퍼링 수, DLQ 비율, 명령 성공률, 최근 경보 10건 | 카드 클릭 시 해당 화면 이동 |
| H2 | Kafka 토픽 | 토픽 테이블(이름, 파티션, RF, 보존, 크기, 최근 1분 유입량), 표준 토픽 누락 표시 | 사이트 토픽 프로비저닝 |
| H3 | 메시지 브라우저 | 토픽·파티션·오프셋 선택, 레코드 목록(key, ts, 헤더), 상세 패널 — Sparkplug 디코드 뷰(메트릭 이름·alias·값·is_historical)와 JSON 뷰 | 실시간 tail on/off, key 필터 |
| H4 | 컨슈머 그룹 | 그룹별 상태·멤버, 파티션별 lag 테이블과 추이 | lag 임계(기본 10,000) 초과 시 강조 |
| H5 | 사이트·엣지 레지스트리 | 사이트 목록 → 사이트 상세(엣지 목록, 토픽 프로비저닝 상태, 발급 인증서) → 엣지 상세(장치 목록, 마지막 BIRTH 메트릭 정의, 인증서 만료일) | 사이트/엣지 등록·수정·폐기, 인증서 번들 발급(EDGE·BRIDGE·SITE_ADMIN·BROKER_SERVER), 발견된 장치 승인 |
| H6 | 자산 매핑 | 자산 목록·상세, 메트릭 사전, 바인딩 테이블(유효기간 포함), **미매핑 태그 목록**(DLQ `E_UNMAPPED` 집계) | 미매핑 태그에서 바로 바인딩 생성, 엣지 교체(바인딩 일괄 이관), DLQ 재처리 |
| H7 | 장치 상태 | 엣지·장치 상태 테이블(ONLINE/OFFLINE/STALE, 버퍼링 여부, 마지막 수신), 엣지 상세에 health 메트릭과 lifecycle 타임라인 | 상태 필터, 사이트 필터 |
| H8 | 데이터 탐색 | 사이트 → 자산 → 메트릭 최신값 테이블, 선택 메트릭의 최근 300건 라인 차트(is_historical 점 구분) | 실시간 갱신 on/off |
| H9 | 명령 | 명령 발행 폼(자산·메트릭 선택 시 write_policy 범위 표시), 명령 목록(상태 배지), 상세(stage 타임라인, JWS 헤더·클레임 디코드, reasonCode) | 발행, 킬 스위치(ADMIN), write_policy 관리 |
| H10 | DLQ | 사이트별 사유 집계, 레코드 목록·상세(원본 디코드 + 실패 헤더) | 선택 재처리 |

### 3.2 공통 UI 규칙
- 상단: 사이트 선택(전체/개별) — 모든 화면 필터에 적용
- 상태 색: ONLINE 녹색, OFFLINE 빨강, STALE·버퍼링 주황, DISCOVERED 회색 (`packages/ui`의 `StatusBadge`)
- 목록 화면 기본 갱신 10초, 실시간 화면은 SSE
- 위험 동작(인증서 발급, 엣지 폐기, 명령 발행, 킬 스위치)은 확인 대화상자 필수, 감사 로그 기록

## 4. 인증·권한 (허브)

MVP: Spring Security 세션 로그인, 사용자·역할은 `application.yml` (또는 DB `app_user`).

| 역할 | 권한 |
|---|---|
| VIEWER | 조회 전부 |
| OPERATOR | VIEWER + 명령 발행, DLQ 재처리, 바인딩 편집 |
| ADMIN | 전부 (레지스트리, 인증서 발급, 킬 스위치, 토픽 프로비저닝) |

2차: Keycloak OIDC.

## 5. 수용 기준 (①)

- [ ] 사이트 등록 시 사이트 토픽 4종이 생성되고 H2에서 확인된다.
- [ ] 엣지 등록 → 인증서 번들 발급 → 번들로 C03가 기동해 F1 접속에 성공한다. 미등록 edge로는 발급이 거부된다.
- [ ] DBIRTH 수신 시 장치가 DISCOVERED로 H5에 나타난다.
- [ ] 바인딩이 있는 메트릭은 `iiot.std.{site}`에 key=`asset_id`로 나오고, 없는 메트릭은 DLQ `E_UNMAPPED`로 간다. H6에서 바인딩 생성 후 재처리하면 std로 나온다.
- [ ] C03 중지 후 NDEATH 수신 시 H7에서 엣지가 OFFLINE이 되고, 재기동 시 ONLINE으로 돌아온다.
- [ ] H9에서 명령 발행 시 cmd-stub ACK에 따라 `SENT → RECEIVED → EXECUTED → VERIFIED`가 표시된다. 서명 위조·만료 시 REJECTED + reasonCode가 표시된다.
- [ ] 킬 스위치를 켜면 명령이 `REJECTED_HUB (E_KILL_SWITCH)`로 끝나고 Kafka에 발행되지 않는다.
