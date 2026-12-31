# v2.2 구현 인터페이스 합의 (파트 간 결합점)

> **이력 문서 (현재 기준 아님).** v2.2(계약 1.1) 파트 간 결합점 합의. **§0, §1.1–§1.5는 [INTERFACES-v2.3.md](INTERFACES-v2.3.md)(계약 2.0)가 대체했다** (각 절 머리에 표시). §2–§6은 계약 2.0에서도 같은 내용이며 현재 문서(구현 사양서 §2)에 흡수됐다. 현재 기준은 [아키텍처 v2.5](../specs-v2.3/iiot-platform-architecture.md)와 [구현 사양서 v2.4](../specs-v2.3/iiot-implementation-spec.md)(계약 2.0)이다.

기준 문서: `docs/specs-v2.2/iiot-platform-architecture.md` (아키텍처 v2.2), `docs/specs-v2.2/iiot-implementation-spec.md` (구현 사양서 v2.2).
이 문서는 사양서가 "형식을 이번에 확정"하라고 남긴 곳과, 파트 둘 이상이 같은 값을 써야 하는 곳을 한 군데에 고정한다.
계약 코드는 `shared/spec00-contract` (계약 `1.1`)에 이미 들어가 있다. **파트는 `shared/`를 고치지 않는다.** 빠진 게 있으면 자기 모듈에 두고 보고한다.

## 0. 계약 1.1에 이미 있는 것 (`com.myiot.contracts`)

> 대체됨: 계약 2.0의 목록은 `INTERFACES-v2.3.md` §0. 아래 표의 `cmd/result`·`cmd/alive` 토픽, `CmdWrite`·`CmdWriteResult`·`CmdAlive`, `effectiveDrivers()`, `BUILTIN_DRIVERS`, SPI `1`은 계약 2.0에서 없어졌다.

| 항목 | 위치 |
|---|---|
| 계약 버전 `1.1`, 지원 `1.0`·`1.1` | `ContractVersion.CURRENT`, `SUPPORTED` |
| `iiot/v1/{G}/{E}/data/ack`, `MsgType.DATA_ACK` | `Topics.Iiot.dataAck`, `parse` |
| `local/v1/cmd/result/{deviceId}`, `local/v1/cmd/alive` | `Topics.Local.cmdResult`, `CMD_RESULT_ALL`, `CMD_ALIVE` |
| Kafka 헤더 `jid`, `tier` | `KafkaHeaderNames.JID`, `TIER` |
| `iiot.bridge.leader.{site}` | `KafkaTopics.bridgeLeader` (사이트별 접두어 목록에도 추가) |
| 헬스 신규 이름 (`uplink_mode`, `sampling_divisor`, `journal_*`, `ack_rtt_p95_ms`, `localbus_dropped`, `buffer_full_warn`, `last_local_op`, `image_ver`, `deployer_ver`), `CONGESTED` | `SysMetrics` |
| `DataAck`, `JidRanges` | `payload/` |
| `CmdWrite`, `CmdWriteResult`, `CmdAlive` | `payload/` |
| `EnrollPack` | `payload/` |
| `EdgeStatus` (`/run/iiot/status/edge-status.json`) | `payload/` |
| `DriverManifest`, `DriverManifestValidator` | `driver/` |
| `EdgeConfig.drivers[]`, `EdgeConfig.uplink`, `Device.params`, `Tag.addr`, `Tag.params`, `effectiveDrivers()` | `edgeconfig/` |
| `EdgeConfigValidator.validate(c, edge, catalog)` (S4-25) | `edgeconfig/` |
| `BundleSpec.DRIVER_*`, `driverRepo`, `COLLECTOR_HOST_REPO`, `BUILTIN_DRIVERS` | `BundleSpec` |
| R8 기대값, R12 검사 `BundlePolicy.checkDriverService` | `bundle/BundlePolicy` |
| `StdRecord` Protobuf (`hd.iiot.std.v1`, Java `com.myiot.contracts.std.StdRecord`) | `proto/std_record.proto` |
| 드라이버 SPI `com.myiot.edge.spi.*` (spiVersion `1`) | 새 모듈 `shared/spec00-contract/iiot-collector-spi` (의존성 없음) |
| JSON 스키마 `driver-manifest`, `enroll-pack`, `data-ack`, `edge-status`, `edge-config`(drivers 추가) | `schemas/` |
| 개발 PKI: `driver-sign/driver-sign-2027.{key,pub}`, `trust/driver-sign-2027.pub`, Kafka 클라이언트 `c11-registry c12-state c13-registry c14-sink` | `shared/dev-pki/dev-ca.sh` |

Gradle에서 SPI 쓰기: `implementation("com.myiot:iiot-collector-spi:1.0.0")` (`includeBuild`로 계약과 같이 들어온다).

## 1. 드라이버 팩 (B05) — P2 ↔ P3 ↔ P4

### 1.1 팩 내용과 OCI

> 일부 대체됨: `driver.yaml`은 v2(`spiVersion "2"`, `capabilities`·`allowWrite`·`review.level` 없음, 스키마 필수)다. `INTERFACES-v2.3.md` §0·§7, 구현 사양서 §2.7.

- 압축: `driver.tar.gz` (gzip tar), 루트에 `driver.yaml`, `lib/*.jar`, `schema/connector.schema.json`(선택), `sbom.cdx.json`(선택).
- OCI: 저장소 `iiot/edge-driver/{name}`, 태그 `{version}`(불변)·`{ring}`(이동), `artifactType` = `application/vnd.iiot.edge.driver.v1`,
  layer 1개 = `application/vnd.iiot.edge.driver.layer.v1.tar+gzip`, config 블롭은 번들과 같은 방식(빈 JSON 또는 driver.yaml 사본).
- 서명: 번들과 같은 형식의 `sha256-<hex>.sig` 태그. 키는 **드라이버 서명 키**(`driver-sign-2027`)이고 번들 키(`cosign`)가 아니다.
- 공개키 배포: 공통 번들 `trust/driver-sign-*.pub` (현재 + 다음, 최대 2개). C15는 드라이버 팩을 **이 키로만** 검증한다 (S3-20: 번들 키로 서명한 팩은 거부).
- 게시 도구: `bundlectl push-driver --dir <팩 디렉터리>|--file driver.tar.gz --registry … --key driver-sign.key [--ring ring-5] [--plain-http]`, `bundlectl verify-driver …`.
- 공식 팩: `opcua`, `modbus`, `lora` (버전 `1.0.0`). P3 `bundle/ci/build-bundle.sh`가 빌드·서명·게시하고 `ring` 태그를 옮긴다.

### 1.2 공통 번들 (P3 `bundle/`) — 버전 `2.0.0`

> 대체됨: 번들 3.0.0은 `INTERFACES-v2.3.md` §2, 현재(3.1.0)는 구현 사양서 §2.7.

- `bundle.yaml`

```yaml
apiVersion: iiot/v1
kind: EdgeBundle
version: 2.0.0
contractVer: "1.1"
minAgentVer: 1.1.0
services: [localbus, uplink, health, cmd]          # 정적 서비스만. collector-* 는 C15가 드라이버마다 만든다
collectorHost:
  image: ${IIOT_REGISTRY}/iiot/collector-host@sha256:<CI가 채움>
  version: 2.0.0
driverTemplate: config/driver-service.tmpl.yaml
```

- `compose.yaml`에서 `collector-opcua/modbus/lora` 정적 서비스를 뺀다. 수집은 전부 드라이버 팩으로 돈다 (S3-31). N-1: 엣지 설정의 `profiles: [conn-opcua]`는 `drivers: [{name: opcua}]`로 읽는다 (`effectiveDrivers()`).
- `config/driver-service.tmpl.yaml` = Go `text/template`. C15가 드라이버마다 한 번 실행해 YAML 문서 하나(`services:` 1개 + `networks:` 1개)를 만들고, 모든 드라이버 문서를 합쳐 `render/compose.drivers.yaml`로 쓴다. 템플릿 변수:

| 변수 | 값 |
|---|---|
| `{{.Name}}` | 드라이버 이름 (`xgt`) |
| `{{.Version}}` | `driver.yaml`의 version |
| `{{.Digest}}` | 팩 매니페스트 다이제스트의 hex (`sha256:` 뺀 것) — 디렉터리 이름 |
| `{{.HostImage}}` | `bundle.yaml`의 `collectorHost.image` |
| `{{.Cpus}}`, `{{.Memory}}` | `driver.yaml`의 resources (없으면 `"0.5"`, `512m`) |
| `{{.AllowWrite}}` | 엣지 설정의 `allowWrite` 이면서 팩이 write 선언 (bool) |

  템플릿이 만드는 서비스 (R12): 이미지 `{{.HostImage}}`, 환경 `COLLECTOR_DRIVER={{.Name}}`, `COLLECTOR_DRIVER_DIR=/opt/iiot/driver`, `COLLECTOR_CONFIG_DIR=/opt/iiot/current/render/connectors`, `LOCAL_BUS_USER=c01-{{.Name}}`, `COLLECTOR_ALLOW_WRITE={{.AllowWrite}}`;
  볼륨 3개만 — `/opt/iiot/drivers/{{.Name}}/{{.Digest}}:/opt/iiot/driver:ro`, `/opt/iiot/current/render/connectors:/opt/iiot/current/render/connectors:ro`, `/opt/iiot/current/render/localbus/credentials/c01-{{.Name}}:/etc/iiot-localbus/c01:ro`;
  `networks: [edge-internal, edge-ot-{{.Name}}]`, `read_only: true`, `tmpfs: [/tmp]`, `user: "1001:1001"`, `restart: unless-stopped`, `oom_score_adj: 0`, `cpus`/`mem_limit` = 팩 값, 헬스체크는 기존 collector와 같다(`curl -fs http://localhost:8080/actuator/health`), `depends_on: {localbus: {condition: service_healthy}}`.
  네트워크 `edge-ot-{{.Name}}: {}`.
- `config/driver-denylist.yaml`: `digests: []` (`sha256:<hex>` 목록).
- `trust/`에 `driver-sign-*.pub` 포함 (CI가 `shared/dev-pki/out/trust`에서 복사).
- `health` 서비스: `/run/iiot/status:/run/iiot/status` 읽기·쓰기 마운트 추가(나머지 `/run/iiot`는 지금처럼 읽기 전용), `/opt/iiot/current/render/connectors` 읽기 전용 추가.
- `localbus` 서비스: `/opt/iiot/current/render/localbus:/etc/iiot-localbus-render:ro` 추가.

### 1.3 C15 처리 (P2)

> 일부 대체됨: 팩 스키마 검사와 명령 링크 처리가 더해졌다. `INTERFACES-v2.3.md` §3·§7, 구현 사양서 §4.4.

- 실행: `docker compose --env-file render/.env -f compose.yaml -f render/compose.drivers.yaml up -d --wait --remove-orphans`. 드라이버가 없어도 `render/compose.drivers.yaml`은 `services: {}`로 만든다.
- 팩 보관: `/opt/iiot/drivers/{name}/{digest}/` (풀린 내용, `driver.yaml`이 루트), 드라이버별 최근 2개.
- 로컬 버스 렌더링: `render/localbus/acl.drivers`, `render/localbus/credentials/c01-{name}` (비밀번호. 처음 한 번 무작위로 만들고 `/var/lib/iiot/agent/localbus/`에 보관해 매번 같게). ACL 형식 (Mosquitto):

```
user c01-{name}
topic write local/v1/raw/{deviceId}       # 그 드라이버 장치마다
topic write local/v1/birth/{deviceId}
topic write local/v1/conn/{deviceId}
topic read local/v1/cmd/write/{deviceId}  # allowWrite일 때만
topic write local/v1/cmd/result/{deviceId}  # allowWrite일 때만
topic read local/v1/cmd/alive             # allowWrite일 때만
```

  `render/localbus` 내용이 바뀌면 C15가 `localbus`를 재시작한다(`up`에 `--force-recreate localbus`가 아니라 `restart localbus`).
- 서명 실패·`driver.yaml` 검사 실패·거부 목록·호스트 버전 불일치 → 종료 20 (기존 번들 실패 코드). 드라이버 헬스 게이트 실패 → 그 드라이버만 직전 다이제스트로.
- 상태 `state.json`에 적용 조합 `(bundleDigest, configDigest, drivers{name: digest})` 기록.

### 1.4 수집 호스트 (P3 `collector-host`, 이미지 `iiot/collector-host`)

> 대체됨: 수집 호스트 3.0.0(수집 SPI `"2"`, 읽기 전용)은 `INTERFACES-v2.3.md` §5.

- `COLLECTOR_DRIVER_DIR/lib/*.jar`를 전용 `URLClassLoader`(부모 = SPI + JDK만 보이는 필터 로더)로 올리고 `ServiceLoader<CollectorDriverFactory>`로 `COLLECTOR_DRIVER`와 같은 이름 하나를 찾는다.
- 커넥터 파일 중 `connector == COLLECTOR_DRIVER`인 장치만 맡는다. 로컬 버스 계정 = `LOCAL_BUS_USER` (기본 `c01`), 비밀번호 파일 `/etc/iiot-localbus/c01`.
- `GET /internal/stats` 응답 (C05가 읽음):

```json
{ "service": "collector-opcua", "driver": "opcua", "driverVer": "1.0.0",
  "devices": [ { "deviceId": "PLC-03", "connected": true, "reason": null, "lastCollectTs": 1798684999500,
                 "tags": 4, "tagsGood": 4, "ratePerSec": 4.0, "errCnt": 0 } ] }
```

- 쓰기 대행(`COLLECTOR_ALLOW_WRITE=true`이고 장치에 `command`가 있을 때): `local/v1/cmd/write/{dev}` 구독 → `driver.write()` → `local/v1/cmd/result/{dev}` 발행. 같은 `writeId`는 PLC에 다시 쓰지 않고 직전 결과 회신. `local/v1/cmd/alive`를 3초 넘게 못 받으면 `heartbeat()` 호출을 멈춘다.

### 1.5 C04 (P3 `cmd-agent`)

> 대체됨 (폐기): 드라이버의 쓰기 대행은 계약 2.0에서 없앴다. PLC 쓰기는 C04 명령 링크만 한다. `INTERFACES-v2.3.md` §3·§4.

- 내장 경로(OPC UA·Modbus `PlcLink`)는 유지한다. 장치의 `connector`가 내장 3종이 아니면(jar 드라이버) 쓰기 대행 경로: G4 통과 → `cmd/write` 발행 → `cmd/result` 대기 → `EXECUTED` → 재읽기 판정 `VERIFIED`/`E_READBACK`. `NAK` → `REJECTED(E_PLC_REJECT)`, `TIMEOUT` → `REJECTED(E_PLC_TIMEOUT)`, 회신 없음 → `deadlineTs` 뒤 `EXPIRED`.
- `drivers[].allowWrite`가 false인 장치의 명령은 `REJECTED(E_WHITELIST)`로 거부하고 `cmd/write`를 내지 않는다 (S3-26).
- `local/v1/cmd/alive` 1초 발행 (QoS 0). 사전조건 현재값은 `local/v1/raw/{dev}` 최근값, 수집 주기 × 2보다 오래되면 `E_PRECONDITION`.
- 로컬 버스 기본 ACL(`localbus/acl`)의 `c04`에 `write local/v1/cmd/alive`, `read local/v1/cmd/result/+`, `read local/v1/raw/+` 추가. 기존 `c01` 계정은 N-1 개발용으로 남긴다.

## 2. 상태 파일과 대시보드 (B14 (8)(9)) — P3 ↔ P2

- `health`(C05)가 5초마다 `/run/iiot/status/edge-status.json`을 쓴다 (임시 파일 → rename). 형식은 계약 `EdgeStatus`.
  수집기 목록은 커넥터 파일(`/opt/iiot/current/render/connectors/*.yaml`)의 `connector` 값으로 서비스 `collector-{connector}`를 알아내고 `http://collector-{name}:8080/internal/stats`를 부른다.
  업링크 값은 `http://uplink:8080/internal/stats`(B02 필드 포함), 명령 값은 `http://cmd:8080/internal/stats`.
- C15는 이 파일만 읽는다(내부망에 붙지 않음). `ts`가 15초보다 오래되면 "상태 정보 지연".
- 잠금 `/run/iiot/agent.lock` (flock). CLI 대기 30초, 못 잡으면 종료 23. 갱신 429 → 종료 24.
- 감사 기록 `/var/log/iiot-agent-audit.log` (JSON 한 줄: `ts, user, op, args, result`). 다음 헬스 주기에 `_sys/last_local_op`로 — C15가 `/run/iiot/host-metrics.json`에 `lastLocalOp` 필드로 쓰고 C05가 `_sys/last_local_op`로 올린다.

## 3. 업링크 신뢰성 (B02) — P3 ↔ P4 ↔ P5

- 엣지 → 브로커는 MQTT 5. DDATA(QoS 0)에 User Property `jid`(범위 문자열, `JidRanges.format`)·`tier`(`live`|`backfill`). DBIRTH·NBIRTH·NDATA(_sys)에는 붙이지 않는다(NDATA _sys는 저널 행이면 붙여도 된다 — 브리지는 DDATA만 ack 대상으로 센다).
- 브리지: Kafka 송신 콜백 성공 시 엣지별 확인 집합에 넣고 1초 또는 1,000건마다 `data/ack`(QoS 1, retain 안 함) 발행. 페이로드는 `DataAck` (`backfill.allowed`, `maxKBps`).
- Kafka 헤더 `jid`, `tier`를 `iiot.raw.{site}` 레코드에 붙인다.
- N-1: `jid` 프로퍼티가 없는 DDATA는 지금처럼 처리하고 ack하지 않는다. 엣지는 `data/ack`를 한 번도 못 받으면(브리지 1.0) 커서 방식으로 동작한다.
- EMQX ACL: 엣지 `subscribe iiot/v1/${grp}/${edge}/data/ack`, 브리지 `publish iiot/v1/{site}/+/data/ack`.
- 업링크 `/internal/stats`에 `uplinkMode`, `samplingDivisor`, `journalUnacked`, `journalUnsent`, `journalCompleteUntilTs`, `journalResent`, `ackRttP95Ms`, `localbusDropped` 추가.

## 4. 브리지 이중화 (B03) — P4 ↔ P5

- 리더 선출 토픽 `iiot.bridge.leader.{site}` (파티션 1, 보존 1시간, delete). 컨슈머 그룹 `bridge-{site}-leader`. 파티션을 배정받은 인스턴스가 액티브.
- ACL 카탈로그: `bridge-{site}`에 `iiot.bridge.leader.{site}` Read·Write·Describe, 그룹 `bridge-{site}-leader` Read 추가. 사이트별 토픽은 8개가 된다.
- 두 인스턴스는 같은 MQTT Client ID를 쓴다. 리더를 잃으면 스스로 MQTT를 끊는다. 스탠바이는 `iiot.device.birth.{site}`로 BIRTH 캐시를 채운다.
- 통합 환경에서는 `bridge`, `bridge-b` 두 컨테이너. `POST /admin/failover`가 Compose에서도 동작(액티브가 그룹에서 빠짐).

## 5. 사이트 쪽 (B14 (4)(6), B04 일부) — P4 ↔ P2

- 등록 꾸러미: `POST /api/edges/{edge}/pack` (operator 이상) → `EnrollPack` JSON. 토큰을 새로 발급해 담는다. `raCaSha256` = C20 서버 인증서를 발급한 CA 인증서 DER의 SHA-256 hex (개발 CA). `hosts`는 `site.yaml`의 `site.hosts`(선택).
- `POST /api/edges/{edge}/reissue` = 현재 유효 인증서 폐기 + 새 꾸러미.
- C20: 엣지당 `simplereenroll` 1시간 3회 초과 → 429 + `Retry-After`. 토큰 사용 시 `cert_event`에 시각·출발지 IP·CSR 공개키 지문.
- 폐기 반영(개발): 폐기 즉시 EMQX REST로 세션 강제 종료 + `banned`(clientid `edge-{E}`와 username `{E}`)에 등록 → 재접속 거부. 운영은 CRL/OCSP(B04).
- 드라이버 카탈로그 D11: `GET /api/drivers` = 미러의 `iiot/edge-driver/*` 저장소·태그·`driver.yaml`·서명 검증 결과·쓰는 엣지 수. 엣지 설정 게시 때 `EdgeConfigValidator.validate(c, edge, catalog)`로 검사 (S4-25).
- `iiot-site edge add|config put|validate|publish|pack|list|show|revoke|reissue|remove` (콘솔 REST를 감쌈).

## 6. 허브 (B09) — P5/허브

- 새 Gradle 빌드 `l4-it/hub-services/` (모듈 `c09-ingest`, `c11-registry`, `c12-state`, `c13-registry`, `c14-sink`, `hub-common`). 기존 `hub-stubs`는 C16·C18 stub 자리로 남긴다.
- `iiot.std.{site}` 값은 Protobuf `StdRecord`, 헤더 `contentType=application/x-protobuf;type=hd.iiot.std.v1.StdRecord`. JSON을 읽는 기존 stub(C16·C18)은 헤더를 보고 둘 다 읽게 고친다.
- Kafka 주체: `c09-ingest`, `c11-registry`, `c12-state`, `c13-registry`, `c14-sink` (개발 PKI에 인증서 있음). ACL은 `catalog/acls.yaml`에 추가.
