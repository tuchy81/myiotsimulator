# 허브 서비스 (B09, 2차) — C09 · C11 · C12 · C13 · C14

구현 사양서 v2.2 B09와 `docs/specs-v2.2/INTERFACES-v2.2.md` §6을 구현한다. 1차의 허브 stub(`l4-it/hub-stubs`) 가운데 C09(수집)·C13(레지스트리)·C14(싱크)를 실제 서비스로 바꾸고, C11(장치 레지스트리·섀도)·C12(장치 상태)를 새로 둔다. C16(UNS)·C18(AAS)은 여전히 stub이 맡는다.

| 모듈 | 입력 | 출력 | 저장 | 포트 (호스트 → 8080) |
|---|---|---|---|---|
| `hub-common` | — | — | — | Kafka mTLS 클라이언트, `StdCodec`(Protobuf·JSON), `RegistryChange`, 개발용 인증 필터 |
| `c13-registry` | REST | `iiot.registry.change` | PostgreSQL 스키마 `c13` (Flyway) | 3004 |
| `c09-ingest` | `iiot.raw.*`, `iiot.device.birth.*`, `iiot.registry.change`, (재처리) `iiot.unmapped.*` | `iiot.std.{site}`(Protobuf), `iiot.unmapped.{site}`, `iiot.dlq.{site}` | 메모리 (alias 표, 바인딩 캐시, 현재값 캐시) | 3005 |
| `c11-registry` | REST, `iiot.device.shadow.reported` | `iiot.device.shadow.desired.{site}` | PostgreSQL 스키마 `c11` | 3006 |
| `c12-state` | `iiot.device.lifecycle`, `iiot.device.health`, (복원) `iiot.device.state` | `iiot.device.state` (compact) | Kafka compact 토픽 | 3007 |
| `c14-sink` | `iiot.std.*` | 시계열 테이블 `c14.std_value` | PostgreSQL 스키마 `c14` (TimescaleDB 선택) | 3008 |

Kafka 주체는 인증서 CN이다: `c09-ingest`, `c11-registry`, `c12-state`, `c13-registry`, `c14-sink` (개발 PKI `shared/dev-pki/out/kafka-clients/*`). ACL은 `l4-it/spec05-kafka-area/catalog/acls.yaml`에 있다.

## 처리 규칙

### C09 수집 (`c09-ingest`)

- **alias 복원**: `iiot.device.birth.*`(compact)를 그룹 `c09-ingest-birth`로 매번 처음부터 읽어 장치별 alias 표를 만든다. 처음 끝까지 읽기 전에는 raw 처리를 시작하지 않는다(최대 30초). raw의 DBIRTH도 표를 바꾼다. 빈 값(폐기 엣지 키 정리)은 표를 지운다. DDATA에 datatype이 없으면 BIRTH의 datatype으로 값을 푼다.
- **계약 검증 → DLQ** (위반만): `E_HEADER`(edgeNodeId·deviceId·msgType 없음, key ≠ `edge/device`), `E_MSG_TYPE`(DBIRTH·DDATA 아님), `E_CONTRACT_VER`(지원 밖), `E_DECODE`(Sparkplug 아님), 메트릭 단위의 `E_METRIC_NAME`·`E_NO_TIMESTAMP`·`E_VALUE`·`E_QUALITY`·`E_TYPE`(표준 메트릭 data_type 과 안 맞음). DLQ 레코드 = 원본 키·값·헤더 + `dlqReason`·`dlqDetail`·`dlqTs`·`sourceTopic`·`sourcePartition`·`sourceOffset`(+ 메트릭 단위면 `sourceMetric`).
- **바인딩은 메트릭 ts 시점**: C13의 `metric_binding`을 `GET /api/bindings/export`로 통째로 캐시하고, `valid_from ≤ ts < valid_to`인 행을 고른다. 재전송된 과거 값도 그 시점의 자산으로 간다.
- **미매핑 → `iiot.unmapped.{site}`**: 바인딩이 없거나(`unmappedReason=NO_BINDING`) BIRTH를 못 본(`NO_BIRTH`) 메트릭만 모아 Sparkplug로 다시 담는다(이름을 채움). 원본 키·헤더 유지, `unmappedMetrics`·`sourceTopic/Partition/Offset` 추가. DLQ로 보내지 않는다.
- **표준 레코드**: `iiot.std.{site}`, key = `asset_id`, 값 = Protobuf `hd.iiot.std.v1.StdRecord`, 헤더 `contentType=application/x-protobuf;type=hd.iiot.std.v1.StdRecord`, `site`·`edgeNodeId`·`deviceId`·`contractVer`. 단위는 바인딩 → 표준 메트릭 → BIRTH `engUnit` 순.
- **자동 재처리**: `iiot.registry.change`를 그룹 `c09-ingest-registry-{HOSTNAME}`로 끝부터 읽는다. 변경이 오면 바인딩을 다시 읽고, `metric_binding` UPSERT면 그 원천 키(`site/edge/device/tag`)에 해당하는 메트릭만 `iiot.unmapped.*` 전체(시작 시점의 끝까지, 그룹 없이)에서 찾아 `iiot.std`로 낸다(헤더 `reprocessed=true`, 원래 메트릭 시각). 다른 미매핑은 그대로 둔다(보존 30일). `POST /api/reprocess[?source=…]`로 수동 실행도 된다.
- **현재값 캐시**: `is_historical=true`는 갱신하지 않고, 더 오래된 실시간 값도 덮지 않는다 (`GET /api/latest`).
- **커밋**: 배치의 출력이 Kafka에 모두 확인된 뒤 커밋 (at-least-once). 중복은 하류의 멱등 키(`asset_id`, `metric_id`, `ts_ms`)가 흡수한다.

### C13 자산·태그 레지스트리 (`c13-registry`)

- 테이블: `asset_node`(5단: 기업·사이트·구역·라인·자산, 5단 id = `AST-6자리`), `std_metric`(data_type `Double|Int64|Boolean|String`, UNS 조각), `metric_binding`(유효기간 `[valid_from, valid_to)`), `uns_policy`(STATE·EVENT, retain, 재발행·만료 초), `aas_binding`(Shell·Submodel·idShort·semanticId), `change_log`(아웃박스).
- 규칙: 같은 원천 또는 같은 자산 키(`asset_id`+`metric_id`)의 바인딩은 유효기간이 겹치면 거부. 자산 이동·태그 교체는 `POST /api/bindings/{id}/close?validTo=…`로 닫고 새 행을 만든다(이력 유지). 하위 노드·바인딩이 있는 자산, 쓰이는 메트릭은 지울 수 없다.
- 모든 변경은 같은 트랜잭션에서 `change_log`에 들어가고 발행기가 `iiot.registry.change`(key = `테이블:PK`, 값 JSON `{id, table, op, pk, ts, actor, data}`)로 낸다. 보낸 뒤에만 `published_at`을 채우므로 Kafka가 멈춰도 잃지 않는다.
- 초기 데이터: 바인딩이 0건이면 `C13_SEED_FILE`(기본 `/etc/iiot-hub/bindings.yaml` = `l4-it/hub-stubs/config/bindings.yaml`)을 넣는다. UNS 경로 앞 5조각이 자산 노드 5단, 끝 조각이 메트릭 UNS 조각이다.
- `C13_READ_ONLY=true`면 사업부 읽기 전용 복제본으로 보고 변경을 403으로 거부한다 (그룹 원본 → 사업부 복제 자체는 미구현).
- API: `/api/assets`, `/api/metrics`, `/api/bindings[/{id}[/close]]`, `/api/bindings/export`, `/api/uns-policies/{metricId}`, `/api/aas-bindings/{assetId}/{metricId}`, `/api/changes?after=`.

### C11 장치 레지스트리·섀도 (`c11-registry`)

- 테이블 `edge`·`enroll_token`·`cert`·`cert_event`는 사이트 콘솔 간이 레지스트리와 같은 열이다. **사이트 콘솔이 여전히 1차 레지스트리**이고(O-09), 사이트 스택은 바꾸지 않았다. C11은 옮겨 올 자리와 C20 `Registry` 인터페이스 모양의 REST(`/api/registry/edges/{e}`, `/tokens/{hash}`, `/tokens/{id}/claim|release`, `/edges/{e}/valid-cert`, `/certs[/{serial}]`, `/edges/{e}/enrolled`, `/events`)를 제공한다. C20을 옮길 때 `Registry` 구현을 이 REST를 부르는 것으로 바꾸면 된다.
- 엣지 관리: `/api/edges`(등록·조회·수정), `POST /api/edges/{e}/tokens`(1회용 토큰 24시간, 해시만 저장), `POST /api/certs/{serial}/revoke`, `/api/audit`.
- 섀도: `PUT /api/edges/{e}/shadow/desired` (body는 C05 `ShadowPolicy` 형식: `scanIntervalMs`·`logLevel`만 허용, `C11_SHADOW_ALLOWED`로 바꿈). version은 C11이 1씩 올리고 아웃박스로 `iiot.device.shadow.desired.{site}`(key = edgeNodeId)에 낸다. `iiot.device.shadow.reported`(그룹 `c11-registry`, 사이트는 헤더)를 받아 저장하고 `inSync`(reported version = desired version)·`rejected`를 보여준다.

### C12 장치 상태 (`c12-state`)

- 상태: `ONLINE`·`DEGRADED`·`OFFLINE`·`MAINTENANCE`. 레코드는 `iiot.device.state`(compact), key = `{site}/{E}` 또는 `{site}/{E}/{D}`, 값 JSON `{kind, site, edgeNodeId, deviceId, state, baseState, reason, bdSeq, maintenance, maintenanceReason, since, lastSeen, health}`. 실효 상태나 사유가 바뀔 때만 낸다.
- OFFLINE = NDEATH(현재 bdSeq일 때만, 이전 세션의 늦은 NDEATH는 무시) 또는 헬스·생애주기 180초 무수신(허브 수신 시각 기준, 5초마다 판정). NDEATH 뒤에는 NBIRTH가 와야 ONLINE, 무수신 OFFLINE은 헬스가 다시 오면 ONLINE.
- DEGRADED = 헬스의 `plc_conn/*` false, `unhealthy_cnt` > 0, `journal_state=CONGESTED`, `buffer_full_warn`, `uplink_mode` ≠ S0, `cert_days_left` < 7.
- MAINTENANCE = `PUT /api/state/{site}/{edge}/maintenance {"on":true,"reason":"…"}` (operator). 바탕 상태는 계속 계산하고 끄면 돌아간다. 엣지가 점검이면 장치도 MAINTENANCE.
- 장치: DBIRTH → ONLINE, DDEATH → OFFLINE, 엣지가 OFFLINE이면 장치도 OFFLINE.
- 재기동: `iiot.device.state`를 끝까지 읽어 되살리고 마지막 수신 시각을 지금으로 미뤄 OFFLINE이 쏟아지지 않게 한다.
- 계약 `payload.DeviceState`는 `ONLINE·OFFLINE·STALE`뿐이라 허브 형식(`StateRecord`)을 따로 뒀다 (계약에 올릴 후보).

### C14 시계열 싱크 (`c14-sink`)

- `iiot.std.*`(그룹 `c14-sink`)를 헤더 `contentType`으로 Protobuf 또는 1차 JSON으로 읽어 `std_value`에 upsert한다. 키 `asset_id + metric_id + ts_ms`, PostgreSQL `INSERT … ON CONFLICT DO UPDATE`(같은 키는 마지막 값). 배치 안의 같은 키는 하나로 합친다. 커밋은 upsert 뒤.
- 시계열 DB 제품은 미정(O-10, I-09)이라 `TimeSeriesSink` 인터페이스 뒤에 PostgreSQL 구현(`JdbcTimeSeriesSink`)을 뒀다. `HUB_DB_IMAGE=timescale/timescaledb:2.17.2-pg16`, `C14_TIMESCALE=true`면 기동 때 `std_value`를 hypertable(정수 시각, 청크 1일)로 바꾼다. 확장이 없으면 일반 테이블로 둔다. 다른 제품으로 바꿀 때는 이 인터페이스의 구현만 바꾼다.
- API: `GET /api/series?assetId=&metricId=&from=&to=&limit=`, `GET /api/overview`.

### 공통

- 지표(`/actuator/prometheus`, 이름 `iiot_{component}_{대상}_{단위}`, 공통 라벨 `component`·`instance`, 사이트별은 `site`): `iiot_c09_std_records_total`, `iiot_c09_unmapped_metrics_total`, `iiot_c09_dlq_records_total{reason}`, `iiot_c09_reprocessed_records_total`, `iiot_c09_raw_to_std_latency_seconds{quantile}`, `iiot_c09_bindings`, `iiot_c13_registry_change_published_total`, `iiot_c13_bindings`, `iiot_c12_edges{state}`, `iiot_c12_state_changes_total`, `iiot_c11_shadow_reported_total`, `iiot_c11_shadow_desired_published_total`, `iiot_c14_rows_upserted_total`, `iiot_c14_rows`, `iiot_c14_decode_errors_total`, `iiot_c14_upsert_latency_seconds`.
- 인증(개발): `/api/**` 조회는 인증 없이(`HUB_OPEN_READ=true`) 또는 viewer, 변경은 HTTP Basic operator 이상 (`admin/admin`, `operator/operator`, `viewer/viewer`, `HUB_USERS`로 바꿈). 운영은 Keycloak OIDC (CONVENTIONS §6). 변경 사용자는 C13 `change_log.actor`, C11 `audit`, C12 `maintenanceReason`에 남는다.
- 헬스 `/actuator/health`, JVM 192MB 힙 · 컨테이너 320MB.

## 단독 실행

Kafka 영역이 떠 있고 카탈로그(이 버전의 `acls.yaml` 포함)가 적용돼 있어야 한다.

```bash
docker compose -f shared/dev-pki/compose.yaml run --rm pki-init
l4-it/spec05-kafka-area/install/iiot-kafka install -f l4-it/spec05-kafka-area/install/kafka-area.yaml --apply
l4-it/spec05-kafka-area/install/iiot-kafka onboard HHI-D01-P03 -o /tmp/conn.json
flock /tmp/iiot-docker.lock docker compose -f l4-it/hub-services/deploy/compose.yaml up -d --build
# 값 흘리기 (브리지 대신). 생성기의 엣지·태그(GEN-EDGE-*, 태그 이름)는 바인딩이 없으므로 iiot.unmapped 로 간다
l4-it/spec05-kafka-area/install/iiot-kafka testkit raw-gen --duration-s 20
curl -s localhost:3005/api/overview; curl -s localhost:3008/api/overview; curl -s localhost:3007/api/state
# 바인딩 등록 → 미매핑 자동 재처리
curl -u operator:operator -H 'Content-Type: application/json' -X POST localhost:3004/api/bindings \
  -d '{"site":"HHI-D01-P03","edgeNodeId":"WELD-EDGE-012","deviceId":"PLC-03","sourceMetric":"weld/wire_speed","assetId":"AST-000731","metricId":"WELD_VOLTAGE","validFrom":0}'
```

hub-stubs를 같이 띄울 때는 `STUB_HUB_SERVICES=true STUB_C13_URL=http://c13-registry:8080`으로 stub의 C09·C14를 끈다.

## 시험

```bash
for m in hub-common c09-ingest c11-registry c12-state c13-registry c14-sink; do
  flock /tmp/iiot-docker.lock docker build -f build-support/docker/java.Dockerfile --target test \
    --build-arg SPEC_DIR=l4-it/hub-services --build-arg MODULE=$m .
done
```

결과 (2026-12-31): hub-common 3, c09-ingest 9, c11-registry 4, c12-state 6, c13-registry 6, c14-sink 4 — 32개 모두 통과.

DB·REST 연기 시험 (Kafka 없이, 실제 PostgreSQL 16 + 컨테이너 5개): `flock /tmp/iiot-docker.lock bash l4-it/hub-services/deploy/smoke-db.sh [--build]` → **PASS 30 / FAIL 0** (Flyway 3개 스키마, C13 초기 데이터·UNS 경로·AAS 참조·인증 401/403·겹침 400·닫기·아웃박스, C09 의 C13 바인딩 읽기·다시 읽기, C11 등록·중복 409·토큰 해시 조회·1회 사용·섀도 version·허용 밖 키 400·감사, C12 404, C14 `ON CONFLICT` 같은 구간 두 번 → 행 100, 지표 노출).

Testcontainers는 쓰지 않는다(빌드 컨테이너 안에 Docker가 없다). 규칙은 메모리 구현으로, C14 upsert는 같은 JDBC 코드를 H2(MERGE 방언)로 시험한다. PostgreSQL 방언(`ON CONFLICT`)과 Flyway는 compose 기동으로 확인한다.

## 수용 기준 (B09)

| 기준 | 구현 | 확인 |
|---|---|---|
| 파일럿 사이트의 표준 데이터가 시계열 DB에 적재 | C09 → `iiot.std`(Protobuf) → C14 → `c14.std_value` | 단위 시험(코덱·upsert). 전 구간 compose 실행은 미확인 (아래) |
| `iiot.raw` → `iiot.std` p95 500ms | `iiot_c09_raw_to_std_latency_seconds{quantile="0.95"}` 지표 | 측정 미실시 |
| 바인딩 등록 후 unmapped가 자동으로 `iiot.std`에 들어감 | C13 아웃박스 → `iiot.registry.change` → C09 바인딩 재적재 → 그 원천만 재처리 | 단위 시험 (`unmappedIsReprocessedAfterBindingRegistration`, `registryChangeEventTriggersReprocessForThatSource`, `bindingChangeEventCarriesSourceKey`) |
| 같은 구간 재적재 시 중복 행 0 | upsert 키 `asset_id+metric_id+ts_ms` | 단위 시험 (`reloadingTheSameRangeCreatesNoDuplicateRows`, H2) |
| alias는 birth 토픽으로 복원 | `AliasTable` | 단위 시험 |
| 바인딩은 ts 시점 기준 | `BindingIndex.find(…, ts)` | 단위 시험 (경계 포함·제외) |
| 미바인딩은 unmapped, 계약 위반만 DLQ | `IngestProcessor` | 단위 시험 |
| `is_historical`은 현재값 캐시 제외 | `LatestCache` | 단위 시험 |
| C12 OFFLINE = NDEATH 또는 헬스 180초 무수신, MAINTENANCE | `StateMachine` | 단위 시험 (180,000ms는 ONLINE, 180,001ms는 OFFLINE) |
| C11 섀도 desired·reported | `ShadowService` | 단위 시험 |
| C13 테이블·유효기간·변경 이벤트, stub `bindings.yaml` 초기 데이터 | `RegistryService`, `SeedImporter`, `ChangePublisher` | 단위 시험 |

## 하지 않은 것 · 남은 것

- 전 구간 compose 실행(Kafka + 허브 + 생성기)과 p95 측정은 하지 않았다. 통합 담당이 `integration/`에 넣은 뒤 확인해야 한다.
- 그룹 원본 → 사업부 읽기 전용 복제(C13), MirrorMaker 2.
- C20을 C11로 옮기는 작업(O-09). 사이트 스택은 그대로다. 엣지 설정 게시·등록 꾸러미는 사이트 콘솔에 남는다.
- 화면은 없다 (REST만). 미매핑 재처리는 같은 미매핑을 다시 등록·수정하면 같은 std 레코드를 다시 낸다 (C14 upsert로 행은 늘지 않는다).
- 여러 인스턴스: C09 raw 소비는 그룹으로 나뉘지만 registry 그룹은 인스턴스마다 따로라서 재처리가 인스턴스 수만큼 돈다 (중복만). C13 바인딩 겹침 검사는 인스턴스 하나 기준(동기화)이다.
- 계약에 올릴 후보: 헤더 `contentType`과 값, `iiot.registry.change` 값 형식(`RegistryChange`), B09 상태가 들어간 `DeviceState`, `iiot.unmapped` 헤더(`unmappedReason`, `unmappedMetrics`), C20 `Registry` 인터페이스, 접속 패키지의 리더 토픽(`ConnectionPackage.bridgeTopics`).
