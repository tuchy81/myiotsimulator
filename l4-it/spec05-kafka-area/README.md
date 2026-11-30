# 스펙 05. 사업부 Kafka 영역과 Kafka 콘솔 (P5)

기준 문서: `docs/specs-v1.0/iiot-spec-05-it-kafka-v1.0.md`, 스펙 00 §6 (IF-4), 아키텍처 §9.1·§11.3, `build-support/CONVENTIONS.md`.
1차 개발은 Docker Compose 환경이다. Strimzi(Helm) 설치는 만들지 않았다.

## 1. 구성

```
catalog/
  topics.yaml               토픽 카탈로그 (스펙 05 §4 그대로)
  acls.yaml                 계정·ACL 카탈로그 (운영 기준. dev-test 없음)
  acls.dev.yaml             개발 덧씌움: dev-test 계정, 허브 stub 용 c09-ingest 확장
  acls.dev-plaintext.yaml   개발용 PLAINTEXT 리스너를 켰을 때만 쓰는 덧씌움 (읽기 전용 ANONYMOUS)
install/
  kafka-area.yaml           설치 설정 (스펙 05 §3.2) — 단일 노드 변형 (기본)
  kafka-area.3node.yaml     3노드 변형 (RF=3, min.insync.replicas=2)
  iiot-kafka                설치 도구: ./iiot-kafka install -f kafka-area.yaml
  compose/                  compose 프로젝트 iiot-kafka
    compose.yaml              콘솔 API·화면, PostgreSQL, 시험 키트(tools), 스키마 레지스트리(schema, 선택)
    kafka.single.yaml         Kafka 단일 노드 (KRaft 겸용)
    kafka.3node.yaml          Kafka 3노드 (KRaft 겸용 노드 3개)
    kafka.dev-plaintext.yaml  개발용 PLAINTEXT 리스너 (기본 설치에 포함하지 않음)
    kafka/start-kafka.sh      클러스터 기준(§3.3)을 server.properties 로 만드는 시작 스크립트
  test/
    smoke-test.sh             수용 기준 연기 시험 (단일 노드). 올리기 → 확인 → down -v
    failover-test.sh          S5-06 브로커 1대 중단 시험 (3노드)
catalog-core/               Gradle 모듈. 카탈로그·ACL 모델, 차이 계산, 운영 규칙(S5-12), 사이트 코드 검사,
                            접속 패키지, 클러스터 조회/적용(AdminClient), PEM mTLS 설정
console/api/                Kafka 콘솔 API (Spring Boot 3, AdminClient, Flyway/PostgreSQL, Springdoc)
console/ui/                 Kafka 콘솔 화면 (Vue 3 + TS + Vite + vue-router + pinia + Element Plus), K1–K10
testkit/                    시험 키트: raw-gen, cmd-pub, catalog-check (이미지 iiot/kafka-testkit:dev)
```

| 이미지 | 내용 | 메모리 한도 |
|---|---|---|
| `apache/kafka:3.9.0` | Kafka (KRaft) | 768MB (힙 384MB, 설정으로 512MB 까지) |
| `iiot/kafka-console-api:dev` | 콘솔 API | 384MB |
| `iiot/kafka-console-ui:dev` | 콘솔 화면 (nginx, `/api/` → kafka-console-api:8080) | 64MB |
| `postgres:16-alpine` | 콘솔 DB (사이트, 적용 이력, 감사 기록, 경보) | 192MB |
| `iiot/kafka-testkit:dev` | 시험 키트 (profile `tools`) | 256MB |
| `apicurio/apicurio-registry-mem:2.6.5.Final` | 스키마 레지스트리 (profile `schema`, 선택) | 384MB |

호스트 포트: 9093 (Kafka TLS+mTLS), 3002 (콘솔 화면), 19092 (개발용 PLAINTEXT, 기본 꺼짐).

## 2. 설치와 실행

개발 PKI 가 먼저 있어야 한다: `docker compose -f shared/dev-pki/compose.yaml run --rm pki-init`.

```bash
cd l4-it/spec05-kafka-area/install
# 단일 노드 (기본). --apply 는 올라온 뒤 마법사의 '카탈로그 적용'까지 한다
flock /tmp/iiot-docker.lock ./iiot-kafka install -f kafka-area.yaml --apply
# 3노드
flock /tmp/iiot-docker.lock ./iiot-kafka install -f kafka-area.3node.yaml --apply

./iiot-kafka status
./iiot-kafka onboard HHI-D01-P03 -o /tmp/kafka-connection-HHI-D01-P03.json   # 사이트 온보딩 + 접속 패키지
./iiot-kafka check --overlay acls.dev.yaml                                    # 카탈로그 검사기 (차이 있으면 종료 코드 1)
./iiot-kafka testkit raw-gen --sites HHI-D01-P03 --edges 2 --tags 20 --duration-s 30
./iiot-kafka down -v
```

- 콘솔: http://localhost:3002 — `admin/admin`, `operator/operator`, `viewer/viewer` (Keycloak 대신 설정 파일 사용자. CONVENTIONS §6).
- 첫 설치 뒤 화면의 **설치 점검(K1)** 에서 "카탈로그 적용"을 누르면 공용 토픽 8개와 계정·ACL 이 만들어진다 (`--apply` 가 같은 일을 한다).
- `iiot-kafka` 는 `kafka-area.yaml` 을 읽어 `compose/.env` 를 만들고 변형 파일을 고른다. 콘솔도 같은 파일을 읽어 기준(브로커 수, RF, min.insync, 사업부 코드, 부트스트랩)으로 쓴다.
- API 문서: http://localhost:3002/api/swagger-ui (OpenAPI: `/api/docs`).

### `kafka-area.yaml` 의 `dev:` 블록 (Compose 전용 확장)

| 키 | 기본 | 내용 |
|---|---|---|
| `pkiDir` | `../../../shared/dev-pki/out` | `ca.crt`, `kafka/`, `kafka-clients/` 가 있는 곳 |
| `kafkaHeapMb` | 384 | 브로커 힙 (512 이하만 허용) |
| `consoleUiPort` | 3002 | 콘솔 화면 호스트 포트 |
| `devOverlay` | true | `catalog/acls.dev.yaml` 을 합친다. 운영은 false |
| `plaintextListener` | false | 호스트 `127.0.0.1:19092` PLAINTEXT 리스너 (단일 노드만) |
| `schemaRegistry` | false | Apicurio Registry 를 함께 띄운다 |

## 3. 클러스터 기준 (스펙 05 §3.3) — `install/compose/kafka/start-kafka.sh`

| 기준 | 구현 |
|---|---|
| 리스너 TLS | `CLIENT`(9093), `INTERNAL`(9092, 브로커 간), `CONTROLLER`(9094) 모두 SSL. `ssl.client.auth=required` (mTLS) |
| 주체 | 인증서 CN (`ssl.principal.mapping.rules=RULE:^.*CN=([^,]+).*$/$1/,DEFAULT`) → `User:bridge-HHI-D01-P03` |
| 인가 | `StandardAuthorizer`, `allow.everyone.if.no.acl.found=false`, `super.users=User:iiot-kafka-admin;User:kafka` (kafka = 브로커 서버 인증서의 CN) |
| 토픽 자동 생성 | `auto.create.topics.enable=false` |
| 복제 | 단일 노드 RF=1 / min.insync=1, 3노드 RF=3 / min.insync=2 (`kafka-area.yaml` 의 `cluster.defaults`) |
| DNS | 네트워크 `iiot-it` 에서 별칭 `kafka-d01.hhi.local` |

개발 PKI 의 PEM(PKCS#8 키)을 그대로 쓴다. 브로커는 키와 인증서를 한 파일로 이어 붙여 PEM 키스토어로, 클라이언트는 `ssl.keystore.key` / `ssl.keystore.certificate.chain` 에 PEM 문자열을 넣는다 (`catalog-core` 의 `KafkaTls`).

**개발용 PLAINTEXT 리스너에 대한 결정**: 기본은 꺼져 있다. `dev.plaintextListener: true` 일 때만 `DEV://:19092` 를 열고 호스트의 `127.0.0.1:19092` 에만 게시한다. 이 리스너의 주체는 `User:ANONYMOUS` 이고 super user 가 아니며, `acls.dev-plaintext.yaml` 의 읽기 권한(`describe *`, `read iiot.*`, 그룹 `dev-*`)만 가진다. 켜면 설치 점검(K1)에 "평문 리스너 있음"이 권고 미충족으로 나온다. 3노드 변형에서는 켤 수 없다.

호스트에서 9093 에 붙으려면 `/etc/hosts` 에 `127.0.0.1 kafka-d01.hhi.local` 을 넣는다 (브로커가 그 이름을 알려 준다).

## 4. 카탈로그와 ACL

- `catalog/topics.yaml` 은 스펙 05 §4 그대로다. 공용 8개, 사이트별 7개. 읽을 때 계약 라이브러리의 `KafkaTopics` 에 없는 이름이면 거부한다.
- `catalog/acls.yaml` 은 스펙 05 §5 의 네 주체에 **`groups:`** 를 더했다 (스펙 발췌에는 2차 서비스의 컨슈머 그룹이 없어서, 기본 거부에서는 읽을 수 없다): `c09-ingest` → `c09-*`, `c10-command` → `c10-*`.

카탈로그 표기 → Kafka ACL (모두 ALLOW, host `*`)

| 표기 | ACL |
|---|---|
| `write: [T]` | Topic `T` WRITE + Cluster `kafka-cluster` IDEMPOTENT_WRITE (프로듀서 요구 `acks=all`, idempotence) |
| `read: [T]` | Topic `T` READ |
| `describe: [T]` | Topic `T` DESCRIBE, DESCRIBE_CONFIGS. `"*"` 이면 Group `*` DESCRIBE, Cluster DESCRIBE 도 |
| `group: G`, `groups: [G…]` | Group `G` READ |
| 이름 끝의 `*` | PREFIXED (예: `iiot.raw.*` → 접두어 `iiot.raw.`). `*` 하나만 쓰면 LITERAL `*` |

READ·WRITE 는 Kafka 에서 DESCRIBE 를 포함하므로 따로 넣지 않는다.

| 주체 (= 인증서 CN) | 쓰기 | 읽기 | 컨슈머 그룹 | 비고 |
|---|---|---|---|---|
| `bridge-{site}` | `iiot.raw.{site}`, `iiot.device.birth.{site}`, `iiot.device.lifecycle`, `iiot.device.health`, `iiot.cmd.result`, `iiot.device.shadow.reported` | `iiot.cmd.request.{site}`, `iiot.device.shadow.desired.{site}` | `bridge-{site}` | 사이트 온보딩 때 생성. ACL 10건 (IdempotentWrite 포함) |
| `c09-ingest` | `iiot.std.*`, `iiot.unmapped.*`, `iiot.dlq.*` | `iiot.raw.*`, `iiot.device.birth.*`, `iiot.registry.change` | `c09-*` | 개발 덧씌움에서 넓어진다 (아래) |
| `c10-command` | `iiot.cmd.request.*`, `iiot.cmd.audit` | `iiot.cmd.result`, `iiot.device.state` | `c10-*` | `iiot.cmd.request.*` 쓰기는 이 주체만 (MUST) |
| `kafka-console` | 없음 | `iiot.*` (+ describe `*`) | 없음 (assign 으로만 읽음) | 레코드 뷰어용 |
| `iiot-kafka-admin` | super user | | | 콘솔의 관리 동작용. 카탈로그에 없음 |

개발 덧씌움 `acls.dev.yaml` (운영 설치에서는 읽지 않는다)

| 주체 | 더해지는 권한 |
|---|---|
| `dev-test` | 쓰기 `iiot.cmd.request.*`, `iiot.raw.*`, `iiot.device.birth.*`, `iiot.device.lifecycle`, `iiot.device.health` (명령 시험 발행기, 여러 사이트를 흉내 내는 raw 생성기) |
| `c09-ingest` | 읽기 `iiot.std.*`, `iiot.unmapped.*`, `iiot.device.lifecycle`, `iiot.device.health` / 쓰기 `iiot.uns.state`, `iiot.device.state` / 그룹 `c12-*`, `c14-*`, `c16-*`, `c18-*` — 허브 stub 이 인증서 하나(`c09-ingest`)로 C09·C12·C14·C16·C18 자리를 대신할 수 있게 한 것 |

콘솔은 관리 동작(토픽·ACL 생성, 조회)에 `iiot-kafka-admin` 인증서의 AdminClient 를, 레코드 읽기에 `kafka-console` 인증서의 컨슈머(그룹 없음, 커밋 없음)를 쓴다. 콘솔에는 프로듀서가 없다 (단위 테스트 `consoleHasNoProducerCodePath` 가 소스를 검사한다).

## 5. 콘솔 화면과 API

| # | 화면 | 최소 역할 | API |
|---|---|---|---|
| K1 | 설치 점검 (마법사) | admin | `GET /api/install/check`, `POST /api/install/apply` |
| K2 | 대시보드 | viewer | `GET /api/overview` |
| K3 | 토픽 카탈로그 | admin | `GET /api/catalog/diff`, `POST /api/catalog/apply`, `GET /api/catalog/partitions/impact`, `POST /api/catalog/partitions`, `GET /api/catalog/history`, `POST /api/catalog/reload` |
| K4 | 사이트 온보딩 | operator | `GET /api/sites`, `GET /api/sites/{site}`, `POST /api/sites`, `GET /api/sites/{site}/package`, `POST /api/sites/{site}/stop`, `POST /api/sites/{site}/resume` |
| K5 | 계정·ACL | admin | `GET /api/acls`, `GET /api/acls/diff`, `POST /api/acls/apply` |
| K6 | 컨슈머 그룹 | viewer | `GET /api/groups`, `GET /api/groups/{id}/lag` |
| K7 | 레코드 뷰어 | operator | `GET /api/records`, `GET /api/records/export` |
| K8 | DLQ·미매핑 | operator | `GET /api/dlq/summary`, `GET /api/unmapped/summary` |
| K9 | 스키마 | viewer (동기화 재시도는 operator) | `GET /api/schemas`, `POST /api/schemas/sync` |
| K10 | 경보·감사 | viewer (확인 처리는 operator) | `GET /api/alerts`, `POST /api/alerts/{id}/ack`, `POST /api/alerts/evaluate`, `GET /api/audit` |
| | 공통 | | `POST /api/auth/login`, `POST /api/auth/logout`, `GET /api/auth/me`, `GET /api/topics`, `GET /api/topics/{name}` |

- 역할 규칙은 `console/api/.../auth/RoleRules.java` 한 곳에 있다. viewer 는 어떤 변경도 할 수 없다. 스펙 표는 K10 의 "경보 확인 처리"를 viewer 화면에 두었지만, S5-11("viewer 는 변경 불가")과 맞추려고 확인 처리는 operator 이상으로 했다.
- 변경 동작과 내보내기, 권한 밖의 변경 시도는 모두 `audit_log` 에 남는다 (동작: `INSTALL_APPLY`, `CATALOG_APPLY`, `ACL_APPLY`, `PARTITION_INCREASE`, `CATALOG_RELOAD`, `SITE_ONBOARD`, `SITE_STOP`, `SITE_RESUME`, `PACKAGE_EXPORT`, `RECORDS_EXPORT`, `ALERT_ACK`, `ALERT_EVALUATE`, `SCHEMA_SYNC`, `DENIED`, 실패한 `LOGIN`).

동작 요약

- **카탈로그 차이 (K3)**: `MISSING`(없음), `CONFIG_DIFF`(설정 다름: `cleanup.policy`, `retention.ms`), `PARTITION_INCREASE`(실제가 적음), `PARTITION_EXCEEDS`(실제가 많음), `RF_DIFF`, `EXTRA`(카탈로그 밖). 적용은 없는 토픽 생성과 설정 맞춤만 한다. 파티션 증가는 영향(키 재분배, compact 토픽의 중복, 되돌릴 수 없음)을 보여 주고 `confirm=true` 가 있어야 한다 (없으면 409). 카탈로그 밖 토픽은 지우지 않는다. `__` 로 시작하는 내부 토픽은 비교하지 않는다.
- **사이트 온보딩 (K4)**: 사이트 코드 형식 `^[A-Z][A-Z0-9]{1,7}-[A-Z][0-9]{2}-[A-Z][0-9]{2,3}$` 과 사업부 코드 일치(`kafka-area.yaml` 의 `division`)를 검사한다. 토픽 7개와 `bridge-{site}` ACL 10건을 만든다. 다시 불러도 안전하다. 중지는 ACL 을 거두고 토픽은 남긴다. 상태: 대기(첫 레코드 전) → 수신 중 → 무수신(마지막 수신 뒤 5분) / 중지. 수신 여부와 마지막 수신 시각은 `iiot.raw.{site}` 의 끝 오프셋과 최대 타임스탬프로 5초마다 본다.
- **컨슈머 랙 (K6)**: 건수 = 끝 오프셋 − 커밋. 초 = 지금 − (그룹이 다음에 읽을 레코드의 시각). 밀린 파티션에서 그 레코드 한 건을 읽어 구한다 (그룹당 랙이 큰 24개 파티션까지). 30초마다 표본을 쌓아 추세를 보여 준다 (메모리, 2시간).
- **레코드 뷰어 (K7)**: 조건 없음(가장 최근), 오프셋(파티션 필요), 시간 범위, key(포함 일치). **500건, 1시간을 넘으면 줄이지 않고 400 으로 거부한다.** raw 는 같은 key 의 최신 BIRTH 를 `iiot.device.birth.{site}` 에서 찾아 alias 를 이름으로 바꾸고(`nameFromBirth`), 헤더와 수집 지연(`brokerRecvTs` − 메트릭 timestamp)을 보여 준다. `iiot.std.*` 는 StdRecord, `iiot.cmd.request.*` 는 JWS 헤더·클레임(서명 검증 없음)으로 푼다. 내보내기는 JSON·CSV.
- **경보 (K10, §6.4)**: 30초마다 평가. 복제 부족(1개 이상 5분 지속), 브로커 중단, 디스크 70% 초과(브로커 로그 디렉터리 볼륨 사용률), 컨슈머 랙 60초 초과, 사이트 무수신(`iiot.device.health` 5분, 한 번이라도 수신한 사이트만), DLQ·미매핑 비율(5분 창 1%), 카탈로그 차이(토픽·ACL 각각 1건 이상), 클러스터 연결 실패.
- **스키마 (K9)**: `shared/spec00-contract/schemas` 가 아직 비어 있어서, 계약 라이브러리의 페이로드 레코드(Lifecycle, Health, StdRecord, CommandClaims, CmdAck, ConnectionPackage)에서 구조를 뽑고 Sparkplug B proto 디스크립터를 함께 보여 준다. 디렉터리에 파일이 생기면 그것도 나온다. Apicurio 는 선택이고(`dev.schemaRegistry: true`), 켜면 "동기화 재시도"가 묶음 스키마를 올린다. 그룹 원본(`schemaRegistry.upstream`)과의 복제는 하지 않는다.

## 6. 시험 키트 (`testkit/`)

```bash
# raw 생성기: 브리지처럼 iiot.raw / birth / lifecycle / health 에 쓴다 (기본 인증서 = bridge-HHI-D01-P03)
./iiot-kafka testkit raw-gen --sites HHI-D01-P03 --edges 2 --devices 1 --tags 20 --period-ms 1000 --duration-s 30
# 인증서 하나로 여러 사이트: dev-test 인증서 (개발 덧씌움이 있어야 한다)
./iiot-kafka testkit raw-gen --sites HHI-D01-P03,HHI-D01-P04 --cert /pki/kafka-clients/dev-test/client.crt --key /pki/kafka-clients/dev-test/client.key
# 명령 시험 발행기 (개발 전용, --dev 필수): cmd-sign-2026q4.key 로 서명해 dev-test 계정으로 쓴다
./iiot-kafka testkit cmd-pub --dev --site HHI-D01-P03 --edge WELD-EDGE-012 --device PLC-03 --tag weld/current_sp --value 245.0 --value-type Float
# 카탈로그 검사기 (CI 용): 차이 없음 0, 차이 있음 1, 실행 오류 2
./iiot-kafka check --overlay acls.dev.yaml                       # 개발 클러스터
./iiot-kafka testkit catalog-check --offline --production        # 운영 카탈로그 규칙만 (S5-12)
```

- raw 생성기의 레코드: key `edgeNodeId[/deviceId]`, 헤더 9종(스펙 00 §6.2), NBIRTH·DBIRTH 는 birth 토픽(DBIRTH 는 raw 에도), DDATA 는 alias 만 실어 raw 에, lifecycle·health 는 JSON. 프로듀서는 `acks=all`, idempotence, lz4. 끝날 때 보낸 수·확인 수·오류·ack 지연 p50/p95 를 한 줄로 찍고, 오류가 있으면 종료 코드 1.
- 엣지 ID 는 `GEN-EDGE-001…`, 장치는 `PLC-01…`, 태그는 `gen/tag_0001…`.

## 7. 빌드와 시험

```bash
# 단위 테스트 (세 모듈을 한 번에)
flock /tmp/iiot-docker.lock docker build -f build-support/docker/java.Dockerfile --target test \
  --build-arg SPEC_DIR=l4-it/spec05-kafka-area --build-arg "MODULE=catalog-core:test :console:api:test :testkit" .
# 연기 시험 (단일 노드. 올리기 → 확인 → down -v)
flock /tmp/iiot-docker.lock bash l4-it/spec05-kafka-area/install/test/smoke-test.sh
# 브로커 1대 중단 시험 (3노드)
flock /tmp/iiot-docker.lock bash l4-it/spec05-kafka-area/install/test/failover-test.sh
```

단위 테스트: 카탈로그 파일이 스펙 표와 같은지, 차이 계산, ACL 렌더링, S5-12 규칙, 사이트 코드, 접속 패키지 내용, `kafka-area.yaml` 해석(`catalog-core`) / 레코드 뷰어 한도, alias 해석, 디코더, 역할 규칙, 콘솔에 프로듀서 없음(`console:api`) / 생성기 레코드 형식(`testkit`).

## 8. 수용 기준 (스펙 05 §8)

확인 방법: 단위 테스트(Docker, 26개: catalog-core 14, console:api 8, testkit 4), `install/test/smoke-test.sh`(단일 노드, 확인 항목 69개 모두 통과), `install/test/failover-test.sh`(3노드, 11개 모두 통과), 헤드리스 Chromium 으로 화면 K1–K10 을 실제 데이터로 열어 보기(콘솔 오류 없음, viewer 는 K2·K6·K9·K10 만 보임). 화면의 버튼 동작(적용, 추가, 중지 등)은 화면에서 눌러 보지 않았고 같은 API 를 연기 시험이 부른다.

| # | 시험 | 구현 | 확인 | 근거 |
|---|---|---|---|---|
| S5-01 | Compose 설치 후 마법사 → 카탈로그 적용, 차이 0건, 20분 이내 | 예 | **확인** | 설치 점검 MUST 0건 미충족, 토픽 8·ACL 35건 적용 뒤 차이 0건. 이미지가 있을 때 설치부터 67초 (이미지 빌드는 따로 몇 분) |
| S5-02 | 사이트 온보딩: 토픽 7개, 계정·ACL, 접속 패키지 | 예 | **확인** | `HHI-D01-P03`: 토픽 7/7, ACL 10/10, 패키지 필드와 `caCert` 지문이 개발 CA 와 같음 |
| S5-03 | 접속 패키지로 P4 브리지 연결 → "수신 중" | 예 | **일부 확인** | 브리지 인증서(`bridge-HHI-D01-P03`)를 쓰는 raw 생성기로 첫 레코드 뒤 "대기" → "수신 중" 확인. 실제 P4 브리지와의 연결은 통합 시험에서 한다 |
| S5-04 | `bridge-A` 계정으로 사이트 B 토픽에 쓰기 → 거부 | 예 | **확인** | `TopicAuthorizationException`. 반대 방향과, 임시 발급한 `bridge-HHI-D01-P04` 인증서의 자기 토픽 쓰기(대조)도 확인 |
| S5-05 | 카탈로그에 없는 토픽을 손으로 생성 → K3 차이, 경보 | 예 | **확인** | `manual.test` 가 `EXTRA` 로 표시, `CATALOG_DRIFT` 경보, 검사기 종료 코드 1. 지우면 경보 해소 |
| S5-06 | 브로커 1대 중단 → 발행·소비 지속, 복제 부족 경보 | 예 | **일부 확인** | 3노드(RF=3, min.insync=2)에서 생성기 실행 중 `kafka-3` 중단: 424건 모두 ack(오류 0), 레코드 조회 지속, 복제 부족 96개·오프라인 0 표시, `BROKER_DOWN` 경보. 복제 부족 경보는 "5분 지속" 조건이라 기다려 보지 않았다 |
| S5-07 | 최악 부하 12.5MB/초, 1시간 | 생성기만 | **미확인** | 개발 PC(8GB)에서는 돌리지 않았다 (CONVENTIONS §6). 생성기는 `--edges 50 --tags 5000 --period-ms 1000` 으로 같은 모양의 부하를 만들 수 있고 유실·p95 를 찍는다 |
| S5-08 | 레코드 뷰어 raw 조회: alias → 이름, 수집 지연 | 예 | **확인** | DDATA 의 alias 1 → `gen/tag_0001` (`nameFromBirth=true`), `collectDelayMs` 표시, 헤더 9종 |
| S5-09 | 범위 초과 조회 거부 (500건, 1시간) | 예 | **확인** | 501건 → 400 `LIMIT_EXCEEDED`, 2시간 → 400 `RANGE_EXCEEDED` |
| S5-10 | compact 토픽(birth): 같은 key 의 최신 1건 유지 | 설정 | **일부 확인** | 토픽 설정 `cleanup.policy=compact` 와, 뷰어가 같은 key 의 최신 BIRTH 를 쓰는 것만 확인. 실제 압축(세그먼트가 닫힌 뒤 일어남)은 기다려 보지 않았다 |
| S5-11 | viewer 는 변경 불가, 변경 동작은 감사 기록 | 예 | **확인** | viewer 의 POST 는 403, 화면 메뉴도 K2·K6·K9·K10 만. 감사 기록에 변경 동작 8종과 거부된 시도 4건 |
| S5-12 | 운영 카탈로그: `dev-test` 없음, `iiot.cmd.request.*` 쓰기는 C10 만 | 예 | **확인** | 단위 테스트 + `catalog-check --offline --production` 통과. 덧씌움을 합치면 위반 2건으로 잡힘. `kafka-console`·`bridge` 인증서로 `iiot.cmd.request.*` 쓰기는 거부 |

그 밖에 확인한 것: 컨슈머 그룹 랙(건수·초)과 `CONSUMER_LAG` 경보, 사이트 중지 뒤 그 브리지 인증서의 쓰기 거부, 명령 시험 발행기(`dev-test`)가 쓴 JWS 를 뷰어가 헤더·클레임으로 표시, 설치 도구의 `install --apply`·`onboard -o`·`down -v`.

## 9. 다른 파트가 기대는 것

- **붙는 방법**: 외부 네트워크 `iiot-it` (compose `networks: { it: { name: iiot-it, external: true } }`), 부트스트랩 `kafka-d01.hhi.local:9093`, TLS + mTLS. 인증서는 `shared/dev-pki/out` (`ca.crt`, 자기 `client.{crt,key}`). 환경변수 `IIOT_KAFKA_NETWORK` 로 네트워크 이름을 바꿀 수 있다.
- **브리지 (스펙 04)**: 인증서 CN `bridge-HHI-D01-P03`, 컨슈머 그룹 `bridge-{site}`, 프로듀서 `acks=all` + idempotence + lz4 (IdempotentWrite ACL 포함). 사이트를 온보딩해야 토픽과 ACL 이 생긴다. 트랜잭션은 허용하지 않는다 (TransactionalId ACL 없음).
- **허브 stub**: 인증서 `c09-ingest` 하나로 된다 (개발 덧씌움 기준). 그룹 이름은 `c09-`, `c12-`, `c14-`, `c16-`, `c18-` 로 시작해야 한다. 사이트별 토픽은 사이트를 온보딩한 뒤에 생긴다 (자동 생성 없음).
- **스크립트로 온보딩** (콘솔 API, 세션 쿠키):

```bash
API=http://kafka-console-api:8080        # iiot-it 네트워크 안. 호스트에서는 http://localhost:3002
curl -fsS -c /tmp/jar -H 'Content-Type: application/json' -d '{"username":"admin","password":"admin"}' $API/api/auth/login
curl -fsS -b /tmp/jar -X POST $API/api/install/apply                                    # 카탈로그 적용 (멱등)
curl -fsS -b /tmp/jar -H 'Content-Type: application/json' -d '{"site":"HHI-D01-P03"}' $API/api/sites   # 온보딩 (멱등)
curl -fsS -b /tmp/jar $API/api/sites/HHI-D01-P03/package -o kafka-connection.json       # 접속 패키지 (스펙 00 §6.5)
```

  같은 일을 `install/iiot-kafka install -f … --apply` 와 `install/iiot-kafka onboard HHI-D01-P03 -o 파일` 이 한다.

## 10. 하지 않은 것, 스펙과 다른 것

- Kubernetes(Strimzi, Helm) 설치, MirrorMaker 2, Kafka Connect — 만들지 않았다 (CONVENTIONS §6, 스펙 05 §1 제외 항목).
- Keycloak OIDC — 설정 파일 사용자와 세션 로그인으로 대신했다.
- JMX exporter, 랙 수집기, Prometheus — 두지 않았다. 대시보드 수치는 콘솔이 AdminClient 로 계산한다. 초당 유입의 바이트는 로그 디렉터리 크기 증가분이라 압축 뒤 크기이고, 보존 삭제가 끼면 0 으로 나온다. 콘솔 자신의 지표는 `/actuator/prometheus`.
- 3노드 변형은 "컨트롤러 3 + 브로커 3" 이 아니라 겸용 노드 3개다. 컨트롤러 리스너(9094)도 평문이 아니라 mTLS 다.
- `kafka-area.yaml`: `auth.mode: oauthbearer`, `auth.caFile`, `console.oidcIssuer`, `cluster.storageGbPerBroker` 는 읽기만 하고 쓰지 않는다. `dev:` 블록은 스펙에 없는 확장이다.
- `acls.yaml` 의 `groups:` 는 스펙 발췌에 없는 확장이다 (§4 참고).
- K10 의 경보 확인 처리는 operator 이상 (§5 참고).
- 스키마 레지스트리는 선택 구성요소이고 Apicurio 프로필은 **실행해 보지 않았다**. 그룹 원본과의 동기화는 없다.
- DLQ·미매핑 화면은 빈 토픽으로만 확인했다 (1차에는 쓰는 주체가 없다). 헤더 `dlqReason`, `sourceMetric`, `edgeNodeId` 로 집계한다. 재처리는 2차.
- 추세(랙, 유입)는 콘솔 메모리에만 있다. 콘솔을 다시 띄우면 비워진다.
- 경보는 화면과 DB 에만 남는다. 외부 통지(메일, 메신저)는 없다. 복제 부족 경보의 5분 지속 조건은 기다려 확인하지 않았다.
- 인증서 발급·폐기는 콘솔이 하지 않는다 (안내만). 다른 사이트의 브리지 인증서는 개발 CA 로 직접 발급해야 한다 (`install/test/smoke-test.sh` 4단계에 예가 있다).
- S5-07 부하 시험과 S5-10 의 실제 압축은 확인하지 않았다.

## 11. 계약 라이브러리에 올릴 후보

| 후보 | 지금 있는 곳 |
|---|---|
| 사이트 코드 형식 검사 `{법인}-{사업부코드}-{위치코드}` | `catalog-core` `SiteCode.FORMAT` |
| 브리지 주체·그룹 이름 `bridge-{site}` | `catalog-core` `SiteCode.bridgePrincipal` |
| Kafka mTLS 클라이언트 설정 (PEM → `ssl.keystore.*`) | `catalog-core` `KafkaTls.clientProps` |
| 접속 패키지 만들기 | `catalog-core` `ConnectionPackages.forSite` |
| 공용 토픽 이름 목록 (`KafkaTopics.SHARED`), 토픽별 key 규칙 | `catalog-core` `TopicCatalog.SHARED_NAMES` |
| Sparkplug alias → 이름 해석, 수집 지연 계산 | `console/api` `AliasResolver` |
| 브리지가 만드는 상향 레코드(헤더 9종) 조립 | `testkit` `RawRecords.record` |
| 2차 서비스의 컨슈머 그룹 접두어 (`c09-`, `c10-`, `c12-`, `c14-`, `c16-`, `c18-`) | `catalog/acls*.yaml` |
