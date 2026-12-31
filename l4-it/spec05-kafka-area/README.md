# 스펙 05. 사업부 Kafka 영역과 Kafka 콘솔 (P5)

기준 문서: `docs/specs-v2.3/iiot-implementation-spec.md`(구현 사양서 v2.4) §7·§2.5 (IF-4), `docs/specs-v2.3/iiot-platform-architecture.md`(아키텍처 v2.5) §8·§9.1, `build-support/CONVENTIONS.md`. 이력: `docs/specs-v1.0/iiot-spec-05-it-kafka-v1.1.md` (아래 "v1.1" 절 번호는 그 문서의 것이다).
1차 개발은 Docker Compose 환경이다. Strimzi(Helm) 설치는 만들지 않았다.

v1.1 에서 더한 것 (운영 보강): 유지보수 계정 `kafka-console-maint` 와 콘솔의 계정 분리(§4), 설정의 원본과 어긋남 검사(§5.1),
Kafka 제공 도구 사용 규칙과 관리자 계정 사용 감지(§5.2), 운영 조작 4종(§5.3), 키 흐름 추적(§5.4), 사이트 폐기, 버전·인증서 만료 표시와 경보,
API 11개, 수용 시험 S5-13–22. v1.0 의 동작과 다른 파트가 쓰는 접점(§9)은 그대로다.

## 1. 구성

```
catalog/
  topics.yaml               토픽 카탈로그 (스펙 05 §4 그대로) — 원본
  sites.yaml                사이트 목록 (콘솔이 만들고 고친다. git 제외) — perSite 토픽과 bridge-{site} 를 펼칠 사이트
  acls.yaml                 계정·ACL 카탈로그 (운영 기준. dev-test 없음) — 원본
  acls.dev.yaml             개발 덧씌움: dev-test 계정, 허브 stub 용 c09-ingest 확장
  acls.dev-plaintext.yaml   개발용 PLAINTEXT 리스너를 켰을 때만 쓰는 덧씌움 (읽기 전용 ANONYMOUS)
install/
  kafka-area.yaml           설치 설정 (스펙 05 §3.2) — 단일 노드 변형 (기본). 클러스터 기준의 원본
  kafka-area.3node.yaml     3노드 변형 (RF=3, min.insync.replicas=2)
  iiot-kafka                설치 도구: ./iiot-kafka install -f kafka-area.yaml
  compose/                  compose 프로젝트 iiot-kafka
    compose.yaml              콘솔 API·화면, PostgreSQL, 시험 키트(tools), 스키마 레지스트리(schema, 선택)
    kafka.single.yaml         Kafka 단일 노드 (KRaft 겸용)
    kafka.3node.yaml          Kafka 3노드 (KRaft 겸용 노드 3개)
    kafka.dev-plaintext.yaml  개발용 PLAINTEXT 리스너 (기본 설치에 포함하지 않음)
    network.subnet.yaml       네트워크 서브넷 지정 (IIOT_KAFKA_SUBNET 을 줬을 때만)
    kafka/start-kafka.sh      클러스터 기준(§3.3)을 server.properties 로 만드는 시작 스크립트. 관리자 계정 사용 로그도 남긴다
  test/
    smoke-test.sh             수용 기준 연기 시험 (단일 노드). 올리기 → 확인 → down -v
    failover-test.sh          S5-06 브로커 1대 중단 시험 (3노드)
catalog-core/               Gradle 모듈. 카탈로그·ACL 모델, 차이 계산(토픽·ACL·클러스터 기준), 운영 규칙(S5-12), 사이트 코드 검사,
                            사이트 목록, topics.yaml 한 줄 고치기, 접속 패키지, 클러스터 조회/적용(AdminClient), PEM mTLS 설정
console/api/                Kafka 콘솔 API (Spring Boot 3, AdminClient, Flyway/PostgreSQL, Springdoc)
  config/KafkaClients         계정 셋의 접속 (읽기 전용 / 운영 조작 / 관리자는 동작하는 동안만)
  drift/                      어긋남 검사(DriftService), 클러스터 기준·버전·인증서 API (ClusterController)
  ops/                        운영 조작: 오프셋 재설정, 레코드 삭제, 폐기 엣지 키 정리(BirthTombstoneWriter), 키 흐름 추적, 확인 토큰
  monitor/                    대시보드, 랙, 경보, 토픽 크기 표본(UsageService), 인증서 만료(CertService), 관리자 계정 사용 감지(AdminUseDetector)
  catalog/ site/ install/ records/ auth/ common/ schema/
console/ui/                 Kafka 콘솔 화면 (Vue 3 + TS + Vite + vue-router + pinia + Element Plus), K1–K10
testkit/                    시험 키트: raw-gen, cmd-pub, catalog-check, jid-check (이미지 iiot/kafka-testkit:dev)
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
볼륨: `kafka-data`(브로커), `console-db`, `kafka-audit`(v1.1. 브로커가 쓰는 관리자 계정 사용 로그. 콘솔 API 가 읽기 전용으로 붙인다. 3노드는 브로커마다 하나).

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
./iiot-kafka help                                                             # 명령 전체 (install render apply onboard check testkit status logs down)
```

명령줄에 없는 것: 사이트 중지·재개·폐기. 승인자 입력과 영향 범위 확인(409 `CONFIRM_REQUIRED` → `confirmToken`)이 있어 콘솔 K4 화면에서 한다. 스크립트로 해야 하면 API(`POST /api/sites/{site}/stop`, `POST /api/sites/{site}/resume`, `DELETE /api/sites/{site}`)를 직접 부른다. 시험 키트 명령(`raw-gen`, `cmd-pub`, `catalog-check`, `jid-check`)은 `./iiot-kafka testkit <명령>` 이고 옵션은 `./iiot-kafka testkit help`.

- 콘솔: http://localhost:3002 — `admin/admin`, `operator/operator`, `viewer/viewer` (Keycloak 대신 설정 파일 사용자. CONVENTIONS §6).
- 첫 설치 뒤 화면의 **설치 점검(K1)** 에서 "카탈로그 적용"을 누르면 공용 토픽 8개와 계정·ACL 이 만들어진다 (`--apply` 가 같은 일을 한다).
- `iiot-kafka` 는 `kafka-area.yaml` 을 읽어 `compose/.env` 를 만들고 변형 파일을 고른다. 콘솔도 같은 파일을 읽어 기준(브로커 수, RF, min.insync, 사업부 코드, 부트스트랩)으로 쓴다.
- v1.1: 콘솔 API 컨테이너는 카탈로그 디렉터리를 **쓰기 가능**으로 붙이고 그 디렉터리의 주인(uid:gid)으로 돈다 (`.env` 의 `CATALOG_DIR`, `CONSOLE_UID`, `CONSOLE_GID`). 콘솔이 원본(`sites.yaml`, `topics.yaml` 의 파티션 수)을 먼저 고치고 클러스터에 적용하기 때문이다 (§5.1). `kafka-area.yaml` 은 콘솔이 고치지 않으므로 읽기 전용으로 붙인다.
- `catalog/sites.yaml` 은 `down -v` 뒤에도 남는다 (원본이므로). 다시 설치하면 거기 적힌 사이트의 토픽과 ACL 이 "없음"으로 나오고 `--apply` 가 만든다. 깨끗이 시작하려면 그 파일을 지운다.
- `install`/`render` 때 받는 환경변수: `IIOT_CATALOG_DIR_HOST`(카탈로그 디렉터리. 시험은 사본을 쓴다), `IIOT_KAFKA_SUBNET`(Docker 기본 주소 풀이 찼을 때. 예 `10.212.5.0/24`), 시험용 주기·기준 `DRIFT_INTERVAL_S` `USAGE_SAMPLE_S` `USAGE_MIN_SAMPLES` `USAGE_MIN_BYTES` `CERT_WARN_DAYS` `RETIRE_IDLE_S` `DECOMMISSION_QUIET_S` `BRIDGE_CERT_PATHS`.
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

콘솔의 v1.1 설정 (compose 의 환경변수, 괄호는 기본값 = 스펙 값): `IIOT_DRIFT_INTERVAL_S`(300) 어긋남 검사 주기, `IIOT_USAGE_SAMPLE_S`(3600)·`IIOT_USAGE_MIN_SAMPLES`(24)·`IIOT_USAGE_MIN_BYTES`(1MB) 토픽 크기 표본과 급증 판단, `IIOT_CERT_WARN_DAYS`(30), `IIOT_BRIDGE_CERT_PATHS`(`/pki/bridge/client.crt`), `IIOT_RETIRE_IDLE_S`(604800 = 7일), `IIOT_DECOMMISSION_QUIET_S`(300), `IIOT_ADMIN_AUDIT_DIR`(`/var/log/iiot-kafka-audit`), `IIOT_ADMIN_USE_HOLD_H`(24), `IIOT_MAINT_CERT`/`IIOT_MAINT_KEY`.

## 3. 클러스터 기준 (스펙 05 §3.3) — `install/compose/kafka/start-kafka.sh`

| 기준 | 구현 |
|---|---|
| 리스너 TLS | `CLIENT`(9093), `INTERNAL`(9092, 브로커 간), `CONTROLLER`(9094) 모두 SSL. `ssl.client.auth=required` (mTLS) |
| 주체 | 인증서 CN (`ssl.principal.mapping.rules=RULE:^.*CN=([^,]+).*$/$1/,DEFAULT`) → `User:bridge-HHI-D01-P03` |
| 인가 | `StandardAuthorizer`, `allow.everyone.if.no.acl.found=false`, `super.users=User:iiot-kafka-admin;User:kafka` (kafka = 브로커 서버 인증서의 CN) |
| 토픽 자동 생성 | `auto.create.topics.enable=false` |
| 복제 | 단일 노드 RF=1 / min.insync=1, 3노드 RF=3 / min.insync=2 (`kafka-area.yaml` 의 `cluster.defaults`) |
| DNS | 네트워크 `iiot-it` 에서 별칭 `kafka-d01.hhi.local` |
| 관리자 계정 사용 로그 (v1.1, §5.2) | `kafka.authorizer.logger=DEBUG` + `User:iiot-kafka-admin` 줄만 `/usr/logs/iiot-admin-use.log` 에 (기본 log4j 설정에 덧붙인다) |

`auto.create.topics.enable` 은 환경변수 `AUTO_CREATE_TOPICS`(compose 의 `KAFKA_AUTO_CREATE_TOPICS`)로 바꿀 수 있게 했다. 기준은 false 이고, 기준에서 벗어난 브로커를 만들어 보는 시험(S5-14)에서만 쓴다.

개발 PKI 의 PEM(PKCS#8 키)을 그대로 쓴다. 브로커는 키와 인증서를 한 파일로 이어 붙여 PEM 키스토어로, 클라이언트는 `ssl.keystore.key` / `ssl.keystore.certificate.chain` 에 PEM 문자열을 넣는다 (`catalog-core` 의 `KafkaTls`).

**개발용 PLAINTEXT 리스너에 대한 결정**: 기본은 꺼져 있다. `dev.plaintextListener: true` 일 때만 `DEV://:19092` 를 열고 호스트의 `127.0.0.1:19092` 에만 게시한다. 이 리스너의 주체는 `User:ANONYMOUS` 이고 super user 가 아니며, `acls.dev-plaintext.yaml` 의 읽기 권한(`describe *`, `read iiot.*`, 그룹 `dev-*`)만 가진다. 켜면 설치 점검(K1)에 "평문 리스너 있음"이 권고 미충족으로 나온다. 3노드 변형에서는 켤 수 없다.

호스트에서 9093 에 붙으려면 `/etc/hosts` 에 `127.0.0.1 kafka-d01.hhi.local` 을 넣는다 (브로커가 그 이름을 알려 준다).

## 4. 카탈로그와 ACL

- `catalog/topics.yaml` 은 스펙 05 §4 그대로다. 공용 8개, 사이트별 **8개** (v2.2: B03 브리지 이중화 리더 선출 토픽 `iiot.bridge.leader.{site}` — 파티션 1, 보존 1시간, delete. INTERFACES-v2.2 §4). 읽을 때 계약 라이브러리의 `KafkaTopics` 에 없는 이름이면 거부한다. `contractVer` 는 `"2.0"` (`kafka-area*.yaml` 도 `"2.0"`, 설치 점검이 `ContractVersion.CURRENT` 와 비교한다).
- `catalog/acls.yaml` 은 스펙 05 §5 의 다섯 주체에 **`groups:`** 를 더했다 (스펙 발췌에는 2차 서비스의 컨슈머 그룹이 없어서, 기본 거부에서는 읽을 수 없다): `c09-ingest` → `c09-*`, `c10-command` → `c10-*`.
- v1.1: `kafka-console-maint` 를 스펙 그대로 넣었다 (`write: iiot.device.birth.*`, `delete: iiot.dlq.*, iiot.unmapped.*`). `kafka-console` 에는 **`cluster: [describeConfigs]`** 하나를 더했다 (아래 "kafka-console 에 더한 권한").

카탈로그 표기 → Kafka ACL (모두 ALLOW, host `*`)

| 표기 | ACL |
|---|---|
| `write: [T]` | Topic `T` WRITE + Cluster `kafka-cluster` IDEMPOTENT_WRITE (프로듀서 요구 `acks=all`, idempotence) |
| `read: [T]` | Topic `T` READ |
| `describe: [T]` | Topic `T` DESCRIBE, DESCRIBE_CONFIGS. `"*"` 이면 Group `*` DESCRIBE, Cluster DESCRIBE 도 |
| `group: G`, `groups: [G…]` | Group `G` READ |
| `delete: [T]` (v1.1) | Topic `T` DELETE (레코드 삭제) |
| `cluster: [describe \| describeConfigs]` (v1.1) | Cluster `kafka-cluster` DESCRIBE / DESCRIBE_CONFIGS. 읽기 동작만 적을 수 있다 (다른 값은 파일을 읽을 때 거부) |
| 이름 끝의 `*` | PREFIXED (예: `iiot.raw.*` → 접두어 `iiot.raw.`). `*` 하나만 쓰면 LITERAL `*` |

READ·WRITE 는 Kafka 에서 DESCRIBE 를 포함하므로 따로 넣지 않는다.

| 주체 (= 인증서 CN) | 쓰기 | 읽기 | 컨슈머 그룹 | 비고 |
|---|---|---|---|---|
| `bridge-{site}` | `iiot.raw.{site}`, `iiot.device.birth.{site}`, `iiot.device.lifecycle`, `iiot.device.health`, `iiot.cmd.result`, `iiot.device.shadow.reported`, `iiot.bridge.leader.{site}` | `iiot.cmd.request.{site}`, `iiot.device.shadow.desired.{site}`, `iiot.bridge.leader.{site}`, `iiot.device.birth.{site}` (B03 스탠바이 BIRTH 캐시) | `bridge-{site}`, `bridge-{site}-leader` | 사이트 온보딩 때 생성. v2.2: ACL 18건 (리더 토픽 Read·Write·Describe, birth 토픽 Read·Describe(describe 는 +DescribeConfigs), 리더 그룹 Read, IdempotentWrite 포함). 접속 패키지에도 리더 토픽(쓰기·읽기)과 birth 토픽(읽기)이 더 들어간다 |
| `c09-ingest` | `iiot.std.*`, `iiot.unmapped.*`, `iiot.dlq.*` | `iiot.raw.*`, `iiot.device.birth.*`, `iiot.registry.change`, `iiot.unmapped.*` (v2.2: 미매핑 자동 재처리) | `c09-*` | 개발 덧씌움에서 넓어진다 (아래) |
| `c11-registry` (v2.2) | `iiot.device.shadow.desired.*` | `iiot.device.shadow.reported` | `c11-*` | 허브 C11 장치 레지스트리·섀도 (`l4-it/hub-services`) |
| `c12-state` (v2.2) | `iiot.device.state` | `iiot.device.lifecycle`, `iiot.device.health`, `iiot.device.state` (재기동 복원) | `c12-*` | 허브 C12 장치 상태 |
| `c13-registry` (v2.2) | `iiot.registry.change` | 없음 | 없음 | 허브 C13 자산·태그 레지스트리. 변경 이벤트를 쓰는 유일한 주체 |
| `c14-sink` (v2.2) | 없음 | `iiot.std.*` | `c14-*` | 허브 C14 시계열 싱크 |
| `c10-command` | `iiot.cmd.request.*`, `iiot.cmd.audit` | `iiot.cmd.result`, `iiot.device.state` | `c10-*` | `iiot.cmd.request.*` 쓰기는 이 주체만 (MUST) |
| `kafka-console` | 없음 | `iiot.*` (+ describe `*`, 클러스터 DESCRIBE_CONFIGS) | 없음 (assign 으로만 읽음) | 콘솔의 평소 계정. 읽기 전용 |
| `kafka-console-maint` | `iiot.device.birth.*` (빈 값 기록만) | 없음 | 없음 | 삭제 `iiot.dlq.*`, `iiot.unmapped.*`. §6.6 조작을 실행하는 순간에만 쓴다. ACL 4건 (IdempotentWrite 포함) |
| `iiot-kafka-admin` | super user | | | 비상용. 카탈로그에 없음. 콘솔은 관리자 권한이 필요한 동작을 하는 동안만 연다 (아래) |

개발 덧씌움 `acls.dev.yaml` (운영 설치에서는 읽지 않는다)

| 주체 | 더해지는 권한 |
|---|---|
| `dev-test` | 쓰기 `iiot.cmd.request.*`, `iiot.raw.*`, `iiot.device.birth.*`, `iiot.device.lifecycle`, `iiot.device.health` (명령 시험 발행기, 여러 사이트를 흉내 내는 raw 생성기) |
| `c09-ingest` | 읽기 `iiot.std.*`, `iiot.unmapped.*`, `iiot.device.lifecycle`, `iiot.device.health` / 쓰기 `iiot.uns.state`, `iiot.device.state` / 그룹 `c12-*`, `c14-*`, `c16-*`, `c18-*` — 허브 stub 이 인증서 하나(`c09-ingest`)로 C09·C12·C14·C16·C18 자리를 대신할 수 있게 한 것 |

### 콘솔이 쓰는 계정 (v1.1, 스펙 05 §5 MUST · §5.2)

v1.0 의 콘솔은 조회까지 모두 슈퍼유저 인증서(`iiot-kafka-admin`)로 했다. v1.1 에서 나눴다 (`console/api/.../config/KafkaClients.java`).

| 계정 | 언제 | 무엇을 |
|---|---|---|
| `kafka-console` (읽기 전용) | 항상 | 모든 조회: 대시보드, 어긋남 검사(토픽·ACL·브로커 설정), 사이트 수신 상태, 랙, 레코드 뷰어, DLQ 집계, 키 흐름 추적, 운영 조작의 조건 확인과 영향 계산, 인증서 만료 확인 |
| `kafka-console-maint` | §6.6 조작을 **실행하는 순간에만** 접속을 만들고 바로 닫는다 | 레코드 삭제(`deleteRecords`, `iiot.dlq.*`·`iiot.unmapped.*`), 폐기 엣지의 키 정리(`iiot.device.birth.{site}` 에 빈 값 기록) |
| `iiot-kafka-admin` (슈퍼유저) | 아래 동작을 하는 동안만 접속을 만들고 바로 닫는다. 열 때마다 감사 기록 `ADMIN_CREDENTIAL_USE` 와 `admin_session` 표에 사용자·시각·동작·대상·사유를 남긴다 | 카탈로그 적용(토픽 생성·설정 변경), ACL 적용·회수, 파티션 증가, 클러스터 기준 되돌리기, 카탈로그 밖 토픽 삭제, 사이트 온보딩·중지·재개·폐기, 컨슈머 그룹 오프셋 재설정, 카탈로그 적용 전의 설치 점검 |

**스펙에 대해 열어 둔 점 (결정이 필요하다).** 스펙 §5.2 는 슈퍼유저 인증서를 "비상용으로만 보관한다"고 하고, §5 는 콘솔이 평소 `kafka-console`, 조작 때 `kafka-console-maint` 를 쓴다고 한다. 그런데 스펙이 준 두 계정의 ACL 로는 콘솔의 본래 일(토픽·ACL 을 만들고 고치는 것, §4 "콘솔이 적용한다")과 §6.6 의 오프셋 재설정·카탈로그 밖 토픽 삭제, §6.3 의 사이트 폐기를 할 수 없다 (토픽 Create/Alter/Delete, 클러스터 Alter/AlterConfigs, 그룹 Read 가 없다). 그래서 이 구현은 그 동작들만 슈퍼유저 인증서로 하되, 접속을 동작하는 동안만 열고 모두 기록한다. 운영에서는 둘 중 하나로 정해야 한다: (a) 카탈로그 적용 전용 계정(예: `kafka-console-apply`)을 스펙에 더해 필요한 ACL 만 주고 슈퍼유저는 정말 비상용으로만 둔다, (b) 지금처럼 콘솔이 슈퍼유저 인증서를 들고 있되 사용 기록으로 통제한다. (a) 로 가면 `KafkaClients.withSuperuser` 의 인증서 경로만 바꾸면 된다.

**kafka-console 에 더한 권한** (읽기에 필요한 만큼만):

| 더한 것 | 이유 |
|---|---|
| Cluster `DESCRIBE_CONFIGS` (`cluster: [describeConfigs]`) | 브로커 설정 읽기 — 클러스터 기준 어긋남 검사(§5.1)와 K1 의 버전 표시. 이것 하나만 더했다 |

나머지 조회(클러스터·토픽 설명, 토픽 설정, ACL 목록, 컨슈머 그룹·오프셋, 로그 디렉터리 크기, 쿼럼)는 v1.0 부터 있던 `describe: ["*"]`(토픽 DESCRIBE·DESCRIBE_CONFIGS, 그룹 DESCRIBE, 클러스터 DESCRIBE)로 된다.

카탈로그를 적용하기 전에는 `kafka-console` 에 ACL 이 없어 아무것도 읽지 못한다. 그때의 설치 점검(K1)만 관리자 인증서로 하고(기록됨), 대시보드는 "권한 없음"으로 나온다. 적용 뒤에 읽기 권한이 사라지면 `CONSOLE_UNAUTHORIZED` 경보가 난다.

콘솔에서 Kafka 에 쓰는 경로는 `ops/BirthTombstoneWriter` 하나뿐이다: `kafka-console-maint` 로 `iiot.device.birth.{site}` 에 빈 값만 쓴다 (토픽 이름도 값도 인자로 받지 않는다). `iiot.cmd.request.*` 로 쓰는 코드는 없다. 단위 테스트 `onlyProducePathIsBirthTombstoneAsMaint` 가 소스를 검사한다.

## 5. 콘솔 화면과 API

| # | 화면 | 최소 역할 | API |
|---|---|---|---|
| K1 | 설치 점검 (마법사), 버전·인증서 만료일, 클러스터 기준 되돌리기 | admin | `GET /api/install/check`, `POST /api/install/apply`, **`GET /api/cluster/diff`**, **`POST /api/cluster/diff/revert`**, **`GET /api/cluster/info`**, `GET /api/cluster/admin-use` |
| K2 | 대시보드 | viewer | `GET /api/overview` |
| K3 | 토픽 카탈로그, 토픽별 크기와 7일 추세, 카탈로그 밖 토픽 삭제(승인 후) | admin (크기 조회는 viewer) | `GET /api/catalog/diff`, `POST /api/catalog/apply`, `GET /api/catalog/partitions/impact`, `POST /api/catalog/partitions`, `POST /api/catalog/partitions/accept`, `GET /api/catalog/history`, `POST /api/catalog/reload`, **`GET /api/topics/usage`**, **`DELETE /api/topics/{name}`** |
| K4 | 사이트 온보딩, 브리지 인증서 만료일, 사이트 폐기(admin) | operator | `GET /api/sites`, `GET /api/sites/{site}`, `POST /api/sites`, `GET /api/sites/{site}/package`, `POST /api/sites/{site}/stop`, `POST /api/sites/{site}/resume`, **`DELETE /api/sites/{site}`** (admin), `POST /api/sites/{site}/bridge-cert`, `GET /api/sites/followups`, `POST /api/sites/followups/{id}/done` |
| K5 | 계정·ACL | admin | `GET /api/acls`, `GET /api/acls/diff`, `POST /api/acls/apply` |
| K6 | 컨슈머 그룹, 오프셋 재설정(admin) | viewer | `GET /api/groups`, `GET /api/groups/{id}/lag`, **`POST /api/groups/{id}/offsets/preview`**, **`POST /api/groups/{id}/offsets/reset`** (admin) |
| K7 | 레코드 뷰어, 키 흐름 추적 | operator | `GET /api/records`, `GET /api/records/export`, **`GET /api/trace`** |
| K8 | DLQ·미매핑, 레코드 삭제(admin), 폐기 엣지의 키 정리(admin) | operator | `GET /api/dlq/summary`, `GET /api/unmapped/summary`, **`POST /api/dlq/purge`**, **`POST /api/unmapped/purge`**, **`POST /api/edges/{site}/{edge}/retire`** (admin) |
| K9 | 스키마 | viewer (동기화 재시도는 operator) | `GET /api/schemas`, `POST /api/schemas/sync` |
| K10 | 경보·감사 | viewer (확인 처리는 operator) | `GET /api/alerts`, `POST /api/alerts/{id}/ack`, `POST /api/alerts/evaluate`, `GET /api/audit` |
| | 공통 | | `POST /api/auth/login`, `POST /api/auth/logout`, `GET /api/auth/me`, `GET /api/topics`, `GET /api/topics/{name}` |

- 역할 규칙은 `console/api/.../auth/RoleRules.java` 한 곳에 있다. viewer 는 어떤 변경도 할 수 없다. 스펙 표는 K10 의 "경보 확인 처리"를 viewer 화면에 두었지만, S5-11("viewer 는 변경 불가")과 맞추려고 확인 처리는 operator 이상으로 했다.
- 굵은 글씨가 v1.1 의 API 11개(스펙 §6.5)다. 굵지 않은 새 경로(`/api/cluster/admin-use`, `/api/catalog/partitions/accept`, `/api/sites/{site}/bridge-cert`, `/api/sites/followups…`)는 스펙의 화면·절차를 만들면서 더한 것이다.
- 변경 동작과 내보내기, 권한 밖의 변경 시도는 모두 `audit_log` 에 남는다 (동작: `INSTALL_APPLY`, `CATALOG_APPLY`, `ACL_APPLY`, `PARTITION_INCREASE`, `CATALOG_RELOAD`, `SITE_ONBOARD`, `SITE_STOP`, `SITE_RESUME`, `PACKAGE_EXPORT`, `RECORDS_EXPORT`, `ALERT_ACK`, `ALERT_EVALUATE`, `SCHEMA_SYNC`, `DENIED`, 실패한 `LOGIN`).
- v1.1 의 감사 기록: `ADMIN_CREDENTIAL_USE`(관리자 인증서를 연 것), `CATALOG_SOURCE_EDIT`(원본 파일을 고친 것), `CLUSTER_REVERT`, `TOPIC_DELETE`, `SITE_DECOMMISSION`, `OFFSET_RESET`, `RECORDS_PURGE_COUNTS`(삭제 전 사유별 건수) → `RECORDS_PURGE`, `EDGE_RETIRE`, `BRIDGE_CERT_REGISTER`, `FOLLOWUP_DONE`. `reason` 칸에 사유가, `detail` 의 `before`/`after` 에 변경 전후 값이 들어간다 (§5.1 MUST). 조건에 걸려 거부된 운영 조작도 결과 `DENIED` 로 남는다.

콘솔이 하지 않는 것 (스펙 05 §6.2)

| 하지 않는 것 | 이유 | 구현에서 |
|---|---|---|
| 메시지 발행 | 콘솔의 평소 계정은 읽기 전용이다. 운영 데이터는 브리지와 허브 서비스만 쓴다 | 프로듀서는 폐기 엣지 키 정리의 빈 값 기록 한 곳뿐 (`kafka-console-maint`). 발행 화면·API 없음 |
| 엣지·장치별 토픽 생성 | 토픽은 사이트 단위다. 엣지와 장치는 레코드의 key 로 구분한다 | 토픽은 카탈로그의 공용 8개와 사이트별 8개만 만든다 |
| 파티션 줄이기 | Kafka 가 지원하지 않는다 | 실제가 원본보다 많으면 원본을 실제에 맞추고 사유를 남긴다 |
| 카탈로그 밖 토픽 자동 삭제 | 데이터가 사라지므로 사람이 승인한 뒤에만 지운다 | 차이 적용은 건너뛴다. 삭제는 사유 + 승인자(요청자와 다른 사람) + 영향 확인 뒤 |
| 브로커 증설, 파티션 재배치 | 설치 패키지와 운영 도구(Strimzi 등)로 한다. 콘솔은 상태만 보여준다 | 복제 계수 차이(`RF_DIFF`)와 브로커의 정적 설정 차이는 표시만 한다 |
| 레코드 내용 수정 | 기록은 고치지 않는다. 잘못된 데이터는 원인을 고친 뒤 다시 처리한다 | 수정 API 없음. 삭제도 DLQ·미매핑의 지정 시각 이전만 |

동작 요약

- **카탈로그 차이 (K3)**: `MISSING`(없음), `CONFIG_DIFF`(설정 다름: `cleanup.policy`, `retention.ms`), `PARTITION_INCREASE`(실제가 적음), `PARTITION_EXCEEDS`(실제가 많음), `RF_DIFF`, `EXTRA`(카탈로그 밖). 적용은 없는 토픽 생성과 설정 맞춤만 한다. 파티션 증가는 영향(키 재분배, compact 토픽의 중복, 되돌릴 수 없음)을 보여 주고 `confirm=true` 가 있어야 한다 (없으면 409). v1.1: 파티션 증가는 `topics.yaml` 을 먼저 고친 뒤 클러스터에 적용한다. 카탈로그 밖 토픽은 자동으로 지우지 않는다. `__` 로 시작하는 내부 토픽은 비교하지 않는다.
- **사이트 온보딩 (K4)**: 사이트 코드 형식 `^[A-Z][A-Z0-9]{1,7}-[A-Z][0-9]{2}-[A-Z][0-9]{2,3}$` 과 사업부 코드 일치(`kafka-area.yaml` 의 `division`)를 검사한다. 토픽 8개와 `bridge-{site}` ACL 18건을 만든다 (쓰기 7 + 멱등 쓰기 1, 읽기 4, 설명 4, 그룹 2). 다시 불러도 안전하다. 중지는 ACL 을 거두고 토픽은 남긴다. 상태: 대기(첫 레코드 전) → 수신 중 → 무수신(마지막 수신 뒤 5분) / 중지. 수신 여부와 마지막 수신 시각은 `iiot.raw.{site}` 의 끝 오프셋과 최대 타임스탬프로 5초마다 본다.
- **컨슈머 랙 (K6)**: 건수 = 끝 오프셋 − 커밋. 초 = 지금 − (그룹이 다음에 읽을 레코드의 시각). 밀린 파티션에서 그 레코드 한 건을 읽어 구한다 (그룹당 랙이 큰 24개 파티션까지). 30초마다 표본을 쌓아 추세를 보여 준다 (메모리, 2시간).
- **레코드 뷰어 (K7)**: 조건 없음(가장 최근), 오프셋(파티션 필요), 시간 범위, key(포함 일치). **500건, 1시간을 넘으면 줄이지 않고 400 으로 거부한다.** raw 는 같은 key 의 최신 BIRTH 를 `iiot.device.birth.{site}` 에서 찾아 alias 를 이름으로 바꾸고(`nameFromBirth`), 헤더와 수집 지연(`brokerRecvTs` − 메트릭 timestamp)을 보여 준다. v2.2: B02 헤더 `jid`(저널 행 번호 범위)·`tier`(live/backfill)를 열로 보여 주고 CSV 에도 넣는다. `iiot.std.*` 는 헤더 `contentType` 이 `application/x-protobuf…` 이면 Protobuf StdRecord(형식 `std-protobuf`, 허브 C09), 아니면 JSON StdRecord(1차 stub), `iiot.cmd.request.*` 는 JWS 헤더·클레임(서명 검증 없음)으로 푼다. 내보내기는 JSON·CSV.
- **경보 (K10, §6.4)**: 30초마다 평가 (어긋남 검사 결과가 바뀌면 바로). 복제 부족(1개 이상 5분 지속), 브로커 중단, 디스크 70% 초과(브로커 로그 디렉터리 볼륨 사용률), 컨슈머 랙 60초 초과, 사이트 무수신(`iiot.device.health` 5분, 한 번이라도 수신한 사이트만), DLQ·미매핑 비율(5분 창 1%. `iiot.dlq`·`iiot.unmapped` 의 레코드 증가분 ÷ `iiot.raw` 의 레코드 증가분. C09 가 하나면 100% 를 넘지 않는다 — 넘으면 같은 raw 를 두 주체가 처리하고 있는 것이다(예: hub-services 와 `STUB_HUB_SERVICES=false` 인 hub-stubs 를 같이 띄움) 또는 C09 가 커밋에 실패해 같은 배치를 되풀이하는 것이다), 카탈로그 차이(토픽·ACL 각각 1건 이상), 클러스터 연결 실패. 경보 문구 안의 시각은 화면과 같은 한국 시간으로 쓰고 `KST` 를 붙인다(예 `마지막 2026-12-31 16:26:27 KST`). v1.1 에서 더한 규칙은 §5.5.
- **스키마 (K9)**: 계약 라이브러리의 페이로드 레코드(Lifecycle, Health, StdRecord(1차 JSON), CommandClaims, CmdAck, ConnectionPackage)에서 구조를 뽑고, Protobuf 디스크립터 둘(Sparkplug B, 허브 C09 가 `iiot.std.{site}` 에 쓰는 `hd.iiot.std.v1.StdRecord`)을 함께 보여 준다. `shared/spec00-contract/schemas` 에서는 스키마 정의 파일(`*.schema.json`, `*.proto`, `*.avsc`)만 보여 준다 — 시험 벡터(`test-vectors/` 아래)와 설명 문서(`*.md`)는 스키마가 아니므로 뺀다. Apicurio 는 선택이고(`dev.schemaRegistry: true`), 켜면 "동기화 재시도"가 묶음 스키마를 올린다. 그룹 원본(`schemaRegistry.upstream`)과의 복제는 하지 않는다.

### 5.1 설정의 원본과 어긋남 검사 (스펙 05 §5.1)

| 원본 | 파일 | 콘솔이 고치는가 |
|---|---|---|
| 클러스터 기준 | `install/kafka-area.yaml` | 아니오 (읽기 전용으로 붙인다). 기준을 바꾸려면 파일을 고치고 다시 설치한다 |
| 토픽 | `catalog/topics.yaml` + 펼칠 사이트 목록 `catalog/sites.yaml` | 예: 파티션 수(늘릴 때, 실제에 맞출 때), 사이트 목록(온보딩·중지·재개·폐기) |
| 계정과 권한 | `catalog/acls.yaml` (+ 개발 덧씌움) | 아니오. 파일을 고친 뒤 "카탈로그 다시 읽기" → 차이 적용 |

- `DriftService` 가 **5분마다**(`IIOT_DRIFT_INTERVAL_S`, 기본 300) 읽기 전용 계정으로 실제 상태를 읽어 비교한다. 결과가 달라지면 경보 평가를 바로 돌린다. 화면의 차이 조회(`/api/catalog/diff`, `/api/acls`, `/api/cluster/diff`)는 부를 때마다 다시 계산한다.
- **변경은 원본 파일을 먼저 고치고 그다음 클러스터에 적용한다** (MUST). 원본을 고치지 못하면(`SOURCE_READONLY`, 409) 클러스터에도 적용하지 않는다. 원본을 고친 것은 감사 기록 `CATALOG_SOURCE_EDIT` 로 남는다. `topics.yaml` 은 그 줄의 숫자만 바꾸고 주석과 정렬은 그대로 둔다.
- 사이트 목록이 스펙에 "카탈로그의 사이트 목록"으로만 나와서, 토픽 카탈로그 옆의 `sites.yaml` 로 두었다 (v1.0 은 콘솔 DB 에만 있었다). DB 의 `site` 표는 수신 상태를 담는 사본이고 시작할 때와 "다시 읽기" 때 파일에 맞춘다. v1.0 에서 올라와 파일이 없으면 DB 의 목록으로 처음 한 번 만든다.

| 대상 | 어긋남 | 표시 | 화면에서의 처리 |
|---|---|---|---|
| 클러스터 기준 | `auto.create.topics.enable`, `min.insync.replicas`, `default.replication.factor`, `authorizer.class.name`, `ssl.client.auth` 가 기준과 다름 (브로커마다, 값의 출처와 함께) | K1, 경보 `CLUSTER_BASELINE_DRIFT` | 되돌리기(`POST /api/cluster/diff/revert`): 동적 설정(명령줄 도구로 건 값)을 지워 설치 기준으로 돌린다. **정적 설정(`server.properties`)이 다른 것은 되돌릴 수 없다고 알리고**(`notRevertible`) 다시 설치하라고 안내한다 |
| 토픽 설정 | 보존 기간·정리 방식이 다름 (`CONFIG_DIFF`) | K3, 경보 `CATALOG_DRIFT` | 차이 적용 (원본 값으로) |
| 카탈로그 밖 토픽 | `EXTRA` | K3, 경보 | 자동으로 지우지 않는다. 승인 후 삭제(`DELETE /api/topics/{name}`) |
| 없는 토픽 | `MISSING` | K3, 경보 | 차이 적용 (생성) |
| 계정·권한 | 원본에 없는 계정의 ACL(`EXTRA/UNKNOWN_PRINCIPAL`), 넓어진 권한(`EXTRA/WIDENED`), 빠진 ACL(`MISSING`) | K5, 경보 | 차이 적용 + "카탈로그 밖 ACL 회수"(`removeExtra`) |
| 파티션 수 | 실제가 원본보다 많음 (`PARTITION_EXCEEDS`) | K3, 경보 | "원본을 실제에 맞추기"(`POST /api/catalog/partitions/accept`, 사유 필수) — `topics.yaml` 만 고친다 |

- 토픽 설정의 어긋남은 카탈로그가 정하는 두 값(`cleanup.policy`, `retention.ms`)만 본다. 다른 토픽 설정을 직접 건 것(예: `segment.ms`)은 잡지 않는다.
- 카탈로그 밖 토픽을 "카탈로그에 넣기"는 화면에 없다. 카탈로그는 계약 라이브러리(`KafkaTopics`)가 아는 이름만 받기 때문이다.
- 사이트별 항목(`iiot.raw.{site}`)의 파티션 수를 고치면 모든 사이트에 적용된다. 한 사이트만 늘렸다면 다른 사이트는 "파티션 부족"으로 나오고 사이트마다 확인 후 늘린다.

### 5.2 Kafka 제공 도구와의 관계 (스펙 05 §5.2)

| 항목 | 규칙 (MUST) | 이 구현이 받쳐 주는 것 |
|---|---|---|
| 용도 | `kafka-topics`, `kafka-acls`, `kafka-configs` 같은 명령줄 도구와 타사 관리 화면은 장애 분석용으로만 쓴다 | 조회는 읽기 전용 계정 `kafka-console` 의 인증서로 하면 된다 (변경 요청은 브로커가 거부한다). 카탈로그 검사기도 이 계정으로 붙는다 |
| 설정 변경 | 토픽, 권한, 클러스터 설정의 변경은 Kafka 콘솔(카탈로그)로만 한다 | 직접 바꾼 것은 5분 안에 어긋남 경보로 드러난다 |
| 긴급 변경 | 장애 대응으로 직접 바꿨다면 24시간 안에 원본에 반영하거나 되돌린다. 그동안은 어긋남 경보가 유지된다 | 경보는 차이가 없어질 때까지 남고, 24시간이 넘으면 CRIT 로 올리며 문구를 덧붙인다. 되돌리기와 원본 반영(파티션) 화면이 있다 |
| 관리자 계정 | 슈퍼유저 인증서는 비상용으로만 보관한다. 꺼내 쓰면 사용자, 시각, 사유를 기록하고 사용이 감지되면 경보한다 | 콘솔이 연 것은 `ADMIN_CREDENTIAL_USE` 로 기록. 콘솔 밖 사용은 아래 방식으로 감지해 `ADMIN_ACCOUNT_USE` 경보 |
| 메시지 발행 | 운영 환경에서 명령줄 프로듀서로 `iiot.*` 토픽에 쓰지 않는다. 시험 데이터는 개발 환경의 생성기로만 만든다 | 운영 카탈로그에는 사람이 쓸 수 있는 쓰기 계정이 없다 (`dev-test` 는 개발 덧씌움에만. S5-12). 사람이 지켜야 하는 규칙이고 콘솔이 막지는 못한다 |

**관리자 계정 사용 감지** — 무엇을 어떻게 잡는가

- 브로커(`start-kafka.sh`)가 authorizer 감사 로그(`kafka.authorizer.logger`)를 DEBUG 로 두고, 그 가운데 `Principal = User:iiot-kafka-admin` 줄만 걸러 `/usr/logs/iiot-admin-use.log` (5MB × 2) 에 쓴다. 이 볼륨을 콘솔 API 가 읽기 전용으로 붙여(`/var/log/iiot-kafka-audit/{브로커}`) 10초마다 이어 읽는다 (`AdminUseDetector`).
- 콘솔이 관리자 인증서를 연 구간(`admin_session`, 앞뒤 3초 여유)에 **콘솔의 주소에서** 온 요청은 콘솔 자신의 기록된 동작이므로 뺀다. 나머지를 "콘솔 밖 사용"으로 기록하고(`admin_use_event`: 분·주소·요청 종류별 횟수), 마지막 사용 뒤 24시간(`IIOT_ADMIN_USE_HOLD_H`) 동안 `ADMIN_ACCOUNT_USE` 경보(CRIT)를 유지한다. K1 화면에 콘솔 밖 사용 목록과 콘솔이 연 기록이 함께 나온다.
- 잡는 것: 명령줄 도구나 다른 프로그램이 관리자 인증서로 보낸 모든 요청 (허용·거부 모두, 요청 종류·대상·보낸 주소·시각). 콘솔 컨테이너 안에서라도 콘솔이 연 구간 밖에서 쓴 것.
- 잡지 못하는 것: ① 누가(사람) 썼는지와 사유 — 로그에는 주소만 있다. 경보를 보고 사람이 확인해 적어야 한다. ② 콘솔이 관리자 인증서를 연 바로 그 몇 초 동안 콘솔과 같은 주소에서 한 사용. ③ 브로커 로그 설정을 바꾸거나 로그 파일을 지운 경우, 감사 로그 볼륨이 붙지 않은 설치(K1 에 "꺼짐"으로 나온다). ④ 브로커 인증서(`User:kafka`, 브로커 간 통신용 슈퍼유저)를 꺼내 쓴 경우. ⑤ 인증서를 "꺼낸" 것 자체 — 파일을 복사해 간 것은 쓰기 전까지 알 수 없다.
- 비용: 브로커가 허용된 요청마다 감사 메시지를 만든다(파일에는 관리자 줄만 남는다). 부하 시험에서의 영향은 재 보지 않았다.

### 5.3 운영 조작 (스펙 05 §6.6)

모두 admin 전용이고 사유가 필수다(없으면 400 `REASON_REQUIRED`). **실행 전에 영향 범위를 보여주고 다시 확인받는다**: 확인 토큰(`confirmToken`) 없이 부르면 409 `CONFIRM_REQUIRED` 로 `impact` 와 `confirmToken` 을 돌려주고, 같은 요청에 토큰을 붙여 다시 부르면 실행한다. 토큰은 같은 사용자의 같은 조작·같은 조건에 한 번만, 5분 동안 쓸 수 있다. 오프셋 재설정은 스펙대로 미리 보기 API 가 따로 있다. 실행 내용과 조건에 걸린 거부는 감사 기록에 남는다.

| 조작 | API | 조건 (거부 코드) | 쓰는 계정 | 감사 기록 |
|---|---|---|---|---|
| 오프셋 재설정 | `POST /api/groups/{id}/offsets/preview` → `…/reset` `{toTimestamp \| topic+partition+toOffset, reason, confirmToken}` | 멤버 0명일 때만(`GROUP_ACTIVE`), `bridge-*` 는 대상이 아님(`BRIDGE_GROUP`). 실행 직전에 다시 확인 | 조회 `kafka-console`, 변경은 관리자 인증서(그 동안만) | `OFFSET_RESET`: 파티션별 before/after, 다시 읽을 건수, 건너뛸 건수 |
| 레코드 삭제 | `POST /api/dlq/purge`, `/api/unmapped/purge` `{site, before, reason, confirmToken}` | `iiot.dlq.*`·`iiot.unmapped.*` 만, `before` 는 지금 이전(`PURGE_NOT_ALLOWED`) | 건수 세기 `kafka-console`, 삭제 `kafka-console-maint` | `RECORDS_PURGE_COUNTS`(삭제 전 사유별 건수) → `RECORDS_PURGE` |
| 폐기 엣지의 키 정리 | `POST /api/edges/{site}/{edge}/retire` `{reason, confirmToken}` | 그 엣지의 lifecycle 에 7일(`IIOT_RETIRE_IDLE_S`) 이상 사건이 없을 때만(`EDGE_ACTIVE`). lifecycle 을 끝까지 못 읽으면 거부(`SCAN_INCOMPLETE`) | 조회 `kafka-console`, 빈 값 기록 `kafka-console-maint` | `EDGE_RETIRE`: 정리한 key 와 기록한 오프셋 |
| 카탈로그 밖 토픽 삭제 | `DELETE /api/topics/{name}` `{reason, approver, confirmToken}` | 카탈로그에 없는 토픽만, 승인자는 요청자와 다른 사람(`TOPIC_DELETE_REFUSED`) | 관리자 인증서(그 동안만) | `TOPIC_DELETE`: 승인자, 지운 토픽의 레코드 수·크기 |

- 오프셋 재설정의 영향: 요청한 위치를 파티션의 처음–끝 사이로 맞춘 뒤, 뒤로 가면 `reread`(다시 읽을 건수), 앞으로 가면 `skipped`(건너뛸 건수)를 센다. 건너뛰는 건수는 응답의 `lossTotal` 과 문구("유실입니다"), 화면의 빨간 표시로 유실임을 밝힌다 (MUST). 시각으로 옮길 때는 그룹의 모든 파티션이 대상이고, 오프셋으로 옮길 때는 토픽과 파티션을 지정한다.
- 레코드 삭제: 파티션마다 `before` 이후의 첫 레코드 앞까지 지운다. 사유별 건수(DLQ 는 `dlqReason`, 미매핑은 C09 가 쓰는 `unmappedMetrics` 헤더의 메트릭마다 — 없으면 `sourceMetric`)는 지울 범위를 실제로 읽어서 센다 (20만 건·15초를 넘으면 `countsTruncated`). `topic` 을 직접 줄 수도 있지만 그 종류·사이트의 토픽이 아니면 거부한다. `kafka-console-maint` 의 삭제 권한 자체가 두 접두어뿐이어서 다른 토픽은 브로커도 거부한다.
- 폐기 엣지의 키 정리: lifecycle 토픽(보존 7일)을 처음부터 읽어 그 엣지(key `엣지`, `엣지/장치`)의 마지막 사건을 찾는다. 토픽에 남은 사건이 없으면 7일이 지난 것으로 본다. birth 토픽에서 그 엣지의 key 가운데 최신 값이 있는 것에만, 그 레코드가 있는 파티션에 빈 값을 쓴다. `EDGE-1` 과 `EDGE-10` 은 구분한다.
- 사이트 폐기는 §5.4 아래 "사이트 폐기"에 있다.

### 5.4 키 흐름 추적 (스펙 05 §6.7) — `GET /api/trace?site=&key=` (operator, K7 화면 아래쪽)

읽기 전용 계정만 쓴다. **메트릭 이름과 값은 응답에 없다** (MUST).

| 응답 | 내용 | 출처 |
|---|---|---|
| `partition` | key 가 들어가는 파티션 = murmur2(key) mod 파티션 수 (Kafka 기본 파티셔너. 브리지가 기본 파티셔너를 쓴다는 전제) | key 해시 |
| `raw.records[]` | 최근 1시간에서 그 key 의 마지막 200건: `offset`, `timestamp`, `msgType`, `seq`, `size`, `brokerRecvTs`, `collectDelayMs`, `seqGap` | `iiot.raw.{site}` 의 그 파티션 |
| `raw.seqGaps[]`, `seqGapTotal` | seq 가 건너뛴 곳과 빈 개수 | 〃 |
| `birth` | 최신 BIRTH 의 유무, 기록 시각, 파티션·오프셋 | `iiot.device.birth.{site}` |
| `lifecycle` | 마지막 접속(BIRTH)·끊김(DEATH) 사건, 최근 10건 (그 key 와 그 엣지) | `iiot.device.lifecycle` |
| `health.lastAt` | 마지막 헬스 시각 (최근 1시간) | `iiot.device.health` |
| `groups[]` | 그 파티션에서 각 컨슈머 그룹이 읽은 위치와 랙 | 컨슈머 그룹 오프셋 |
| `downstream[]` | 표준·미매핑·DLQ 토픽에 그 엣지(장치)의 레코드가 최근 1시간에 왔는지 (헤더 `edgeNodeId`·`deviceId` 로 찾는다. 2차부터 의미가 있다) | `iiot.std/unmapped/dlq.{site}` |

- 수집 지연은 페이로드에서 시각만 읽어 계산한다 (`brokerRecvTs` − 가장 이른 메트릭 시각).
- seq 건너뜀: Sparkplug 의 seq 는 **엣지 노드 단위**로 0–255 를 돈다. 그래서 같은 엣지의 헬스 메시지(다른 토픽으로 간다)가 쓴 seq 는 그 시간대의 것을 찾아 빼고 센다. BIRTH 에서 seq 가 다시 시작하는 것도 건너뜀으로 보지 않는다. **장치가 여럿인 엣지**는 다른 장치의 메시지(다른 key, 대개 다른 파티션)가 seq 를 쓰므로 건너뛴 것처럼 보일 수 있다 — 응답의 `seqNote` 에 적어 두었고, 다른 장치의 파티션까지 읽어 채우는 것은 하지 않았다.
- 파티션에 최근 1시간 레코드가 10만 건을 넘으면 가장 최근 10만 건만 훑는다 (`scanComplete: false`).

**사이트 폐기 (스펙 05 §6.3, admin)** — `DELETE /api/sites/{site}` `{reason, approver, confirmToken}`

1. 사이트가 중지 상태여야 한다(`SITE_NOT_STOPPED`). `iiot.raw.{site}` 의 끝 오프셋을 2초 간격으로 두 번 보아 늘지 않고, 마지막 레코드가 5분(`IIOT_DECOMMISSION_QUIET_S`)보다 오래돼야 한다(`SITE_HAS_INFLOW`).
2. 중지한 시각 + 가장 긴 보존 기간(카탈로그의 사이트별 토픽 중 가장 긴 것 = 30일)이 지나기 전이면 승인자가 있어야 한다(`APPROVAL_REQUIRED`. 승인자는 요청자와 다른 사람). 사유는 언제나 필수다.
3. 영향 범위(지워질 토픽 8개와 토픽별 레코드 수, ACL 수, 보존 기간이 끝나는 시각)를 보여주고 확인받은 뒤: `sites.yaml` 에서 빼기 → 토픽 8개 삭제 → `bridge-{site}` 의 ACL 전부 삭제(그 컨슈머 그룹도) → DB 의 사이트 행 삭제. 끝나면 카탈로그 차이가 0건이다.
4. 브리지 인증서 폐기는 콘솔이 하지 않는다. "사내 PKI 에 폐기 요청"을 후속 조치(`followup` 표, K4 화면의 "후속 조치")로 남기고 사람이 완료 처리한다.

### 5.5 v1.1 의 경보와 표시 (스펙 05 §6.2, §6.4)

| 경보 | 조건 | 구현 |
|---|---|---|
| `CLUSTER_BASELINE_DRIFT` 클러스터 기준 어긋남 | 1건 이상 | §5.1. CRIT |
| `CERT_EXPIRY` 인증서 만료 | 만료 30일(`IIOT_CERT_WARN_DAYS`) 전부터. 만료 뒤에는 CRIT | 브로커 리스너, 브리지, 그리고 콘솔 자신의 인증서 3개와 CA |
| `ADMIN_ACCOUNT_USE` 관리자 계정 사용 | 콘솔 밖에서 1회 이상 (24시간 유지) | §5.2 |
| `TOPIC_SIZE_SURGE` 토픽 크기 급증 | 지금 크기 > 7일 평균 × 2 | 표본이 24개(`IIOT_USAGE_MIN_SAMPLES`) 모이고 크기가 1MB(`IIOT_USAGE_MIN_BYTES`) 이상일 때만 본다 (새 토픽이 처음 차오를 때의 헛경보를 막으려고) |
| `CONSOLE_UNAUTHORIZED` | 카탈로그 적용 뒤 `kafka-console` 의 읽기 권한이 사라짐 | 스펙에 없는 규칙. 계정을 나누면서 더했다 |

- **인증서 만료일** (`CertService`): 브로커 리스너는 각 브로커의 9093 에 TLS 로 붙어 서버가 내놓는 인증서를 읽는다(검증 없이 날짜만). 콘솔의 인증서는 파일을 읽는다. **브리지 인증서는 콘솔이 볼 수 없다** — ① K4 화면에서 인증서(PEM, 공개 부분만. 개인 키가 들어 있으면 거부)를 등록하거나(`POST /api/sites/{site}/bridge-cert`, CN 이 `bridge-{site}` 여야 한다), ② 설정한 경로(`IIOT_BRIDGE_CERT_PATHS`, 파일이나 디렉터리)에서 CN=`bridge-{site}` 인 인증서를 찾는다. Compose 설치의 기본값은 개발 PKI 의 `/pki/bridge/client.crt` 다. 등록한 것이 우선이다. 둘 다 없으면 "등록 안 됨"이고 경보도 없다. 등록한 인증서가 실제로 브리지가 쓰는 것인지는 확인하지 못한다.
- **버전** (K1): Kafka 프로토콜은 브로커 배포판 버전을 알려 주지 않는다. 브로커 설정 `inter.broker.protocol.version` 의 값(그 브로커 버전의 최신 메타데이터 버전, 예 `3.9-IV0` → "3.9"), 확정된 `metadata.version` 수준, 설치할 때 쓴 이미지 이름을 보여 준다. 스키마 레지스트리는 Apicurio 의 `/apis/registry/v2/system/info` 로 묻는다 (설치에 없으면 "없음").
- **토픽별 크기와 7일 추세** (K3, `GET /api/topics/usage`): 브로커 로그 디렉터리의 복제본 크기 합(복제 포함, 압축 뒤)을 1시간마다(`IIOT_USAGE_SAMPLE_S`) DB(`topic_size_sample`)에 쌓는다. 8일 지난 표본은 지운다. 응답: 지금 크기, 레코드 수(끝 오프셋 합), 7일 평균, 평균 대비 배수, 급증 여부, 일별 최대값 추세.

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
# v2.2 B02 유실 판정: 엣지 journal-inspect 가 내보낸 jid 목록과 iiot.raw.{site} 의 jid 헤더를 대조 (빠진 jid 있으면 종료 코드 1)
./iiot-kafka testkit jid-check --site HHI-D01-P03 --edge WELD-EDGE-012 --jids - < jids.txt [--from-ts 1798…]   # "-" = 표준 입력
./iiot-kafka testkit raw-gen --jid --edges 1 --duration-s 10      # 생성기가 jid(1부터)·tier=live 헤더를 붙인다 (jid-check 자체 시험용)
```

- raw 생성기의 레코드: key `edgeNodeId[/deviceId]`, 헤더 9종(스펙 00 §6.2), NBIRTH·DBIRTH 는 birth 토픽(DBIRTH 는 raw 에도), DDATA 는 alias 만 실어 raw 에, lifecycle·health 는 JSON. 프로듀서는 `acks=all`, idempotence, lz4. 끝날 때 보낸 수·확인 수·오류·ack 지연 p50/p95 를 한 줄로 찍고, 오류가 있으면 종료 코드 1.
- 엣지 ID 는 `GEN-EDGE-001…`, 장치는 `PLC-01…`, 태그는 `gen/tag_0001…`.
- **jid-check (v2.2, B02)**: 그룹 없이 assign 으로 `iiot.raw.{site}` 를 처음부터(또는 `--from-ts` 이후) 시작 시점의 끝 오프셋까지 읽고, 헤더 `edgeNodeId` 가 그 엣지이고 `msgType=DDATA` 인 레코드의 `jid` 범위를 모은다. 기대 목록(파일) − 본 범위 = 빠진 jid. 출력: 기대 수, 본 수, 중복 수(재전송, 유실 아님), 빠진 수와 범위(앞 20개), 목록 밖 jid 수. 빠진 것이 있으면 `summary: LOSS` 와 종료 코드 1. 기본 계정은 읽기 전용 `kafka-console`. 목록 파일 형식: 줄마다 범위 목록(`JidRanges.format`, 공백 구분도 됨) 또는 첫 칸이 jid 인 CSV(숫자로 시작하지 않는 줄은 머리줄로 건너뜀). `journal-inspect` 의 내보내기 형식이 정해지면 맞춘다 (P3 B02 시험 도구 보강).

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

단위 테스트: 카탈로그 파일이 스펙 표와 같은지, 차이 계산, ACL 렌더링, S5-12 규칙, 사이트 코드, 접속 패키지 내용, `kafka-area.yaml` 해석(`catalog-core`) / 레코드 뷰어 한도, alias 해석, 디코더, 역할 규칙(`console:api`) / 생성기 레코드 형식(`testkit`).

v1.1 에서 더한 단위 테스트: `kafka-console-maint` 가 스펙이 적은 권한만 갖는지와 S5-12 규칙(하나라도 더 주면 위반), `kafka-console` 읽기 전용, 어긋남의 새 종류(넓어진 권한·원본에 없는 계정, 클러스터 기준 — 동적/정적/브로커별), 파티션 초과 때 원본 고치기(그 줄만 바뀜), 사이트 목록(`catalog-core`) / 새 API 의 역할, 오프셋 재설정의 거부 조건과 영향 계산, 레코드 삭제 범위, 폐기 엣지 조건과 key 구분, 추적의 파티션 계산과 seq 건너뜀, 인증서 만료·토픽 크기 급증 기준, 관리자 계정 사용 로그 해석과 "콘솔 자신의 동작" 판정, 사이트 폐기·토픽 삭제 조건, 확인 토큰, 콘솔의 쓰기 경로가 하나뿐임(`console:api`).

연기 시험은 **새 클러스터에서 시작한다**: `iiot-kafka` 스택이 떠 있으면 건드리지 않고 그만두고(종료 코드 2), 스택은 내려가 있는데 볼륨만 남아 있으면 알리고 지운 뒤 시작한다. 끝에는 `down -v` 로 볼륨까지 지운다. 카탈로그는 사본을 쓰므로 저장소의 `catalog/` 는 바뀌지 않는다. 주기·기준은 시험용으로 줄인다 (어긋남 검사 10초, 크기 표본 10초·3개, 폐기 엣지 25초, 폐기 사이트 유입 확인 5초). `SMOKE_NO_RESTART=1` 이면 S5-14 의 브로커 재시작 확인을 건너뛴다.

## 8. 수용 기준 (스펙 05 §8)

확인 방법 (v1.1 기준, v2.2 에서 단위 테스트만 다시 돌림): 단위 테스트(Docker, 2026-12-31 점검 조치 뒤: 54개 — catalog-core 22, console:api 24, testkit 8 모두 통과. v2.2 변경(리더 토픽·허브 주체 ACL·K7 jid/tier·Protobuf std·jid-check)은 `install/test/smoke-test.sh` 를 아직 다시 돌리지 않았다 — 기대값은 8/8·18/18 로 고쳐 두었다), `install/test/smoke-test.sh`(단일 노드, 확인 항목 173개 모두 통과 — v1.0 의 69개 포함), `install/test/failover-test.sh`(3노드, 11개 모두 통과).
화면은 헤드리스 Chromium 으로 admin 으로 로그인해 K1–K10 을 실제 데이터로 열어 봤다 (v1.1 의 새 부분의 문구가 보이는지, JS 예외·콘솔 오류가 없는지 — 로그인 전의 `/api/auth/me` 401 하나만 나온다). 화면에서 직접 해 본 것은 K7 의 키 흐름 추적 실행, K6 의 오프셋 재설정 미리 보기, K4 의 인증서 등록 대화상자 열기까지다. **운영 조작의 실행 버튼(삭제, 폐기, 재설정 실행, 되돌리기)과 viewer·operator 로 본 화면은 눌러/열어 보지 않았고**, 같은 API 를 연기 시험이 부른다.

| # | 시험 | 구현 | 확인 | 근거 |
|---|---|---|---|---|
| S5-01 | Compose 설치 후 마법사 → 카탈로그 적용, 차이 0건, 20분 이내 | 예 | **확인** | 설치 점검 MUST 0건 미충족, 토픽 8·ACL 40건(v1.1: 콘솔 1 + 유지보수 계정 4 가 늘었다) 적용 뒤 차이 0건. 이미지가 있을 때 설치부터 27초 (이미지 빌드는 따로 몇 분) |
| S5-02 | 사이트 온보딩: 토픽 8개, 계정·ACL 18건, 접속 패키지 | 예 | **확인** | `HHI-D01-P03`: 토픽·ACL 모두 생성, 패키지 필드와 `caCert` 지문이 개발 CA 와 같음 (v1.1 확인 당시는 토픽 7/7·ACL 10/10. 계약 2.0 에서는 8/8·18/18) |
| S5-03 | 접속 패키지로 P4 브리지 연결 → "수신 중" | 예 | **일부 확인** | 브리지 인증서(`bridge-HHI-D01-P03`)를 쓰는 raw 생성기로 첫 레코드 뒤 "대기" → "수신 중" 확인. 실제 P4 브리지와의 연결은 통합 시험에서 한다 |
| S5-04 | `bridge-A` 계정으로 사이트 B 토픽에 쓰기 → 거부 | 예 | **확인** | `TopicAuthorizationException`. 반대 방향과, 임시 발급한 `bridge-HHI-D01-P04` 인증서의 자기 토픽 쓰기(대조)도 확인 |
| S5-05 | 카탈로그에 없는 토픽을 손으로 생성 → K3 차이, 경보 | 예 | **확인** | `manual.test` 가 `EXTRA` 로 표시, `CATALOG_DRIFT` 경보, 검사기 종료 코드 1. 지우면 경보 해소 |
| S5-06 | 브로커 1대 중단 → 발행·소비 지속, 복제 부족 경보 | 예 | **일부 확인** | 3노드(RF=3, min.insync=2)에서 생성기 실행 중 `kafka-3` 중단: 424건 모두 ack(오류 0), 레코드 조회 지속, 복제 부족 96개·오프라인 0 표시, `BROKER_DOWN` 경보. 복제 부족 경보는 "5분 지속" 조건이라 기다려 보지 않았다 |
| S5-07 | 최악 부하 12.5MB/초, 1시간 | 생성기만 | **미확인** | 개발 PC(8GB)에서는 돌리지 않았다 (CONVENTIONS §6). 생성기는 `--edges 50 --tags 5000 --period-ms 1000` 으로 같은 모양의 부하를 만들 수 있고 유실·p95 를 찍는다 |
| S5-08 | 레코드 뷰어 raw 조회: alias → 이름, 수집 지연 | 예 | **확인** | DDATA 의 alias 1 → `gen/tag_0001` (`nameFromBirth=true`), `collectDelayMs` 표시, 헤더 9종 |
| S5-09 | 범위 초과 조회 거부 (500건, 1시간) | 예 | **확인** | 501건 → 400 `LIMIT_EXCEEDED`, 2시간 → 400 `RANGE_EXCEEDED` |
| S5-10 | compact 토픽(birth): 같은 key 의 최신 1건 유지 | 설정 | **일부 확인** | 토픽 설정 `cleanup.policy=compact` 와, 뷰어가 같은 key 의 최신 BIRTH 를 쓰는 것만 확인. 실제 압축(세그먼트가 닫힌 뒤 일어남)은 기다려 보지 않았다 |
| S5-11 | viewer 는 변경 불가, 변경 동작은 감사 기록 | 예 | **확인** | viewer 의 POST 는 403, 화면 메뉴도 K2·K6·K9·K10 만. 감사 기록에 변경 동작과 거부된 시도 4건. v1.1 의 새 변경 API 는 admin 만 (operator 403 도 확인) |
| S5-12 | 운영 카탈로그: `dev-test` 없음, `iiot.cmd.request.*` 쓰기는 C10 만 | 예 | **확인** | 단위 테스트 + `catalog-check --offline --production` 통과. 덧씌움을 합치면 위반 2건으로 잡힘. `kafka-console`·`bridge` 인증서로 `iiot.cmd.request.*` 쓰기는 거부. v1.1: `kafka-console-maint` 는 스펙이 적은 4건만 허용, `kafka-console` 은 읽기 동작만 |
| S5-13 | 명령줄 도구로 토픽 보존 기간을 직접 변경 → 5분 이내 어긋남 경보, 화면에서 되돌리기 | 예 | **확인** | `kafka-configs --alter` 로 `iiot.raw.{site}` 의 `retention.ms` 를 1시간으로 → 손으로 평가를 부르지 않고 주기 검사만으로 15초 뒤 `CATALOG_DRIFT` 경보 (시험 주기 10초. 기본 주기 5분으로는 기다려 보지 않았다). `/api/catalog/apply` 로 되돌린 뒤 실제 값 7일, 차이 0건, 감사 기록에 before/after |
| S5-14 | 토픽 자동 생성을 켬 → 클러스터 기준 어긋남 경보, 되돌리기 | 예 | **일부 확인** | `auto.create.topics.enable` 은 브로커의 정적 설정이라 동적으로는 켤 수 없다 (브로커가 `Cannot update these configs dynamically` 로 거부 — 확인). 브로커를 그 설정으로 다시 띄우면 `CLUSTER_BASELINE_DRIFT` 경보가 나고 K1 에 `STATIC, revertible=false` 로 나온다. **이 경우 콘솔은 되돌릴 수 없다고 알릴 뿐이고**, 설치 설정대로 다시 띄워야 차이가 0건이 된다 (확인). 화면에서의 되돌리기는 동적 설정인 `min.insync.replicas`(스펙 §5.1 의 다른 예)로 확인: `kafka-configs --entity-default` 로 2 로 바꿈 → 경보 → `/api/cluster/diff/revert` → 1, 차이 0건. Strimzi 에서 정적 설정을 되돌리는 것(Kafka CR 수정)은 범위 밖 |
| S5-15 | 원본에 없는 ACL 을 직접 추가 → 어긋남, 회수 후 차이 0건 | 예 | **확인** | `kafka-acls --add` 로 기존 계정의 권한 확대(`WIDENED`)와 원본에 없는 계정(`UNKNOWN_PRINCIPAL`) 하나씩 → `CATALOG_DRIFT` 경보, K5 에 2건 → `/api/acls/apply {removeExtra:true}` → 삭제 2, 차이 0건 |
| S5-16 | 오프셋 재설정: 멤버가 있는 그룹, `bridge-*` 그룹 → 둘 다 거부 | 예 | **확인** | 소비 중인 그룹 `c09-live` → 409 `GROUP_ACTIVE` (미리 보기·실행 모두), `bridge-HHI-D01-P03` → 409 `BRIDGE_GROUP`. 감사 기록에 `DENIED` |
| S5-17 | 오프셋 재설정: 정지한 그룹을 1시간 전으로 → 다시 읽을 건수 표시, 실행 후 그 위치에서 재개 | 예 | **확인** | 정지한 `c09-smoke`: 미리 보기에 다시 읽을 건수 = 그룹이 읽었던 건수, 건너뜀 0. 사유 없음 400, 확인 토큰 없음 409, 실행 뒤 커밋 위치 = 옮긴 위치, 같은 그룹으로 다시 붙은 컨슈머가 오프셋 0 부터 읽음. 앞으로 건너뛰는 미리 보기에는 건너뛰는 건수가 `lossTotal` 과 "유실" 문구로 나옴 |
| S5-18 | 레코드 삭제: DLQ 는 성공과 감사 기록, raw 는 거부 | 예 | **확인** | DLQ 시험 레코드 5건(사유 2종) → 영향 범위(5건, 사유별 3·2) → 삭제 5건 → 집계 0건. 감사 기록 `RECORDS_PURGE_COUNTS` 가 `RECORDS_PURGE` 보다 먼저. raw 는 API 가 400 `PURGE_NOT_ALLOWED`, `kafka-console-maint` 인증서로 직접 해도 브로커가 거부. 미래 시각 거부 |
| S5-19 | 폐기 엣지 키 정리 → compact 뒤 그 엣지의 BIRTH 가 남지 않음 | 예 | **일부 확인** | 살아 있던 엣지는 409 `EDGE_ACTIVE`. 사건이 없던 엣지(시험 기준 25초, 운영 7일)는 정리할 key 2개(`엣지`, `엣지/장치`)를 보여준 뒤 빈 값 2건 기록, birth 토픽에서 그 레코드 확인, 콘솔이 보는 최신 BIRTH 가 "없음"으로 바뀜. **compact 정리가 실제로 돌아 레코드가 사라지는 것은 기다려 보지 않았다** (S5-10 과 같은 이유: 세그먼트가 닫히고 `delete.retention.ms` 가 지나야 한다) |
| S5-20 | 키 흐름 추적: 파티션, 최근 머리 정보, 그룹별 위치. 값은 표시하지 않음 | 예 | **확인** | 계산한 파티션 = 그 key 의 실제 레코드 파티션, 머리 정보 9개 항목만, 그룹별 위치·랙, BIRTH·접속 사건·헬스 시각. 응답 어디에도 메트릭 이름·값·alias 가 없음 (JSON 키와 태그 이름 문자열로 검사). 생성기 데이터에서 seq 건너뜀 0. 표준·미매핑·DLQ 도착은 빈 토픽으로만 확인 |
| S5-21 | 사이트 폐기: 토픽 8개와 계정·ACL 삭제, 카탈로그 차이 0건 | 예 | **확인** | 중지하지 않은 사이트 409, 승인자 없음(30일 전) 409, 영향 범위 → 실행: 사이트 토픽 전부(v1.1 확인 당시 7개, 지금은 8개)·ACL 삭제, `sites.yaml` 에서 빠짐, 토픽·ACL 차이 0건, 검사기 종료 코드 0, PKI 폐기 요청이 후속 조치로 남음. 유입이 있어서 거부되는 경우와 30일이 지난 뒤의 폐기는 단위 테스트로만 |
| S5-22 | 인증서 만료 30일 전, 관리자 계정 사용 → 각각 경보 | 예 | **확인** (브로커 리스너 쪽은 일부) | 만료 10일 남은 브리지 인증서를 등록 → `CERT_EXPIRY` 경보. 브로커 리스너 인증서는 만료일을 TLS 접속으로 읽어 표시하는 것까지 확인했고 (개발 PKI 인증서는 1년 남음), 그 경보는 같은 규칙이라 따로 만들어 보지 않았다. 명령줄 도구로 관리자 인증서를 쓴 뒤 `ADMIN_ACCOUNT_USE` 경보, 콘솔 밖 사용 목록에 요청 종류·주소가 나오고 콘솔 자신의 주소는 없음 |

그 밖에 확인한 것: 컨슈머 그룹 랙(건수·초)과 `CONSUMER_LAG` 경보, 사이트 중지 뒤 그 브리지 인증서의 쓰기 거부, 명령 시험 발행기(`dev-test`)가 쓴 JWS 를 뷰어가 헤더·클레임으로 표시, 설치 도구의 `install --apply`·`onboard -o`·`down -v`.

v1.1 에서 그 밖에 확인한 것: 콘솔의 조회가 `kafka-console` 로 나가는 것(설치 점검 항목)과 그 인증서로는 토픽을 만들 수 없는 것, 관리자 인증서를 연 동작이 모두 사유와 함께 `ADMIN_CREDENTIAL_USE` 로 남는 것(카탈로그 적용 전의 설치 점검 포함), 카탈로그 밖 토픽 삭제(승인자 없음·자기 승인·카탈로그 토픽은 거부), 파티션 초과 때 원본 파일이 실제로 바뀌는 것, 토픽 크기 급증 경보, K1 의 Kafka 버전(3.9, `3.9-IV0`) 표시, v1.0 으로 설치된 클러스터(볼륨이 남아 있던 것)에 v1.1 을 올리면 DB 가 올라가고 `sites.yaml` 이 DB 의 목록으로 만들어지며 `install/apply` 가 새 ACL 5건을 더하는 것(우연히 그런 상태에서 한 번 돌렸다).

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

v1.1 에서 달라져 통합 쪽이 알아야 하는 것 (명령과 API 의 모양은 그대로다)

- 콘솔 API 컨테이너가 카탈로그 디렉터리를 쓰기 가능으로 붙이고 그 디렉터리의 주인 uid 로 돈다. 온보딩하면 `l4-it/spec05-kafka-area/catalog/sites.yaml` 이 생긴다 (git 제외). `down -v` 뒤에도 남고, 다시 설치하면 `--apply` 가 거기 적힌 사이트의 토픽과 ACL 을 만든다 (`onboard` 를 또 불러도 안전하다). 카탈로그 디렉터리에 쓸 수 없으면 온보딩이 409 `SOURCE_READONLY` 로 거부된다.
- 다른 스택이 콘솔 API 를 직접 띄운다면 환경변수 `IIOT_MAINT_CERT`/`IIOT_MAINT_KEY`(기본 `/pki/kafka-clients/kafka-console-maint/client.{crt,key}`)와, 관리자 계정 사용 감지를 쓰려면 `IIOT_ADMIN_AUDIT_DIR` 와 브로커의 감사 로그 볼륨이 필요하다.
- 카탈로그를 적용하기 전에는 콘솔의 조회 API(`/api/overview`, `/api/topics`, `/api/sites/{site}` 의 토픽·ACL 상태 등)가 비어 있거나 502 를 낸다 (읽기 전용 계정에 아직 권한이 없다). `install/apply` → `sites` 순서로 부르면 문제없다. 적용 전에 `POST /api/sites` 를 불러도 온보딩은 된다.
- 어긋남 경보(`CATALOG_DRIFT`)는 이제 5분 주기 검사의 결과로 난다 (v1.0 은 30초). 바로 보려면 `POST /api/alerts/evaluate`. `/api/catalog/diff` 와 `driftCount` 는 전처럼 부를 때마다 계산한다.
- ACL 수가 늘었다 (공용 35 → 40). `/api/acls/diff` 의 EXTRA 항목에 `category` 가 붙는다. 감사 기록에 `reason` 칸이 생겼다.
- 명령줄 도구로 관리자 인증서를 쓰면 `ADMIN_ACCOUNT_USE` 경보(CRIT)가 24시간 남는다. 통합 스크립트가 `iiot-kafka-admin` 으로 직접 붙는다면 경보가 난다 — 읽기만 한다면 `kafka-console` 인증서를 쓰면 된다. `iiot-kafka check`(카탈로그 검사기)는 `kafka-console` 로 바꿨다.
- 연기·장애 시험은 스택이 떠 있으면 그만두고, 남은 `iiot-kafka` 볼륨이 있으면 지우고 시작한다.

## 10. 하지 않은 것, 스펙과 다른 것

- Kubernetes(Strimzi, Helm) 설치, MirrorMaker 2, Kafka Connect — 만들지 않았다 (CONVENTIONS §6, 스펙 05 §1 제외 항목).
- Keycloak OIDC — 설정 파일 사용자와 세션 로그인으로 대신했다.
- JMX exporter, 랙 수집기, Prometheus — 두지 않았다. 대시보드 수치는 콘솔이 AdminClient 로 계산한다. 초당 유입의 바이트는 로그 디렉터리 크기 증가분이라 압축 뒤 크기이고, 보존 삭제가 끼면 0 으로 나온다. 콘솔 자신의 지표는 `/actuator/prometheus`.
- 3노드 변형은 "컨트롤러 3 + 브로커 3" 이 아니라 겸용 노드 3개다. 컨트롤러 리스너(9094)도 평문이 아니라 mTLS 다.
- `kafka-area.yaml`: `auth.mode: oauthbearer`, `auth.caFile`, `console.oidcIssuer`, `cluster.storageGbPerBroker` 는 읽기만 하고 쓰지 않는다. `dev:` 블록은 스펙에 없는 확장이다.
- `acls.yaml` 의 `groups:` 는 스펙 발췌에 없는 확장이다 (§4 참고).
- K10 의 경보 확인 처리는 operator 이상 (§5 참고).
- 스키마 레지스트리는 선택 구성요소이고 Apicurio 프로필은 **실행해 보지 않았다**. 그룹 원본과의 동기화는 없다.
- DLQ·미매핑 화면은 빈 토픽으로만 확인했다 (1차에는 쓰는 주체가 없다). 헤더 `dlqReason`, `unmappedMetrics`(미매핑. C09 가 쓰는 메트릭 이름 목록. 레코드 하나가 여러 메트릭에 세어질 수 있어 메트릭별 합이 전체 건수보다 클 수 있다), `edgeNodeId` 로 집계한다. C09 는 raw 레코드 1건에 DLQ 를 1건만 쓰고 위반 메트릭 목록을 `sourceMetric`(쉼표)·`dlqMetricCount`·`dlqDetail` 에 적는다. 재처리는 허브 C09 가 한다.
- 추세(랙, 유입)는 콘솔 메모리에만 있다. 콘솔을 다시 띄우면 비워진다.
- 경보는 화면과 DB 에만 남는다. 외부 통지(메일, 메신저)는 없다. 복제 부족 경보의 5분 지속 조건은 기다려 확인하지 않았다.
- 인증서 발급·폐기는 콘솔이 하지 않는다 (안내만). 다른 사이트의 브리지 인증서는 개발 CA 로 직접 발급해야 한다 (`install/test/smoke-test.sh` 4단계에 예가 있다).
- S5-07 부하 시험과 S5-10 의 실제 압축은 확인하지 않았다.

v1.1 에서 하지 않은 것, 스펙과 다른 것

- **관리자 인증서**: 스펙은 슈퍼유저 인증서를 비상용으로만 둔다고 하지만, 콘솔의 두 계정으로는 카탈로그 적용·오프셋 재설정·토픽 삭제·사이트 폐기를 할 수 없어 그 동작에는 관리자 인증서를 쓴다 (동작하는 동안만 열고 모두 기록). 스펙에서 정해야 하는 점이다 (§4 "콘솔이 쓰는 계정").
- **관리자 계정 사용 감지**는 브로커 감사 로그에 기댄 근사다. 누가·왜 썼는지는 알 수 없고, 잡지 못하는 경우가 있다 (§5.2). 감지를 위해 브로커의 authorizer 로그 수준을 DEBUG 로 올렸다 (파일에는 관리자 줄만 남긴다).
- **S5-14**: 토픽 자동 생성은 정적 설정이라 콘솔이 되돌리지 못한다. 알리고 안내만 한다. 화면에서의 되돌리기는 동적 설정에만 된다.
- **S5-19**: 빈 값 기록까지만 확인했다. compact 뒤에 BIRTH 가 사라지는 것은 확인하지 않았다.
- **사이트 목록의 원본**을 `catalog/sites.yaml` 로 두었다 (스펙은 원본을 세 파일로 적었고 사이트 목록의 자리는 정하지 않았다). `kafka-area.yaml` 과 `acls.yaml` 은 콘솔이 고치지 않는다 — 그 둘의 변경은 파일을 고친 뒤 다시 설치 / 다시 읽기로 한다. 카탈로그 밖 토픽을 "카탈로그에 넣기"는 화면에 없다.
- **토픽 설정의 어긋남**은 `cleanup.policy`, `retention.ms` 만 본다. 클러스터 기준은 다섯 설정만 본다. `allow.everyone.if.no.acl.found` 와 `super.users` 는 브로커 설정 조회로 보이지 않아 비교하지 못한다 (기본 거부는 설치 점검에서 동작으로 확인한다).
- **브리지 인증서 만료일**은 등록하거나 설정한 경로에 있을 때만 안다. 등록한 인증서가 브리지가 실제로 쓰는 것인지는 확인하지 못한다.
- **Kafka 버전**은 배포판 버전이 아니라 `inter.broker.protocol.version` 에서 얻은 "3.9" 다 (패치 버전은 모른다).
- **승인**은 승인자 이름을 받아 기록하는 것뿐이다 (요청자와 달라야 한다). 승인자가 실제로 승인했는지 확인하는 절차(두 사람 로그인 등)는 없다. Keycloak 을 붙일 때 정해야 한다.
- **확인 토큰**은 콘솔 메모리에 있다. 콘솔을 다시 띄우면 영향 범위를 다시 확인해야 한다. 콘솔을 여러 대 띄우는 구성은 고려하지 않았다.
- **키 흐름 추적의 seq 건너뜀**은 장치가 여럿인 엣지에서 헛표시가 날 수 있다 (§5.4). 표준·미매핑·DLQ 도착 여부는 빈 토픽으로만 확인했다.
- **사이트 폐기**: "유입 0" 은 끝 오프셋 2초 관찰 + 마지막 레코드 시각으로 본다. 유입 때문에 거부되는 경우와 보존 기간이 지난 뒤의 폐기는 단위 테스트로만 확인했다.
- **토픽 크기 7일 추세**는 실제로 7일을 쌓아 보지 않았다 (시험은 10초 간격 표본으로 같은 계산을 확인).
- **긴급 변경 24시간** 규칙은 경보를 CRIT 로 올리는 것까지만 했고 기다려 확인하지 않았다.
- **v1.1 화면**은 admin 으로 열어 보고 일부만 눌러 봤다 (§8). 운영 조작의 실행 버튼은 화면에서 눌러 보지 않았다. 영향 범위는 JSON 그대로 확인 창에 보여 준다 (표로 다듬지 않았다).
- 3노드 변형에서 v1.1 기능은 따로 돌려 보지 않았다 (장애 시험은 v1.0 항목만 본다). 관리자 계정 사용 로그는 브로커마다 볼륨을 두었다.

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
| (v1.1) 콘솔 계정 이름 `kafka-console`, `kafka-console-maint` 와 유지보수 계정에 허용되는 ACL 목록 | `catalog-core` `CatalogRules.CONSOLE_PRINCIPAL`, `MAINT_PRINCIPAL`, `MAINT_ALLOWED` |
| (v1.1) key → 파티션 계산 (murmur2, 브리지가 기본 파티셔너를 쓴다는 약속), key 에서 엣지·장치 나누기 | `console/api` `TraceRules.partitionFor`, `edgeOf`, `deviceOf` — 사이트 콘솔의 메시지 흐름 추적(스펙 04 §8.2.2)과 같은 규칙을 써야 한다 |
| (v1.1) seq 건너뜀 계산 (엣지 노드 단위 0–255, BIRTH 에서 다시 시작) | `console/api` `TraceRules.seqGaps` |
| (v1.1) DLQ·미매핑 토픽 접두어, 삭제할 수 있는 토픽 판정 | `console/api` `PurgeRules` (`KafkaTopics.PER_SITE_PREFIXES` 에는 있지만 종류별 상수가 없다) |
| (v1.1) lifecycle 사건의 "접속/끊김" 구분 (`*BIRTH` / `*DEATH`) | `console/api` `TraceService` |
| (v1.1) 사이트 목록 파일 형식 `sites.yaml` | `catalog-core` `SiteList` |
