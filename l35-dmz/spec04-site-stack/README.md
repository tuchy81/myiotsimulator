# 스펙 04. DMZ 사이트 스택과 사이트 콘솔 (P4)

기준 문서: `docs/specs-v1.0/iiot-spec-04-dmz-site-v1.0.md`, 스펙 00의 IF-3·IF-4·IF-5·IF-6, `build-support/CONVENTIONS.md`.
1차 개발은 Docker Compose 환경이다. 운영 기준과 다른 점은 맨 아래 "개발 환경에서 대신한 것"과 "하지 않은 것"에 적었다.

## 1. 구성

```
install/                설치 패키지
  site.yaml             사이트 설정 (스펙 04 §3.2). 설치의 유일한 입력
  iiot-site             설치 명령 (install · render · status · logs · down · compose)
  lib/render.py         site.yaml → emqx.conf, acl.conf, .env
  templates/            emqx.conf.tmpl, acl.conf.tmpl (C06 설정의 원본. 콘솔의 "설정 재적용"도 같은 템플릿을 쓴다)
  compose/compose.yaml  프로젝트 iiot-site. 프로파일 ext(C08), stubs(Kafka + 엣지 스텁)
  stubs/                스텁 Kafka용 접속 패키지 틀
bridge/                 C07 사이트 브리지 (com.myiot.site.bridge)
est-proxy/              C20 인증서 등록 프록시 (com.myiot.site.est)
ext-adapter/            C08 예외 어댑터 (com.myiot.site.extadapter)
console/api/            사이트 콘솔 API + 간이 레지스트리 (com.myiot.site.console, PostgreSQL·Flyway)
console/ui/             사이트 콘솔 화면 D1–D10 (Vue 3 + Element Plus)
testkit/edge-stub/      엣지 스텁 (Sparkplug 엣지 N대, 부하 생성 겸용)
testkit/smoke/smoke.sh  단독 스모크 시험 (올리기 → 확인 → down -v)
```

| 구성요소 | 이미지 | 컨테이너 포트 | 호스트 포트 |
|---|---|---|---|
| C06 사이트 브로커 | `emqx/emqx:5.8.3` | 8883 edge, 8884 bridge, 8885 ext, 18083 관리 | 8883, 8884, 8885, 18083 |
| C07 브리지 | `iiot/bridge:dev` | 8081 (관리 API, 헬스, 지표) | — |
| C20 | `iiot/est-proxy:dev` | 8443 (EST, HTTPS), 8080 (헬스, 지표) | 8443 |
| C08 어댑터 (프로파일 `ext`) | `iiot/ext-adapter:dev` | 8082 | — |
| 콘솔 API | `iiot/site-console-api:dev` | 8080 | — |
| 콘솔 화면 | `iiot/site-console-ui:dev` | 80 | 3001 |
| 콘솔 DB | `postgres:16-alpine` | 5432 | — |
| 레지스트리 (Harbor 미러 대신) | `registry:2` | 5000 | 5000 |
| 스텁 Kafka (프로파일 `stubs`) | `apache/kafka:3.9.0` | 9092 평문 | — |
| 엣지 스텁 (프로파일 `stubs`) | `iiot/edge-stub:dev` | 8080 | — |

네트워크 별칭: 브로커 `mqtt.p03.local`, C20 `est.p03.local`, 레지스트리 `harbor.p03.local` (`site.yaml`의 `dns.*`에서 온다).

## 2. 단독 설치와 실행

```bash
# 0) 개발 PKI (한 번, 멱등)
docker compose -f shared/dev-pki/compose.yaml run --rm pki-init

# 1) 설치. --dev: 개발 CA 허용(ra.mode: dev), --stubs: Kafka·엣지 스텁 포함
cd l35-dmz/spec04-site-stack/install
IIOT_DOCKER_LOCK=/tmp/iiot-docker.lock ./iiot-site install -f site.yaml --dev --stubs

# 2) 콘솔 http://localhost:3001  (admin/admin, operator/operator, viewer/viewer)
#    D1 설치 점검 → "전체 실행": 사전 점검 → 브로커 적용 → Kafka 연결 → PKI 연결 → Harbor 미러 → 사후 점검

# 3) 내리기
./iiot-site down -v
```

- `iiot-site install`은 `site.yaml`을 읽어 `install/.render/`에 `emqx.conf`, `acl.conf`, `api_keys`, `.env`, `conn/`를 만들고 `docker compose up -d`를 한다.
- `ra.mode: dev`는 `--dev` 없이 설치하면 거부된다. C20도 `IIOT_INSTALL_PROFILE=dev`가 아니면 개발 CA 모드로 뜨지 않는다 (스펙 04 §6 MUST).
- Kafka 접속 패키지(스펙 00 §6.5)는 세 가지 길로 들어온다: `site.yaml`의 `bridge.kafka.packageFile`이 가리키는 파일이 있으면 설치 때 복사, `--stubs`면 스텁 Kafka용 평문 패키지를 자동 배치, 그 외에는 콘솔 D1의 3단계에서 올린다. 브리지는 패키지가 놓일 때까지 기다리고, 바뀌면 스스로 다시 뜬다.
- 호스트 포트는 `HOST_PORT_EDGE`, `_BRIDGE`, `_EXT`, `_DASHBOARD`, `_EST`, `_REGISTRY`, `_CONSOLE` 환경변수로 바꿀 수 있다.
- 필요한 것: docker compose v2, python3 (PyYAML은 없어도 된다).

## 3. 시험

```bash
# 단위 시험 (모듈별, 컨테이너에서)
for m in bridge est-proxy ext-adapter console:api testkit:edge-stub; do
  flock /tmp/iiot-docker.lock docker build -f build-support/docker/java.Dockerfile --target test \
    --build-arg SPEC_DIR=l35-dmz/spec04-site-stack --build-arg MODULE=$m .
done

# 단독 스모크 시험 (이미지가 없으면 --build)
flock /tmp/iiot-docker.lock bash l35-dmz/spec04-site-stack/testkit/smoke/smoke.sh [--build]
```

단위 시험이 다루는 규칙

| 모듈 | 시험 |
|---|---|
| bridge | `RoutingTest`(라우팅 표, key, 헤더, lifecycle·health JSON, 하향 대상·다른 사이트 버림), `EdgeSessionsTest`(seq 순환, 누락 시 Rebirth, 엣지별 60초 제한), `KafkaHealthRuleTest`(5초 offline, 10초 회복), `KafkaConnectionTest`(접속 패키지 검증, mTLS PEM 설정, 프로듀서 설정) |
| est-proxy | `EnrollServiceTest`(정상 발급과 프로파일, 401·403·409·503, 토큰 1회용, 갱신과 폐기, PKCS#7, 개발 모드 잠금) |
| console:api | `RegistryRulesTest`(토큰 수명 주기, 엣지 ID, 설정 검증·CSV, 게시 아티팩트와 서명 형식, ACL 생성, 접속 패키지 검증) |
| ext-adapter | `MapperTest`, `VirtualEdgeTest`, `SpoolTest` |
| edge-stub | `EdgeCoreTest`, `DevCaIssuerTest` |

### 엣지 스텁 (`testkit/edge-stub`)

Sparkplug 엣지 N대 × 장치 M개 × 태그 T개 × 주기. NBIRTH·DBIRTH·alias·seq·bdSeq·NDEATH(Will), STATE online 대기, 재접속 뒤 `is_historical` 재전송(실시간의 5배 이하)을 스펙 00 §5대로 한다.

| 환경변수 | 기본값 | 뜻 |
|---|---|---|
| `STUB_SITE` | `HHI-D01-P03` | 그룹 ID |
| `STUB_BROKER_URL` | `mqtts://mqtt.p03.local:8883` | |
| `STUB_CERT_MODE` | `ca` | `ca`: 개발 CA 키로 엣지 인증서를 직접 발급, `dir`: `STUB_CERT_DIR/{E}/client.{crt,key}`, `est`: C20에 등록(`STUB_EST_URL`, `STUB_EST_TOKENS=E1=토큰,…`) |
| `STUB_CA_CERT`, `STUB_CA_KEY` | `/pki/ca.crt`, `/pki/ca.key` | `ca` 모드 |
| `STUB_EDGES`, `STUB_EDGE_PREFIX`, `STUB_EDGE_START` | 1, `STUB-EDGE-`, 1 | 엣지 ID `STUB-EDGE-001…` |
| `STUB_DEVICES`, `STUB_TAGS`, `STUB_PERIOD_MS` | 1, 10, 1000 | |
| `STUB_HEALTH_PERIOD_MS` | 60000 | NDATA `_sys/*` 주기 |
| `STUB_REWIND_SECONDS`, `STUB_REPLAY_FACTOR` | 10, 5 | 재전송 |
| `STUB_AUTOSTART`, `STUB_CONNECT_RATE` | true, 10 | |

제어 API (컨테이너 8080): `GET /stub/status`, `POST /stub/start`, `/stub/stop`, `POST /stub/load {edges,devices,tags,periodMs}`,
`POST /stub/edges/{E}/seq-gap?skip=1`(seq 누락 주입), `POST /stub/storm`(전체 동시 재접속 + 재전송), `POST /stub/edges/{E}/probe?kind=cross-edge|dcmd|foreign-group`(ACL 확인용 발행, PUBACK 사유 코드를 돌려준다).

부하 시험 모양: `STUB_EDGES=50 STUB_DEVICES=5 STUB_TAGS=1000` (DBIRTH 하나가 256KB를 넘지 않게 장치를 나눈다). 이 PC에서는 소규모로만 확인했다.

## 4. 구현 요약

### C06 브로커 설정 (스펙 04 §4)

- 리스너 3개와 zone 3개: `ssl:edge` 8883 (mTLS, CN = 사용자명, `messages_rate`·`max_conn_rate`), `ssl:bridge` 8884 (mTLS, `max_mqueue_len` = `bridgeQueueLen`, `force_shutdown.max_heap_size` 512MB), `ssl:ext` 8885 (TLS + 내장 DB 계정, mountpoint `ext/v1/${username}/`, 64KB).
- 클라이언트 속성 (아키텍처 O12, EMQX 5.8.3에서 개발 인증서로 확인): `edge` = `cn`, `grp` = `nth(1, regex_extract(dn, 'OU=([^,]+)'))`. edge zone에서만 `edge`를 채운다.
- ACL은 파일 소스(`acl.conf`)이고 엣지 규칙은 `${client_attrs.grp}`·`${client_attrs.edge}` 자리표시자를 쓴다 (5.8.3 파일 소스에서 동작 확인). `{client_attr, …}` 주체 매처는 5.8.3에 없어서 쓰지 않았다.
- 스펙 표와 다른 점
  - 엣지 발행 규칙에 `NDEATH`를 더했다. EMQX가 Will 토픽도 ACL로 검사하기 때문이다.
  - 어댑터의 `spBv1.0/{site}/+/EXT-+/#`는 MQTT 와일드카드로 쓸 수 없다. 콘솔이 등록된 가상 엣지마다 `…/+/EXT-NAME-01`, `…/+/EXT-NAME-01/#`, `…/NCMD/EXT-NAME-01` 규칙을 만들어 넣는다 (D9에서 등록하면 자동 재적용).
  - ext 장치는 계정 이름이 `ext-`로 시작하는 것으로 구분한다 (zone별 상수 속성 표현식이 5.8.3에서 문법 오류). 콘솔이 계정을 만들 때 접두어를 강제한다.
  - 콘솔 구독에 `site-console/authz/deny`를 더했다. 콘솔이 만든 룰 엔진 규칙이 ACL 거부 이벤트를 이 토픽으로 다시 내보내고, 콘솔이 엣지별 경보로 만든다.
- 적용: 설치 때는 `emqx.conf`·`acl.conf`를 만들어 마운트한다. 실행 중에는 콘솔의 "설정 재적용"이 REST로 ACL(파일 소스 교체)과 리스너 한도를 바꾼다. zone 값(`bridgeQueueLen`)은 `emqx.conf`에 있어서 브로커 재시작이 필요하다.

### C07 브리지 (스펙 04 §5)

- 8884에 `bridge-{site}`로 접속, Will(offline) → 구독 → STATE online(retain). 한 연결 동안 STATE의 timestamp는 접속 시각이다.
- 라우팅·헤더·JSON은 스펙 00 §6 그대로 (`Routing`). NDATA는 NBIRTH의 alias 표로 `_sys/*` 이름을 되찾아 health JSON을 만든다. 디코드에 실패한 raw·birth는 원본 그대로 중계한다.
- Kafka 장애 (`KafkaHealthRule`): produce가 `kafkaOfflineAfterMs` 넘게 성공하지 못하면(응답 없이 밀린 것 포함) STATE offline, 성공이 10초 이어지면 online. 실패한 레코드는 순서를 지켜 다시 보낸다 (유실 0, 중복 가능).
- seq: 엣지별 연속성 확인, 끊기면 NCMD Rebirth, 같은 엣지에 60초 안에 다시 보내지 않는다 (수동 Rebirth도 같은 제한).
- 하향: `iiot.cmd.request.{site}` → `cmd/req`, `iiot.device.shadow.desired.{site}` → `shadow/desired`(retain). PUBACK 뒤 오프셋 커밋. 대상은 Kafka 헤더(`site`·`edgeNodeId`) → 명령 JWS 페이로드의 `target` → 레코드 key 순서로 찾고, 다른 사이트면 버리고 이벤트로 남긴다.
- Kafka 접속은 접속 패키지 파일에서: `auth: mtls` → SSL + PEM(`BRIDGE_KAFKA_CERT/KEY`, 패키지의 `caCert`), `auth: plaintext` → 개발용.
- 관리 API (8081, `X-Admin-Token`): `GET /admin/status`, `/admin/edges`, `/admin/edges/{edge}`, `POST /admin/edges/{edge}/rebirth`, `POST /admin/failover`(Compose에서는 409), `GET /admin/events?type=&edge=`.
- 지표: `iiot_bridge_mqtt_received_total`, `iiot_bridge_kafka_produced_total`, `iiot_bridge_produce_latency_seconds`, `iiot_bridge_seq_gap_total`, `iiot_bridge_state_offline_seconds_total`, `iiot_bridge_rebirth_sent_total` (+ `iiot_bridge_state_online`, `iiot_bridge_internal_queue_size`, `iiot_bridge_downlink_*`). 공통 라벨 `site`, `component`, `instance`.

### C20 인증서 등록 프록시 (스펙 04 §6, 스펙 00 §7)

- `GET /.well-known/est/cacerts`, `POST …/simpleenroll`(Bearer 1회용 토큰), `POST …/simplereenroll`(기존 인증서 mTLS, 서버는 클라이언트 인증서 "want").
- 요청 본문은 base64 DER PKCS#10(`application/pkcs10`; PEM·DER도 받는다), 응답은 base64 PKCS#7 certs-only(`application/pkcs7-mime; smime-type=certs-only`)에 발급된 인증서 1장.
- 검사: 토큰(존재·미사용·미만료·미폐기 → 아니면 401) → CSR의 CN이 토큰의 엣지와 같은지(403) → 이미 유효한 인증서(409) → 발급. CSR에 OU·SAN URI가 있으면 등록값과 같아야 하고(403), 없으면 등록값으로 채운다 (C15는 CN만 넣는다). 키는 ECDSA P-256(아니면 400). PKI에 닿지 않으면 503(`Retry-After: 300`)이고 토큰은 태우지 않는다.
- 갱신: 인증서 없음 401, 폐기된 인증서·등록 해제·ID 불일치 403.
- 등록값·토큰·기록의 출처는 **콘솔 DB를 직접 읽고 쓴다** (`edge`, `enroll_token`, `cert`, `cert_event` 테이블. `Registry` 인터페이스 뒤에 있어 2차에 C11로 바꿀 수 있다).
- `ra.mode: dev` → `shared/dev-pki/out/ca.{crt,key}`로 서명 (Subject `OU={G}, CN={E}` 순서로 인코딩 = dev-pki와 같음, SAN URI, clientAuth, 365일. `EST_VALIDITY_OVERRIDE=PT10M`처럼 줄일 수 있다).
- `ra.mode: pki` → `POST {pkiUrl}/certificates` 로 넘긴다. 사내 PKI의 실제 API가 없어 `PkiIssuer` 주석의 작은 REST 계약을 가정했고 검증하지 못했다.

### C08 예외 어댑터 (스펙 04 §7)

- `ext/v1/#`을 영속 세션·QoS 1로 구독하고, 소스(ext 계정)마다 가상 엣지 `EXT-{이름}-01`로 다시 발행한다. 가상 엣지마다 발행용 연결을 따로 두어 NDEATH Will을 건다.
- 매핑은 콘솔에서 가져온다: `GET {EXT_CONSOLE_URL}/api/internal/ext-sources` (`X-Internal-Token`), 15초 주기.
- 디스크 버퍼는 단순화했다: 가상 엣지별 JSON lines 파일 하나, 24시간·용량 한도, fsync 없음, 재전송은 초당 건수 한도 (`Spool` 주석).

### 사이트 콘솔 (스펙 04 §8)

- 인증: 설정 파일 사용자와 세션 로그인. 역할 `viewer` < `operator` < `admin`. 읽기는 viewer, 변경은 화면별 최소 역할.
- 감사: `/api/**`의 GET이 아닌 요청을 필터가 모두 기록한다 (거부된 시도도 FAIL로). 로그인도 기록한다.
- 간이 레지스트리: 엣지 등록(`{부서}-EDGE-{3자리}`), 토큰(1회용·24시간, SHA-256 해시만 저장, 원문은 발급 응답에서 한 번), 엣지 설정 편집·검증(`EdgeConfigValidator` + 사이트·엣지 일치)·CSV 올리기, 게시(CONVENTIONS §8 형식을 Java로: `iiot/edge-config/{엣지 소문자}:current` + `sha256-<hex>.sig`), JSON 내보내기.
- 마법사 6단계는 단계별 결과와 항목별 원인을 DB에 남기고, 단계별 재실행과 "실패 단계부터" 실행을 한다. 사후 점검은 콘솔 안의 스텁 엣지 1대(`CHECK-EDGE-999`)가 등록 → 토큰 → EST 발급 → 8883 접속 → STATE 확인 → BIRTH·DATA → 브리지의 Kafka ack 확인까지 한다.
- 경보: 브리지 세션 큐 50% 초과, 큐 드롭, 인증 실패 분당 10회 초과, ACL 거부(엣지별), STATE offline, 브리지 불통, 인증서 만료 30일 이내.
- OpenAPI: `/api/openapi`, `/api/docs` (Springdoc).

콘솔 API

| 메서드 | 경로 | 최소 역할 |
|---|---|---|
| POST · POST · GET | `/api/auth/login`, `/api/auth/logout`, `/api/auth/me` | — |
| GET | `/api/overview` | viewer |
| GET | `/api/edges`, `/api/edges/{edge}`, `/api/edges/{edge}/config`, `/api/tokens` | viewer |
| POST · PUT | `/api/edges`, `/api/edges/{edge}` | operator |
| DELETE | `/api/edges/{edge}` | admin |
| POST · DELETE | `/api/edges/{edge}/tokens`, `/api/edges/{edge}/tokens/{id}`, `/api/tokens/{id}` | operator |
| PUT | `/api/edges/{edge}/config` | operator |
| POST | `/api/edges/{edge}/config/validate`, `/config/import-csv`, `/config/publish` | operator |
| POST | `/api/edges/{edge}/rebirth`, `/api/edges/{edge}/disconnect` | operator |
| GET | `/api/registry/export` | operator |
| GET | `/api/broker/listeners`, `/metrics`, `/clients`, `/acl-denials`, `/config` | viewer |
| PUT · POST | `/api/broker/limits`, `/api/broker/apply` | admin |
| GET | `/api/bridge/status`, `/api/bridge/events?type=` | viewer |
| POST | `/api/bridge/failover` | admin |
| GET | `/api/certs` | viewer |
| POST | `/api/certs/{serial}/revoke` | operator |
| GET · POST | `/api/deploy`, `/api/deploy/sync` | viewer · operator |
| GET | `/api/ext/sources`, `/api/ext/status` | viewer |
| POST · PUT · DELETE | `/api/ext/sources`, `/api/ext/sources/{name}` | admin |
| GET · POST | `/api/alerts?open=`, `/api/alerts/{id}/ack` | viewer · operator |
| GET | `/api/audit?limit=&actor=&action=` | viewer |
| GET | `/api/wizard`, `/api/kafka/package` | viewer |
| POST | `/api/preflight/run`, `/api/postflight/run`, `/api/wizard/run`, `/api/wizard/steps/{step}/run`, `/api/kafka/package` | admin |
| GET | `/api/internal/ext-sources` (`X-Internal-Token`, 어댑터 전용) | — |

## 5. 다른 파트가 기대는 접점

| 상대 | 접점 |
|---|---|
| 엣지 (P2, P3) | 브로커 `mqtts://mqtt.p03.local:8883` (mTLS, 인증서 `CN={E}, OU={G}`). STATE `spBv1.0/STATE/bridge-{G}` QoS 1 retain `{"online":true,"timestamp":…}`. ACL은 위 "C06" 절. 거부된 QoS 1 발행은 PUBACK 135, 거부된 구독은 SUBACK 135 (`deny_action = ignore`, 연결은 유지) |
| 엣지 (P2) | EST `https://est.p03.local:8443/.well-known/est/…` (서버 인증서 `shared/dev-pki/out/est`, 개발 CA) |
| 엣지 (P2) | 레지스트리 `harbor.p03.local:5000` (평문 HTTP): `iiot/edge-config/{엣지 소문자}:current`와 서명 태그. 공통 번들 `iiot/edge-bundle:{ring}`은 P3 CI나 `bundlectl`이 올린다 |
| Kafka (P5) | 접속 패키지 JSON을 콘솔 D1의 3단계(`POST /api/kafka/package`)로 가져온다. 브리지 주체는 `bridge-{site}`(인증서 CN), 컨슈머 그룹 `bridge-{site}`, 토픽은 미리 만들어져 있어야 한다 (브리지는 토픽을 만들지 않고 describe로 기다린다) |

통합에서 바꿔 끼울 것: `--stubs` 없이 설치하고, 접속 패키지(`auth: mtls`, `kafka-d01.hhi.local:9093`)를 올린다. 브리지 컨테이너가 Kafka의 DNS 이름을 풀 수 있게 네트워크를 붙인다.

## 6. 수용 기준

"확인"은 2026-11-30에 `testkit/smoke/smoke.sh`를 단독 스택(스텁 Kafka, 엣지 스텁 2대 × 장치 2 × 태그 20, 어댑터 포함)으로 돌린 결과다 (PASS 45, FAIL 0).

| # | 시험 | 구현 | 확인 |
|---|---|---|---|
| S4-01 | Compose 설치 후 마법사 | 예 | 확인. 이미지가 있는 상태에서 설치부터 마법사 끝까지 44초, 6단계 중 실패 0 (PKI는 개발 CA라 경고, 미러는 링 태그가 없어 경고) |
| S4-02 | Sparkplug TCK host profile, 라우팅·헤더 | 라우팅·헤더만 | 라우팅·헤더는 단위 시험과 Kafka 레코드로 확인. TCK는 돌리지 않았다 |
| S4-03 | 다른 엣지 토픽에 발행 | 예 | 확인. PUBACK 거부, 콘솔에 ACL 거부 목록과 `ACL_DENY` 경보 |
| S4-04 | DCMD 발행 | 예 | 확인. 거부 |
| S4-05 | 브리지 액티브 강제 종료 | 아니오 (Kubernetes) | — |
| S4-06 | Kafka 연결 차단 | 예 | 확인(스텁 Kafka를 pause). 5.9초에 STATE offline(0.5초 폴링 포함), 재개 10.6초 뒤 online, 브리지 큐 드롭 0. "유실 0"을 레코드 수로 맞춰 보지는 않았다 |
| S4-07 | seq 누락 주입 | 예 | 확인. 누락 2회에 Rebirth 1회 |
| S4-08 | BIRTH 수신 | 예 | 확인. NBIRTH는 `iiot.device.birth`·lifecycle, DBIRTH는 `iiot.raw`·`iiot.device.birth`·lifecycle |
| S4-09 | 50대 × 5,000태그 × 1초 | 도구만 | 미확인 |
| S4-10 | 50대 동시 재접속과 5배 재전송 | 도구만 (`/stub/storm`) | 미확인 |
| S4-11 | 등록: 정상·만료·ID 불일치 | 예 | 확인. 200 / 401 / 403 (+ 재사용 401, 유효 인증서 있음 409), curl + openssl |
| S4-12 | 폐기된 인증서로 갱신 | 예 | 확인. 403 |
| S4-13 | 등록 → 토큰 → 게시 → C15 등록 | 사이트 쪽만 | 등록·토큰·게시와 서명 태그까지 확인, `iiot/bundlectl:dev verify`도 통과. 실제 C15와는 붙여 보지 않았다 |
| S4-14 | ext 리스너: 접두어 밖 발행, 구독 | 예 | 확인. 구독 거부, 발행은 mountpoint로 접두어 안에 갇힘, 잘못된 계정 거부 |
| S4-15 | 예외 어댑터 | 예 | 확인. `EXT-LORA01-01`의 DBIRTH·DDATA가 `iiot.raw`에 도착 |
| S4-16 | 콘솔 역할 | 예 | 확인. viewer의 변경 403, 거부된 시도와 변경 동작이 감사 기록에 남음 |

화면(D1–D10)은 이미지 빌드와 타입 검사까지만 했다. 브라우저에서 눌러 보지 않았다.

## 7. 개발 환경에서 대신한 것

| 운영 기준 | 여기서는 |
|---|---|
| Keycloak OIDC | 설정 파일 사용자 3명과 세션 로그인 |
| EMQX Enterprise | `emqx/emqx:5.8.3`. 라이선스·클러스터 항목은 `emqx.conf.tmpl`에 주석으로 |
| Harbor 미러 | `registry:2`. 상위 복제가 없어 D8의 "복제 재시도"는 미러 상태를 다시 읽기만 한다 |
| 사내 PKI | C20 개발 모드 (개발 CA) |
| Helm, 브리지 active-standby | 없음. `LeaderElector`는 항상 리더, `/admin/failover`는 409 |

## 8. 하지 않은 것

- Helm 설치, 브리지 이중화(S4-05), Sparkplug TCK, 성능·버스트 시험(S4-09, S4-10).
- NTP(chrony)와 로그 수집기(Loki 게이트웨이): Compose에 넣지 않았다. 운영 설치에서는 DMZ에 chrony 2대와 Loki 게이트웨이 1대를 두고, 각 컨테이너의 표준 출력을 수집기로 보낸다. 사전 점검의 "시각 동기"는 레지스트리 응답의 Date 헤더와 초 단위로 비교하는 정도다.
- 사내 PKI 연동(`ra.mode: pki`)은 가정한 REST 계약으로 구현만 했다. 폐기 요청을 PKI로 넘기는 것도 없다 (콘솔 DB에 폐기를 기록해 C20이 갱신을 거부하고, 브로커 접속을 끊는 데까지).
- 브로커는 인증서 폐기(CRL·OCSP)를 보지 않는다. 폐기된 인증서도 만료 전에는 8883에 다시 붙을 수 있다.
- C20은 콘솔 DB에 기록이 없는 인증서(예: dev-pki 스크립트가 만든 `WELD-EDGE-012`)의 갱신을, 엣지가 등록되어 있으면 받아 준다.
- 마법사 3단계의 "쓰기·읽기 권한 확인"은 브리지가 패키지의 토픽을 describe 하는 것까지다. 실제 쓰기는 6단계에서 확인된다. mTLS Kafka(P5)와는 붙여 보지 않았다 (`auth: mtls` 설정은 단위 시험만).
- 엣지별 "발행률 한도 도달" 경보는 EMQX 오픈소스에서 맞는 지표를 찾지 못해 사실상 비어 있다.
- D8의 복제 상태·복제 재시도는 미러를 다시 읽는 것뿐이다 (`registry:2`에 복제 기능이 없다).
- 콘솔은 등록되지 않은 엣지(스텁, 가상 엣지)도 브리지가 본 대로 목록에 보여 준다 (`UNREGISTERED`, `VIRTUAL`).
- 어댑터의 스풀 볼륨은 컨테이너 사용자가 쓸 수 없으면 임시 디렉터리로 물러난다 (Compose의 이름 있는 볼륨이 root 소유라 지금은 그렇게 돈다).
- Compose 파일 위치는 CONVENTIONS §3의 `deploy/`가 아니라 스펙의 설치 패키지 구조대로 `install/compose/`다.

## 9. 계약 라이브러리에 올릴 후보

- OCI 미디어 타입과 서명 형식 상수, simple signing payload 생성·검증 (`console/api/.../OciPublisher`).
- `ext/v1/` 네임스페이스 토픽 도우미 (`ext-adapter/.../ExtTopics`).
- 접속 패키지 검증 (`bridge/.../KafkaConnection.validate`, 콘솔 `WizardService.validatePackage`에 같은 규칙이 두 번 있다).
- `_sys/*` → health JSON 변환 (`bridge/.../Routing.health`), 등록 토큰 해시 규칙(SHA-256 hex), `edge_node_id` 형식 정규식(`{부서}-EDGE-{3자리}`).
- `Topics.Sparkplug.device(…, DCMD, …)`가 DCMD 토픽을 만들어 준다. 금지 토픽이면 막는 편이 낫다.
