# IIoT 표준 플랫폼 구현 사양서 (가칭 IREX)

> **이력 문서 (현재 기준 아님).** 구현 사양서 v2.2 초안 (1부 = v1 구현, 2부 = 백로그 B01–B15, 계약 1.0 → 1.1). 끝난 백로그는 현재 문서 1부로 옮겼다. 현재 기준은 [아키텍처 v2.5](../specs-v2.3/iiot-platform-architecture.md)와 [구현 사양서 v2.4](../specs-v2.3/iiot-implementation-spec.md)(계약 2.0)이다.

| 항목 | 내용 |
|---|---|
| 문서 버전 | v2.2 (초안) |
| 작성일 | 2026-12-31 |
| 작성 조직 | 시스템아키텍처팀 |
| 기준 코드 | `github.com/tuchy81/myiotsimulator` `main` |
| 상위 문서 | `iiot-platform-architecture.md` (아키텍처 v2.0) |
| 계약 버전 | `contract_ver = 1.0` (본 문서의 §11 백로그가 반영되면 `1.1`) |
| 상태 | 검토용 초안. 수치는 기본값 제안이며 파일럿 실측 후 확정 |

---

## 0. 문서 읽는 법

- 1부(§1–§9)는 **지금 저장소에 있는 것**의 사양이다. 새로 합류한 개발자가 코드를 따라갈 수 있게 적었다.
- 2부(§10–§12)는 **앞으로 만들 것**의 사양이다. 변경 대상 모듈과 수용 기준을 붙였다.
- 상태 표기 **[구현]**·**[부분]**·**[설계]**·**[제안]**, 요구 수준 MUST·SHOULD·MAY는 아키텍처 문서 §0과 같다.
- 근거 한계: GitHub 커넥터가 꺼져 있어 저장소를 세션에 붙이지 못했다. 파트 README, 규약 문서, compose·카탈로그·템플릿 파일을 웹으로 읽었고(2026-12-07 저장본), **Java·Go 소스 본문은 열지 못했다.** 클래스·옵션 이름은 README에 적힌 것만 썼다. 메서드 시그니처 수준의 내용은 이 문서에 없다.
- 문서 간 우선순위: 스펙 00(계약) → 본 문서 → `build-support/CONVENTIONS.md`.

---

# 1부. 현재 구현

## 1. 저장소와 빌드 규약

### 1.1 폴더

| 경로 | 스펙 | 내용 | 언어 |
|---|---|---|---|
| `shared/spec00-contract/` | 00 | 계약 라이브러리 `com.myiot:iiot-contract:1.0.0`, `schemas/` | Java |
| `shared/dev-pki/` | — | 개발용 CA·인증서·서명 키 (`out/`은 git 제외) | — |
| `l1-equipment/spec01-equipment-simulator/` | 01 (P1) | 설비 시뮬레이터 | Java + Vue |
| `l2-edge/host/spec02-deploy-agent/` | 02 (P2) | C15 `iiot-agent`, `bundlectl`, 시험 키트 | Go |
| `l2-edge/containers/spec03-edge-runtime/` | 03 (P3) | C01–C05, 공통 배포 번들, 시험 키트 | Java |
| `l35-dmz/spec04-site-stack/` | 04 (P4) v1.1 | 브로커 설정, C07, C08, C20, 사이트 콘솔, 엣지 스텁 | Java + Vue |
| `l4-it/spec05-kafka-area/` | 05 (P5) v1.1 | Kafka, 토픽·ACL 카탈로그, Kafka 콘솔, 시험 키트 | Java + Vue |
| `l4-it/hub-stubs/` | — | C09·UNS·AAS stub | Java |
| `integration/` | — | 전체 기동 스크립트 | bash |
| `build-support/` | — | 공용 Dockerfile(java, vue), 규약 | — |
| `docs/specs-v1.0/` | — | 아키텍처 v1.0, 스펙 00–05 | — |
| `legacy/` | — | v0.2 MVP. 빌드하지 않음 | — |

### 1.2 빌드 규칙

| 항목 | 규칙 |
|---|---|
| Java | 21, Spring Boot 3.3.5. 파트마다 독립 Gradle 빌드, `includeBuild`로 계약 라이브러리 참조 |
| 화면 | Vue 3, TypeScript, Vite, vue-router, pinia, Element Plus. 문구는 한국어, API는 상대 경로 `/api/...` |
| Go | 빌드는 `golang:1.23-alpine` 컨테이너에서 |
| 빌드 위치 | 호스트에 JDK·Node·Go 불필요. 모두 컨테이너에서 빌드·시험 |
| 시험 명령 | `docker build -f build-support/docker/java.Dockerfile --target test --build-arg SPEC_DIR=<파트> --build-arg MODULE=<모듈> .` (컨텍스트는 저장소 루트) |
| 직렬화 | `docker build`와 `compose up` 시험은 `flock /tmp/iiot-docker.lock …` 안에서 (개발 PC 8GB 기준) |
| 이미지 이름 | `iiot/<이름>:dev` |
| Compose 프로젝트 | `iiot-sim`, `iiot-agent-kit`, `iiot-edge`, `iiot-site`, `iiot-kafka`, `iiot-hub-stubs` |
| 파트 경계 | 파트는 자기 디렉터리만 고친다. 계약에 빠진 것은 자기 모듈에 두고 "계약에 올릴 후보"로 보고 |
| 문자열 | 토픽·키·헤더는 계약 라이브러리로만 만든다: `Topics`, `KafkaTopics`, `KafkaHeaderNames`, `SysMetrics`, `CommandArea`, `BundleSpec`, `EdgeConfig`, `BundlePolicy`, `ConnectionPackage`, `CommandJws` |
| 주석 | 한국어로 짧게, 근거 스펙 절 표기 |

### 1.3 호스트 포트 (개발)

| 파트 | 포트 |
|---|---|
| 01 시뮬레이터 | 8090 (화면·API), 4840–4859 (OPC UA), 1502–1521 → 502–521 (Modbus) |
| 02 시험 키트 | 5001 (레지스트리), 8444 (모의 EST) |
| 03 개발 모드 | 18883 (사이트 스텁 브로커), 8181–8185 (서비스 디버깅) |
| 04 | 8883·8884·8885 (EMQX), 18083 (대시보드), 8443 (C20), 5000 (레지스트리), 3001 (사이트 콘솔) |
| 05 | 9093 (Kafka mTLS), 19092 (개발 PLAINTEXT, 기본 꺼짐), 3002 (Kafka 콘솔) |
| 허브 stub | 3003 |

- 컨테이너 내부 공통: 서비스 HTTP 8080, 헬스 `/actuator/health`, 지표 `/actuator/prometheus`.

### 1.4 DNS 이름과 예시 값

| 대상 | DNS |
|---|---|
| 시뮬레이터 | `plc-sim` (네트워크 `edge-ot`) |
| 사이트 브로커 | `mqtt.p03.local` |
| C20 | `est.p03.local:8443` |
| 레지스트리 | `harbor.p03.local:5000` |
| Kafka | `kafka-d01.hhi.local:9093` (네트워크 `iiot-it`) |

- 예시 값: 사이트 `HHI-D01-P03`, 엣지 `WELD-EDGE-012`, 장치 `PLC-03`, 자산 `AST-000731`.

### 1.5 개발 PKI (`shared/dev-pki/out`)

- 생성: `docker compose -f shared/dev-pki/compose.yaml run --rm pki-init` (멱등). 키는 PKCS#8 PEM.

| 경로 | 주체 |
|---|---|
| `ca.crt`, `ca.key` | 개발 CA |
| `broker/server` | SAN `mqtt.p03.local`, `site-broker`, `localhost` |
| `est/server` | SAN `est.p03.local`, `est-proxy`, `localhost` |
| `bridge/client` | CN `bridge-HHI-D01-P03`, OU `HHI-D01-P03` (브로커·Kafka 공용) |
| `site-console/client`, `ext-adapter/client` | CN `site-console-HHI-D01-P03`, `ext-adapter-HHI-D01-P03` |
| `edges/WELD-EDGE-012/client` | CN `WELD-EDGE-012`, SAN URI `urn:iiot:HHI-D01-P03:WELD-EDGE-012` |
| `kafka/server` | SAN `kafka-d01.hhi.local`, `kafka`, `kafka-1..3`, `localhost` |
| `kafka-clients/{…}/client` | `iiot-kafka-admin`, `kafka-console`, `kafka-console-maint`, `c09-ingest`, `c10-command`, `dev-test` |
| `cmd-sign/cmd-sign-2026q4.{key,pub}` | 명령 서명 Ed25519 |
| `cosign/cosign.{key,pub}` | 번들 서명 ECDSA P-256 |
| `trust/` | `cmd-sign-2026q4.pub`, `cosign.pub`, `ca-roots.pem` → 엣지 `/etc/iiot/trust` |

---

## 2. 스펙 00: 인터페이스 계약

### 2.1 인터페이스 목록

| IF | 구간 | 내용 |
|---|---|---|
| IF-1 | P1 ↔ P3 | 설비 주소 모델, 타입·품질 대응, 명령 영역 |
| IF-2 | P3 내부 | 로컬 버스 토픽·페이로드 |
| IF-3 | P3 ↔ P4 | Sparkplug B, `iiot/v1` 확장 (F1) |
| IF-4 | P4 ↔ P5 | Kafka 토픽·키·헤더, 접속 패키지 (F4) |
| IF-5 | P2 ↔ P4 | EST 인증서 등록 (F11) |
| IF-6 | P2 ↔ P3·P4 | 번들 형식·서명 (F3) |
| IF-7 | P2 ↔ P3 | 호스트 ↔ 컨테이너 경로, `.env`, 지표 파일 |
| IF-8 | 전 파트 | 운영 지표, 콘솔 인증·감사 |

### 2.2 IF-1 설비 ↔ 엣지

타입 대응

| PLC | OPC UA | 로컬 JSON `type` | Sparkplug datatype |
|---|---|---|---|
| BOOL | Boolean | Boolean | Boolean (11) |
| INT, DINT | Int16, Int32 | Int32 | Int32 (3) |
| REAL | Float | Float | Float (9) |
| LREAL | Double | Double | Double (10) |
| STRING | String | String | String (12) |

- 품질: OPC UA StatusCode 상위 2비트 `00` → `GOOD`, `01` → `UNCERTAIN`, `10` → `BAD`.
- Modbus REAL은 2워드 big-endian.

명령 영역 (기준 주소에서의 오프셋)

| 오프셋 | 이름 | 엣지 기준 | 타입 |
|---|---|---|---|
| +0 | `HB_EDGE` | W | UInt16 |
| +1 | `HB_PLC` | R | UInt16 |
| +2 | `CMD_SEQ` | W | UInt16 |
| +3 | `CMD_CODE` | W | UInt16 |
| +4–5 | `CMD_VALUE` | W | Float |
| +6 | `CMD_REQ` | W | Boolean |
| +7 | `CMD_ACK` | R | Boolean |
| +8 | `CMD_NAK` | R | Boolean |
| +9 | `CMD_REASON` | R | UInt16 |
| +10 | `CMD_DONE` | R | Boolean |
| +11–12 | `CMD_RESULT` | R | Float |

- 예: PLC-03은 OPC UA `ns=3;s="DB20"."Cmd"`, Modbus HR 2000부터.

### 2.3 IF-2 로컬 버스 (Mosquitto, `edge-internal`, QoS 1)

| 토픽 | 발행 | 구독 | 페이로드 |
|---|---|---|---|
| `local/v1/raw/{deviceId}` | C01 | C03 | 배열 `[{tag, ts, value, quality}]` |
| `local/v1/birth/{deviceId}` | C01 | C03 | `{deviceId, connector, tags:[{tag, type, engUnit}]}` |
| `local/v1/conn/{deviceId}` | C01 | C03, C05 | `{deviceId, connected, ts, reason}` |
| `local/v1/sys` | C05 | C03 | `{ts, metrics:{…}}` |
| `local/v1/cmd/req` | C03 | C04 | `cmd/req` 원문 (JWS) |
| `local/v1/cmd/ack` | C04 | C03 | ACK JSON |
| `local/v1/cmd/write/{deviceId}` | C04 | C01 | 검증 끝난 쓰기 지시 (상용 SW가 쓰기를 대행할 때만) |
| `local/v1/shadow/desired` | C03 | C05 | `shadow/desired` 원문 |
| `local/v1/shadow/reported` | C05 | C03 | `shadow/reported` |

- 서비스별 계정(c01, c03, c04, c05)과 ACL을 둔다. `local/v1/cmd/write/*`는 C04만 발행한다. (MUST)
- 큐 한도 10,000건. C03은 영속 세션으로 구독한다.

### 2.4 IF-3 엣지 ↔ 사이트 브로커 (MQTT 5, TLS 1.2 이상)

```
spBv1.0/{group_id}/{message_type}/{edge_node_id}[/{device_id}]
iiot/v1/{group_id}/{edge_node_id}/{channel}
```

| 메시지 | QoS | retain | 발행 |
|---|---|---|---|
| `NBIRTH`, `DBIRTH`, `NDATA`, `DDATA`, `DDEATH` | 0 | no | C03 |
| `NDEATH` | 1 | no | 브로커 (Will) |
| `NCMD` (`Node Control/Rebirth`만) | 0 | no | C07 |
| `DCMD` | — | — | 사용 금지 (ACL 차단) |
| `STATE` (`spBv1.0/STATE/bridge-{G}`) | 1 | yes | C07 |

| channel | QoS | retain | 방향 | 페이로드 |
|---|---|---|---|---|
| `cmd/req` | 1 | no | 브리지 → 엣지 | JWS compact |
| `cmd/ack` | 1 | no | 엣지 → 브리지 | JSON |
| `shadow/desired` | 1 | yes | 브리지 → 엣지 | JSON |
| `shadow/reported` | 1 | yes | 엣지 → 브리지 | JSON |

명령 봉투 (JWS 헤더 `alg: EdDSA`, `kid: cmd-sign-2026q4`, `typ: iiot-cmd+jws`)

| 필드 | 설명 |
|---|---|
| `schemaVersion` | `"1.0"` |
| `commandId` | UUID. 엣지 중복 거부 키 |
| `target.site`·`edgeNodeId`·`deviceId` | 엣지가 자기 ID와 다르면 거부 |
| `target.commandCode`, `target.tag` | 사전 정의 명령 번호, 엣지 로컬 태그 |
| `value`, `valueType`, `unit` | 설정값 |
| `precondition{tag, equals, tolerance}` | 실행 직전 현재값 조건 |
| `riskLevel`, `requester{type, id}` | 감사·책임 추적 |
| `issuedAt`, `expiresAt`, `nonce` | TTL 10초, 재전송 방지 |

ACK: `commandId`, `stage`, `reasonCode`, `readbackValue`, `edgeTs`, `plcTs`, `agentVersion`

| `stage` | 발행 시점 |
|---|---|
| `RECEIVED` | 수신 즉시 |
| `REJECTED` | G4 또는 PLC 거부 |
| `EXECUTED` | `CMD_DONE` 확인 |
| `VERIFIED` | 재읽기 값이 허용오차 이내 |
| `EXPIRED` | TTL 경과 |

- `reasonCode`: `E_SIG`, `E_TARGET`, `E_EXPIRED`, `E_DUP`, `E_WHITELIST`, `E_PRECONDITION`, `E_LOCAL_DISABLED`, `E_PLC_REJECT`, `E_PLC_TIMEOUT`, `E_READBACK`

헬스 메트릭 (`NDATA _sys/*`, 60초)

| 묶음 | 이름 |
|---|---|
| 호스트 | `cpu_pct`, `mem_pct`, `disk_pct`, `clock_offset_ms`, `docker_ver` |
| 저널 | `buffer_bytes`, `buffer_remain_h`, `buffer_oldest_age_s`(UInt32), `buffer_dropped_total`(UInt64), `replay_rate`(Float, 건/초), `journal_state`(String: `LIVE`·`HOLD`·`REPLAY`) |
| 수집 | `plc_conn/{deviceId}`, `last_collect_ts/{deviceId}`, `collect_err_cnt` |
| 버전 | `agent_ver`, `connector_ver`, `contract_ver`, `deploy_rev` |
| 컨테이너 | `unhealthy_cnt`, `container_restarts` |
| 보안 | `cert_days_left`, `cmd_local_enabled` |

### 2.5 IF-4 브리지 ↔ Kafka

| 방향 | 입력 | 토픽 | 키 | 값 |
|---|---|---|---|---|
| 상향 | `DBIRTH`, `DDATA` | `iiot.raw.{site}` | `edgeNodeId/deviceId` | Sparkplug 바이트 원본 |
| 상향 | `NBIRTH`, `DBIRTH` | `iiot.device.birth.{site}` | `edgeNodeId[/deviceId]` | Sparkplug 바이트 원본 |
| 상향 | `NBIRTH`·`NDEATH`·`DBIRTH`·`DDEATH` | `iiot.device.lifecycle` | `edgeNodeId[/deviceId]` | JSON `{type, site, edgeNodeId, deviceId, bdSeq, ts}` |
| 상향 | `NDATA _sys/*` | `iiot.device.health` | `edgeNodeId` | JSON `{edgeNodeId, ts, metrics:{…}}` |
| 상향 | `cmd/ack` | `iiot.cmd.result` | `commandId` | JSON 원본 |
| 상향 | `shadow/reported` | `iiot.device.shadow.reported` | `edgeNodeId` | JSON 원본 |
| 하향 | `iiot.cmd.request.{site}` | → `…/cmd/req` | — | JWS 원본 |
| 하향 | `iiot.device.shadow.desired.{site}` | → `…/shadow/desired` (retain) | — | JSON 원본 |

- 공통 헤더: `site`, `groupId`, `edgeNodeId`, `deviceId`, `msgType`, `seq`, `brokerRecvTs`, `bridgeId`, `contractVer`
- 프로듀서: `acks=all`, idempotence, lz4. 하향 컨슈머 그룹 `bridge-{site}`.

접속 패키지 (P5 → P4, `kafka-connection-{site}.json`)

```json
{
  "site": "HHI-D01-P03",
  "bootstrapServers": "kafka-d01.hhi.local:9093",
  "principal": "bridge-HHI-D01-P03",
  "auth": "mtls",
  "topics": {
    "write": ["iiot.raw.HHI-D01-P03", "iiot.device.birth.HHI-D01-P03", "iiot.device.lifecycle",
              "iiot.device.health", "iiot.cmd.result", "iiot.device.shadow.reported"],
    "read": ["iiot.cmd.request.HHI-D01-P03", "iiot.device.shadow.desired.HHI-D01-P03"]
  },
  "caCert": "-----BEGIN CERTIFICATE-----…",
  "contractVer": "1.0"
}
```

### 2.6 IF-5 인증서 (EST, RFC 7030)

| 항목 | 값 |
|---|---|
| 경로 | `/.well-known/est/cacerts`, `simpleenroll`, `simplereenroll` |
| Subject | `CN={edge_node_id}, OU={group_id}` |
| SAN | `URI:urn:iiot:{group_id}:{edge_node_id}` |
| 키 | ECDSA P-256, clientAuth |
| 유효기간 | 365일, 만료 30일 전 갱신 시도 |
| 오류 | 401 토큰, 403 ID 불일치, 409 유효 인증서 있음, 503 PKI 불가 |

### 2.7 IF-6 번들

| 항목 | 값 |
|---|---|
| manifest | `application/vnd.oci.image.manifest.v1+json`, config `application/vnd.oci.empty.v1+json` |
| 번들 layer | `application/vnd.iiot.edge.bundle.layer.v1.tar+gzip` (`bundle.tar.gz`) |
| 설정 layer | `application/vnd.iiot.edge.config.layer.v1+yaml` (`edge-config.yaml`) |
| 서명 태그 | 같은 저장소의 `sha256-<hex>.sig`, layer `application/vnd.dev.cosign.simplesigning.v1+json` |
| 서명 값 | layer annotation `dev.cosignproject.cosign/signature` = base64(ECDSA P-256 / SHA-256 DER) |
| 검증 | payload의 digest가 대상과 같고 `cosign.pub`로 서명이 맞음. 서명 layer가 여럿이면 하나만 통과해도 됨 (키 교체) |

`bundle.yaml`

```yaml
apiVersion: iiot/v1
kind: EdgeBundle
version: 1.0.0
contractVer: "1.0"
minAgentVer: 1.0.0
services: [localbus, uplink, health, cmd, collector-opcua, collector-modbus, collector-lora]
```

`edge-config.yaml`

```yaml
apiVersion: iiot/v1
kind: EdgeConfig
edgeNodeId: WELD-EDGE-012          # 인증서 CN과 같아야 함
groupId: HHI-D01-P03
ring: ring-25
brokerUrl: mqtts://mqtt.p03.local:8883
profiles: [core, conn-opcua, cmd]
journal: { retainHours: 72, replayFactor: 5, rewindSeconds: 10, commitMs: 1000 }
devices:
  - deviceId: PLC-03
    connector: opcua
    endpoint: opc.tcp://10.20.3.13:4840
    scanIntervalMs: 1000
    tags:
      - { tag: weld/current,    nodeId: 'ns=3;s="DB10"."Weld"."Current"',   type: Float, engUnit: A }
      - { tag: weld/current_sp, nodeId: 'ns=3;s="DB10"."Weld"."CurrentSp"', type: Float, engUnit: A }
    command:
      base: 'ns=3;s="DB20"."Cmd"'
      whitelist:
        - { commandCode: 1201, tag: weld/current_sp, min: 80.0, max: 320.0 }
```

### 2.8 IF-7 호스트 ↔ 컨테이너

| 경로 | 용도 | 쓰는 쪽 |
|---|---|---|
| `/etc/iiot/certs/` | 엣지 인증서·키 | C15 → `uplink`(ro), `cmd`(인증서만) |
| `/etc/iiot/trust/` | `cmd-sign-*.pub`, `cosign.pub`, `ca-roots.pem` | C15 → `cmd`(ro) |
| `/etc/iiot/local/cmd-switch` | 로컬 명령 스위치 (`enabled`일 때만 켜짐) | 현장 조작 → `cmd`(ro) |
| `/opt/iiot/current/render/connectors/{deviceId}.yaml` | 장치별 커넥터 설정 | C15 → `collector-*`, `cmd`(ro) |
| `/var/lib/iiot/buffer/` | 업링크 저널 | `uplink` |
| `/run/iiot/host-metrics.json` | 호스트·컨테이너 지표 | C15 → `health`(ro) |
| `/dev/tpmrm0` | TPM | `uplink`만 (현재 compose에서 주석 처리) |

- `.env` 키는 7개뿐이다: `IIOT_REGISTRY`, `IIOT_BROKER_URL`, `COMPOSE_PROFILES`, `IIOT_JOURNAL_RETAIN_HOURS`, `IIOT_JOURNAL_REPLAY_FACTOR`, `IIOT_JOURNAL_REWIND_SECONDS`, `IIOT_CONTRACT_VER`
- `host-metrics.json` 필드: `ts`, `cpuPct`, `memPct`, `disk{rootPct, bufferPct}`, `clockOffsetMs`, `dockerVer`, `deployRev`, `configRev`, `certDaysLeft`, `unhealthy`, `restarts`, `containers[{name, state, health, restarts}]`

### 2.9 IF-8 운영 지표·콘솔

- Prometheus 텍스트, `/actuator/prometheus`, 공통 라벨 `site`·`component`·`instance`, 이름 `iiot_{component}_{대상}_{단위}`.
- 콘솔 인증은 OIDC, 역할 `viewer`·`operator`·`admin`. 변경 동작은 누가·언제·무엇을 감사 기록한다. (MUST)

### 2.10 스텁과 적합성 시험

| # | 스텁 | 제공 | 쓰는 파트 |
|---|---|---|---|
| 1 | 설비 시뮬레이터 | P1 | P3 |
| 2 | 사이트 스텁 (브로커 1개, STATE 발행, NCMD 송신) | P3 시험 키트 | P3 |
| 3 | 엣지 스텁 (Sparkplug 엣지 N대, 부하 생성 겸용) | P4 시험 키트 | P4, P5 |
| 4 | 개발 Kafka | P5 | P4 |
| 5 | raw 생성기 | P5 시험 키트 | P5 |
| 6 | 개발 EST | P4 (C20 dev 모드) | P2 |
| 7 | 개발 레지스트리 + 서명된 `hello` 번들 | P2 시험 키트 | P2, P3 |
| 8 | 명령 시험 서명기 | P3 시험 키트 | P3, P4 |

| 적합성 대상 | 기준 | 현재 |
|---|---|---|
| 엣지 (P3) | Sparkplug TCK edge profile + 사내 확장 | 미실행 |
| 브리지 (P4) | Sparkplug TCK host profile + 라우팅·헤더 | 라우팅·헤더만 |
| 시뮬레이터 (P1) | IF-1 주소·타입·핸드셰이크 | 통과 |
| 번들 (P2, P3) | R1–R11 위반 0, 서명 검증 | 통과 |
| Kafka (P5) | 토픽 카탈로그 차이 0 | 통과 |

---

## 3. P1 설비 시뮬레이터 (스펙 01)

> 개발·시험 전용. 인증이 없고 컨테이너가 root로 돈다. 운영 망에 두지 않는다.

### 3.1 구조 (`com.myiot.sim`)

| 패키지 | 클래스 | 역할 |
|---|---|---|
| (루트) | `SimRuntime` | 설정 읽기, 100ms 틱, PLC별 서버 열기·닫기 |
| `config` | `SimConfig` | `sim/v1` 설정, 템플릿 풀기 |
| `engine` | `SignalEngine`, `VirtualPlc`, `Tag`, `Model` | 신호 모델 8종 |
| `expr` | `Expr` | formula 모델·인터록 수식 평가 |
| `command` | `CommandProcessor`, `CmdField`, `CommandDriver` | 핸드셰이크·인터록, 시험용 가상 엣지 |
| `fault` | `Fault`, `FaultService` | 장애 9종 |
| `opcua` | `PlcOpcUaServer`, `PlcNamespace` | Eclipse Milo 0.6.14 |
| `modbus` | `ModbusTcpServer`, `WordCodec` | 직접 구현. 기능 코드 03·04·06·16 |
| `scenario` | `ScenarioService` | YAML 시간표 실행 |
| `mqtt` | `MqttModules` | 일반 MQTT 장치·LoRa LNS 흉내 (기본 꺼짐) |
| `api` | `ApiController` | REST |

### 3.2 가상 PLC

| 템플릿 | 태그 수 | 예 |
|---|---|---|
| `weld-robot` | 12 | PLC-03. OPC UA 4842, Modbus 1504 → 504 |
| `pump` | 8 | PUMP-01. OPC UA 4841, Modbus 1503 → 503 |
| `generic` | 1–1000 (기본 100) | `Tag0001`부터. 부하용 `sim-load-20x250.yaml` |

- 신호 모델: `constant`, `sine`, `ramp`, `randomWalk`, `step`, `counter`, `csvReplay`, `formula`
- 결정성: 값은 seed·태그 이름·틱 번호로만 정해진다. 벽시계는 SourceTimestamp에만 쓴다.
- PLC-03 주요 태그: `Current`(sine 180–260 A, HR 100), `Voltage`(HR 102), `CurrentSp`(명령 1201, HR 104), `VoltageSp`(명령 1202, HR 106), `Run.State`(step 0 → 1 → 2, HR 110)

### 3.3 명령 처리

- `CMD_REQ`가 0 → 1로 바뀌는 순간의 SEQ·CODE·VALUE로 판정한다.
- 수락: `ackDelayMs`(150ms) 뒤 ACK, `doneDelayMs`(600ms) 뒤 값 적용·RESULT·DONE.
- 판정 순서: ① `HB_EDGE` 5초 정지 → 사유 9, ② `cmdReject` 장애, ③ 허용되지 않은 CODE → 사유 5, ④ 인터록(PLC-03: State ≠ 1 → 3, 값 범위 밖 → 4).
- 같은 `CMD_SEQ`는 다시 실행하지 않고 직전 결과를 돌려준다.

### 3.4 장애 주입 (`POST /api/faults`)

| kind | 효과 |
|---|---|
| `disconnect` | PLC 서버를 닫았다가 다시 엶 |
| `quality` | StatusCode를 BAD·UNCERTAIN으로 |
| `freeze` | 값과 SourceTimestamp 정지 |
| `clockSkew` | SourceTimestamp에 오차 (기본 5000ms) |
| `slow` | 응답 지연 (기본 1000ms) |
| `burst` | 100ms마다 값 변경 |
| `cmdTimeout` | ACK·NAK를 보내지 않음 |
| `cmdReject` | 지정 사유로 NAK |
| `readbackDrift` | `CMD_RESULT`에 drift 가산 |

### 3.5 API

| 묶음 | 경로 |
|---|---|
| PLC·태그 | `GET /api/plcs`, `GET /api/plcs/{deviceId}/tags[/{name}[/trend]]`, `PUT …/model`, `PUT`·`DELETE …/value` |
| 명령 | `GET /api/plcs/{deviceId}/command`, `POST …/command/test`, `GET /api/commands` |
| 장애 | `GET`·`POST /api/faults`, `DELETE /api/faults/{id}` |
| 시나리오 | `GET /api/scenarios`, `POST /api/scenarios/{name}/run?speed=`, `GET`·`DELETE /api/scenarios/runs[/{id}]` |
| 정보 | `GET /api/info`, `GET /api/templates` |

### 3.6 수용 기준

| ID | 항목 | 상태 |
|---|---|---|
| S1-01 | OPC UA 클라이언트 접속·탐색·구독 | 단위 통과. 타 제품 클라이언트 미확인 |
| S1-02 | 주소·타입 검사 | 통과 |
| S1-03 | 20대 × 250개, 1초, 지터 p95 100ms, 1시간 | 일부 (약 80초, p95 0.28ms) |
| S1-04 | 같은 seed → 같은 값 열 | 통과 |
| S1-05–07 | 명령 수락·거부·무응답·재읽기 불일치·SEQ 재전송 | 통과 |
| S1-08 | `disconnect` 10분 후 복귀 | 일부 (60배속) |
| S1-09 | Modbus REAL = OPC UA 값 | 통과 |
| S1-10 | 시나리오 7종 | 통과 |

- 하지 않은 것: coil·discrete input, OPC UA 보안(None·익명만), 화면 5종의 브라우저 확인, REST로 바꾼 값의 저장.

---

## 4. P2 엣지 배포 에이전트 C15 (스펙 02)

### 4.1 패키지

| 경로 | 역할 |
|---|---|
| `cmd/iiot-agent/` | CLI·데몬. `prod` 태그 빌드는 `--dev`를 거부 |
| `cmd/bundlectl/` | 번들 게시·검증·정책 검사 |
| `internal/agent/` | enroll, sync·apply·rollback, renew, health·metrics, status·diag, run 루프 |
| `internal/state/` | `state.json`, 상태 기계 |
| `internal/oci/` | OCI Distribution 클라이언트, 서명 형식 |
| `internal/policy/` | compose 정책 R1–R11 |
| `internal/edgeconfig/`, `internal/render/` | `edge-config.yaml` 검증, `.env`·커넥터 파일 렌더링 |
| `internal/est/`, `internal/estmock/` | EST 클라이언트, 모의 서버 |
| `internal/keys/` | 키 공급자. TPM은 자리만 있음, 개발은 PEM |
| `internal/dockerx/` | `docker`, `docker compose` 실행 |
| `packaging/` | `iiot-agent.service`, `build-deb.sh`, `golden-image/`(스크립트만) |

- 외부 의존성은 `gopkg.in/yaml.v3`, `smallstep/pkcs7` 두 개다.

### 4.2 CLI

| 명령 | 주요 옵션 | 종료 코드 |
|---|---|---|
| `enroll` | `--edge`, `--registry`, `--ra`, `--token`, `--sync-interval 5m`, `--health-interval 20s`, `--cert-check-interval 24h`, `--health-gate 120`, `--keep-releases 3` | 10 토큰 오류, 11 ID 불일치, 12 PKI 불가 |
| `sync` | — | 20 번들 오류(서명·정책·`minAgentVer`·설정 불일치·레지스트리), 21 적용 실패 후 롤백 |
| `rollback` | — | 22 롤백 불가 |
| `renew`, `status [--json]`, `diag --out`, `run`, `version` | — | `status`는 RUNNING이고 전부 healthy일 때만 0 |

- 토큰을 생략하거나 `-`로 주면 표준 입력에서 읽고 디스크·로그에 남기지 않는다.

### 4.3 경로

| 경로 | 내용 |
|---|---|
| `/etc/iiot/agent.yaml` | `registry`, `intervals.*`, `dev` |
| `/opt/iiot/releases/{digest}/` | 풀린 릴리스 (최근 3개) |
| `/opt/iiot/current` | Compose 프로젝트 디렉터리 (심볼릭 링크) |
| `/var/lib/iiot/state.json` | 상태, `pending`, `failed`, `rejected`, `deployRev`, `configRev` |
| `/run/iiot/host-metrics.json` | 지표 파일 (임시 파일 → rename) |

### 4.4 동기화·적용

1. `iiot/edge-config/{edge 소문자}:current`를 받고 서명·스키마·ID를 검증한다.
2. `ring` 값으로 `iiot/edge-bundle:{ring}`을 받고 서명을 검증한다.
3. 메모리에서 R1–R11과 `minAgentVer`를 검사한다. 통과한 것만 디스크에 푼다.
4. 렌더링 → 이미지 레지스트리 고정 확인(`docker compose config --images`) → `current` 링크 교체 → `pull` → `up -d --wait --wait-timeout 120 --remove-orphans` → 꺼진 프로파일 컨테이너 삭제 → 기록.
5. 실패하면 링크를 되돌리고 직전 조합으로 다시 올린다.

- 적용 전에 `pending`을 기록한다. 도중에 전원이 끊기면 다음 실행이 링크를 마지막 성공 릴리스로 되돌리고 처음부터 다시 한다.
- 설정만 바뀌면 `/opt/iiot/`를 마운트한 컨테이너를 에이전트가 재시작한다.
- 헬스 감시: 20초 주기, 2회 연속 unhealthy면 `docker restart`. unhealthy·정지 컨테이너가 있거나 인증서 잔여 7일 이하면 `DEGRADED`.
- 인증서: 24시간마다 확인, 잔여 30일 이하면 같은 키로 `simplereenroll`, 성공 시 `uplink` 재시작.

### 4.5 `bundlectl`

| 명령 | 동작 |
|---|---|
| `push-bundle --dir --ref --key [--plain-http] [--no-policy]` | 정책 위반이 있으면 올리지 않음 |
| `push-config --file --ref --key [--plain-http] [--no-validate]` | 스키마 검증 실패 시 올리지 않음 |
| `verify --ref --pub` | 서명 검증 |
| `policy --compose compose.yaml` | R1–R11 검사. 위반 시 종료 코드 1 |

### 4.6 수용 기준 (`testkit/tests/acceptance.sh`, PASS 78 / FAIL 0)

| ID | 항목 | 상태 |
|---|---|---|
| S2-01 | 새 PC에서 `enroll` 1회 | 확인 (8초, hello 번들) |
| S2-02–03 | 만료·재사용 토큰, 다른 ID | 확인 (종료 10, 11) |
| S2-04–06 | 서명 없는 번들, 포트 게시, 헬스 미통과 | 확인 (20, 20, 21 + 롤백) |
| S2-07 | 컨테이너 hang | 확인 (74초, 기준 90초) |
| S2-08–11 | 레지스트리 중단, 수동 삭제, 프로파일 변경, 다른 엣지 설정 | 확인 |
| S2-12 | 잔여 30일 인증서 | 일부 (데이터 유실 없음은 미확인) |
| S2-13 | 적용 중 전원 차단 | 일부 (`kill -9`로 대신) |
| S2-14 | 지표 파일 | 확인 |

- 하지 않은 것: TPM·PKCS#11, 골든 이미지 빌드, deb의 실제 호스트 설치, Harbor Bearer 인증, 운영 기본 간격의 장시간 시험, rpm.

### 4.7 신규 엣지 PC 등록: 지금 되는 것과 안 되는 것

사람이 엣지 PC로 들고 가는 것은 **1회용 등록 토큰**뿐이다. 개인키는 엣지에서 만들고 밖으로 나가지 않는다.

현행 절차 (개발 모드에서 확인된 경로, `integration/up-agent.sh`)

| # | 어디서 | 동작 | 수단 |
|---|---|---|---|
| 1 | 사이트 콘솔 | 엣지 등록 `POST /api/edges` `{edgeNodeId, ring, org}` | 화면 또는 API |
| 2 | 사이트 콘솔 | 엣지 설정 저장 `PUT /api/edges/{edge}/config` → 게시 `POST …/config/publish` | 화면 또는 API |
| 3 | 사이트 콘솔 | 토큰 발급 `POST /api/edges/{edge}/tokens` (24시간, 원문은 응답에서 1회만) | 화면 또는 API |
| 4 | 엣지 PC | `iiot-agent enroll --edge … --registry … --ra …` (토큰은 표준 입력) | CLI |
| 5 | 엣지 PC | 키 생성 → CSR(`CN`만) → C20 발급 → 인증서의 CN·OU·SAN 검증 | 자동 |
| 6 | 엣지 PC | 번들 2종 수신·서명 검증·정책 검사 → 렌더링 → 기동 → 헬스 게이트 | 자동 |
| 7 | 엣지 PC | `iiot-agent status` | CLI |

점검 결과

| 항목 | 판정 | 근거 |
|---|---|---|
| CLI 1회로 초기 등록 | 개발 모드에서 가능 | S2-01 확인. `up-agent.sh`가 실제 사이트 콘솔·C20·레지스트리와 묶어 실행 |
| 토큰 오류·ID 불일치 처리 | 가능 | 종료 10, 11 |
| CLI 관리 (상태·동기화·롤백·갱신·진단) | 가능 | `status`, `sync`, `rollback`, `renew`, `diag`, `version` |
| 수동 동기화 | 가능 | `iiot-agent sync`가 엣지 설정 → 공통 번들 순으로 받아 검증·적용. 데몬 실행 중에 쳤을 때의 겹침 처리는 README에 없음 |
| 수동 인증서 갱신 | 명령은 있음 | `iiot-agent renew` (종료 0, 12). 잔여 30일 조건을 무시하고 즉시 갱신하는지는 README에 없음 |
| 대시보드형 화면 | 없음 | `status`는 한 번 출력하고 끝남. 수집 상태(장치별 연결·수집 시각)는 C15가 볼 수단이 없음 |
| 엣지 여러 대 동시 기동 | 없음 | `up-agent.sh`는 컨테이너 이름 `iiot-edge-host`, 엣지 `WELD-EDGE-012` 고정. 등록 정보를 담는 볼륨도 붙이지 않음 |
| 수집 모듈 추가 배포 | 이미지 재빌드 필요 | 드라이버 3종이 `iiot/collector` 이미지에 내장. jar만 따로 넣는 경로 없음 |
| 인증서 자동 갱신 | 가능 | 잔여 30일 이하에서 `simplereenroll` |
| **골든 이미지(운영 빌드)에서 등록** | **지금은 불가** | deb는 `prod` 태그로 빌드돼 `--dev`를 거부하는데, 운영용 TPM 키 공급자가 없어 종료 12로 멈춤 |
| 골든 이미지 자체 | 없음 | 레시피 스크립트만 있고 빌드·실행한 적 없음 |
| deb 설치, systemd 기동 | 미확인 | 빌드만 확인. 유닛 파일은 있음 (`ExecStart=/usr/bin/iiot-agent run`, `Restart=always`) |
| 신뢰 앵커 배치 | 주체 미정 | 시험 컨테이너는 entrypoint가 `/trust-src`에서 복사. 실제 호스트에서 누가 넣는지 정해지지 않음 |
| 운영 레지스트리 접속 | 불가 | 익명·Basic만 지원. Harbor Bearer 흐름 없음. `--plain-http`와 사설 CA는 `--dev` 전용 |
| 등록 해제·초기화 | 명령 없음 | 명령 목록에 unenroll·reset 없음 |
| 디스크 교체 후 재등록 | 절차 없음 | 로컬 인증서 없이 409를 받으면 종료 12 + "RA에서 폐기" 안내뿐 |
| 접속 주소 변경 | 명령 없음 | 레지스트리 주소는 `agent.yaml`에 저장. 바꾸는 명령 없음 |
| 사전 점검 | 명령 없음 | DNS·시각·TPM·디스크를 등록 전에 보는 수단 없음 |
| 사이트 쪽 CLI | 없음 | 등록·토큰 발급은 콘솔 화면 또는 REST. `iiot-site`는 설치 명령만 |
| 폐기 | 부분 | 콘솔 DB 기록과 C20 갱신 거부까지. 브로커는 폐기 인증서를 만료 전까지 받음 |
| 등록 중 로컬 명령 스위치 | 주의 | `up-agent.sh`는 `cmd-switch`를 `enabled`로 미리 써 둠. 운영 기본값은 꺼짐이어야 함 |

- 결론: **흐름과 CLI 뼈대는 맞게 만들어져 있고, 운영 골든 이미지에서 돌리기 위한 마지막 구간이 비어 있다.** 보완 사양은 §11 B14.

---

## 5. P3 엣지 런타임 C01–C05 (스펙 03)

### 5.1 모듈

| 경로 | 내용 |
|---|---|
| `edge-common/` | `LocalBus`, `ConnectorFiles`, `ModbusCodec`, `InternalApi` |
| `localbus/` | Mosquitto 설정, ACL, 계정 생성 entrypoint |
| `collector/` | C01. 드라이버 opcua·modbus·lora, 이미지 1개. `COLLECTOR_DRIVER`로 선택 |
| `uplink/` | C03. `journal/`, `UplinkEngine` |
| `cmd-agent/` | C04. `G4Verifier`, `plc/Handshake`, `PlcLink`(OPC UA·Modbus), `History` |
| `health-agent/` | C05. `SysBuilder`, `ShadowPolicy` |
| `testkit/` | 사이트 스텁, `sign-cmd`, `journal-inspect`, `policy-check`, 가짜 PLC |
| `bundle/` | `bundle.yaml`, `compose.yaml`, `config/`, `trust/`, `ci/build-bundle.sh` |
| `dev/` | `compose.dev.yaml`, `up.sh`, `smoke.sh` |

- 이미지 5종: `iiot/mosquitto`, `iiot/uplink-agent`, `iiot/health-agent`, `iiot/cmd-agent`, `iiot/collector`.

### 5.2 C01 수집 커넥터

- 장치마다 전용 스레드. 기동·재연결 시 `birth` → `conn(true)`, 주기마다 **변경분만** `raw`.
- 끊기면 `conn(false, reason)` 후 1–30초 지수 백오프.
- 설정: `connectors/{deviceId}.yaml`. 파일명이 `deviceId`와 다르면 무시한다.

### 5.3 C03 업링크

| 항목 | 동작 |
|---|---|
| 저널 | raw·birth·conn·sys를 먼저 쓴 뒤 전송. 명령·ACK·섀도는 저널 제외 |
| 세그먼트 | `seg-YYYYMMDDHH.db`, 커서 `cursor.db`, WAL, `synchronous=NORMAL`, 1초 또는 500건 커밋 |
| 상태 | `LIVE` / `HOLD` / `REPLAY`. `GET /actuator/health`의 `journalState`로 확인 |
| REPLAY | 끊긴 시각 − `rewindSeconds`(10)로 되감아 `is_historical=true`, 실시간 유입률 × `replayFactor`(5) 이하 |
| Sparkplug | NBIRTH → DBIRTH → DDATA(256KB 초과 시 분할) → DDEATH. NCMD Rebirth 시 전부 재발행. Will = NDEATH |
| ID | 엣지 인증서에서 `{E}`·`{G}`를 읽는다. `.env`에 엣지 ID를 넣지 않는다 |
| 코덱 | Eclipse Tahu가 아니라 계약 라이브러리의 `SparkplugCodec` |

### 5.4 C04 명령

- 흐름: `RECEIVED` → G4 검사 1–7 → 핸드셰이크(ACK·NAK 2초) → `EXECUTED` → 재읽기 → `VERIFIED` 또는 `E_READBACK`.
- 장치별 직렬 실행. TTL 초과 시 `EXPIRED`. `HB_EDGE`는 장치마다 1초에 1회.
- 처리 이력(`History`)은 볼륨 `cmd-data`(`/var/lib/iiot/cmd`)에 남겨 재기동 뒤에도 중복을 거부한다.

### 5.5 C05 헬스·섀도

- `host-metrics.json`, 저널 지표, `local/v1/conn`, 수집 오류, 스위치 상태를 모아 60초마다 `local/v1/sys`로 낸다.
- 섀도는 `scanIntervalMs`와 `logLevel`만 적용한다. 나머지는 `NOT_ALLOWED`로 보고한다.

### 5.6 시험 키트

| 도구 | 용도 |
|---|---|
| 사이트 스텁 (`TESTKIT_MODE=site-stub`, 8185) | STATE 전환, Rebirth 요청, 명령 서명 발행 `POST /cmd` |
| `sign-cmd` | 개발 키로 JWS 생성 |
| `journal-inspect` | id 빈틈(유실)·중복·순서 역전·커서 검사. 위반 시 종료 코드 1 |
| `policy-check` | R1–R11, 허용 `.env` 키 |
| 가짜 PLC (`TESTKIT_MODE=fake-plc`) | Modbus TCP 504, 인터록, `POST /fakeplc/fault/{…}` |

- 개발 프로파일: `dev-stub`(사이트 스텁 + Mosquitto), `dev-fakeplc`, `dev-sim`(스펙 01 시뮬레이터), `dev-lora`(LNS 흉내).
- CI: `bundle/ci/build-bundle.sh` 단계 `build` → `push` → `assemble` → `check` → `publish`. 환경변수 `REGISTRY`, `RING`, `COSIGN_KEY`, `TRUST_DIR`, `BUNDLECTL`, `PLAIN_HTTP`, `OUT`.

### 5.7 수용 기준 (S3-01–S3-18)

| 상태 | 항목 |
|---|---|
| 확인 (9) | S3-04, 06, 08, 11, 12, 13, 14, 15, 16 |
| 부분 (5) | S3-05(속도 한도만), S3-07(NCMD 재발행만), S3-10·17·18(단위만) |
| 미확인 (4) | S3-01 TCK, S3-02 성능, S3-03 72시간 중단, S3-09 전원 차단 |

- 하지 않은 것: TPM, OPC UA 보안 정책, `vendor-*` 어댑터, 링 승격·링 단위 롤백, `bundle.yaml` JSON Schema.

---

## 6. P4 DMZ 사이트 스택 (스펙 04 v1.1)

### 6.1 구성

| 구성요소 | 이미지 | 포트 (컨테이너 → 호스트) |
|---|---|---|
| C06 `site-broker` | `emqx/emqx:5.8.3` | 8883, 8884, 8885, 18083 |
| C07 `bridge` | `iiot/bridge:dev` | 8081 (관리 API, 미게시) |
| C20 | `iiot/est-proxy:dev` | 8443 → 8443 |
| C08 (프로파일 `ext`) | `iiot/ext-adapter:dev` | 8082 (미게시) |
| 콘솔 API / 화면 / DB | `iiot/site-console-api:dev`, `iiot/site-console-ui:dev`, `postgres:16-alpine` | 80 → 3001 |
| 레지스트리 | `registry:2` | 5000 → 5000 |
| 스텁 (프로파일 `stubs`) | `apache/kafka:3.9.0`, `iiot/edge-stub:dev` | — |

### 6.2 설치

```
docker compose -f shared/dev-pki/compose.yaml run --rm pki-init
IIOT_DOCKER_LOCK=/tmp/iiot-docker.lock ./iiot-site install -f site.yaml --dev [--stubs]
```

- `install/lib/render.py`가 `site.yaml`로 `install/.render/`에 `emqx.conf`, `acl.conf`, `api_keys`, `.env`, `conn/`을 만든 뒤 `docker compose up -d` 한다.
- 명령: `install`, `render`, `status`, `logs`, `down`, `compose`.

`site.yaml`

```yaml
apiVersion: iiot/v1
kind: SiteConfig
site: HHI-D01-P03
dns: { broker: mqtt.p03.local, ra: est.p03.local, registry: harbor.p03.local, console: site-console.p03.local }
broker:
  nodes: 1
  licenseFile: /etc/iiot-site/emqx.lic       # Enterprise 전용
  bridgeQueueLen: 200000
  edgeMessagesRate: "2000/s"
  edgeMaxConnRate: "10/s"
  extMessagesRate: "100/s"
bridge:
  hostId: bridge-HHI-D01-P03
  kafkaOfflineAfterMs: 5000
  kafka: { packageFile: /etc/iiot-site/bridge-conn.json }
ra: { mode: dev, pkiUrl: https://pki.hd.local/api, tokenTtlHours: 24 }   # dev는 --dev 설치에서만
registry: { upstream: harbor.hd.local }
ext: { enabled: false }
console: { oidcIssuer: https://sso.hd.local/realms/iiot }
```

### 6.3 C07 브리지 (`com.myiot.site.bridge`)

| 클래스 | 역할 |
|---|---|
| `Routing` | 라우팅 표, `_sys/*` → health JSON |
| `EdgeSessions` | 엣지별 seq 연속성, Rebirth 요청 (60초 제한) |
| `UplinkRouter` | `is_historical` 판정 |
| `KafkaConnection` | 접속 패키지 검증, mTLS PEM |
| `KafkaHealthRule` | produce 실패 → STATE offline, 10초 연속 성공 → online |
| `MessageTrace` | 엣지별 최근 200건 머리 정보 |
| `LeaderElector` | 리더 선출 (Kubernetes용, Compose에서는 미동작) |

관리 API (8081, 헤더 `X-Admin-Token`)

| 경로 | 용도 |
|---|---|
| `GET /admin/status`, `GET /admin/edges[/{edge}]` | 상태 |
| `POST /admin/edges/{edge}/rebirth[?force=true]` | Rebirth 요청 |
| `POST`·`DELETE`·`GET /admin/edges/{edge}/trace` | 흐름 추적 (동시 5대, 30분 뒤 자동 중지) |
| `POST /admin/state/republish` | STATE 재발행 |
| `POST /admin/failover` | Compose에서는 409 |
| `GET /admin/events?type=&edge=` | 이벤트 |

- 지표: `iiot_bridge_mqtt_received_total`, `iiot_bridge_kafka_produced_total`, `iiot_bridge_produce_latency_seconds`, `iiot_bridge_seq_gap_total`, `iiot_bridge_state_offline_seconds_total`, `iiot_bridge_rebirth_sent_total`, `iiot_bridge_state_online`, `iiot_bridge_internal_queue_size`, `iiot_bridge_downlink_*`
- 토픽은 미리 있어야 한다. 브리지는 만들지 않고 describe로 기다린다.
- 실패 레코드는 순서를 지켜 다시 보낸다 (유실 0, 중복 가능).

### 6.4 C20 (`com.myiot.site.est`)

- 클래스: `EnrollService`, `Registry`(인터페이스. 2차에 C11로 교체 가능), `PkiIssuer`.
- 데이터는 콘솔 DB의 `edge`, `enroll_token`, `cert`, `cert_event` 테이블을 직접 읽고 쓴다.
- `ra.mode: dev`: 개발 CA로 서명. `IIOT_INSTALL_PROFILE=dev`가 아니면 거부. `EST_VALIDITY_OVERRIDE`로 유효기간 단축 가능.
- `ra.mode: pki`: `POST {pkiUrl}/certificates`. 가정한 REST 계약이며 미검증.

### 6.5 C08 (`com.myiot.site.extadapter`)

- `ext/v1/#`을 영속 세션·QoS 1로 구독하고, ext 계정마다 가상 엣지 `EXT-{이름}-01`로 재발행한다.
- 가상 엣지마다 발행 연결을 따로 두어 NDEATH Will을 건다.
- 매핑은 콘솔에서 15초마다 받는다 (`GET /api/internal/ext-sources`).
- `Spool`: 가상 엣지별 JSON lines 파일, 24시간·용량 한도, fsync 없음.

### 6.6 사이트 콘솔 (`com.myiot.site.console`)

| 클래스 | 역할 |
|---|---|
| `SiteConfig`, `Hocon` | 원본 렌더링·기대값 계산, 작은 HOCON 파서 |
| `BrokerOpsService`, `EmqxClient` | 브로커 조작. `guard`가 `/publish`를 막음 |
| `RegistryRules`, `EdgeConfigValidator`, `OciPublisher` | 간이 레지스트리, 엣지 설정 검증·게시 |
| `WizardService` | 설치 마법사 6단계 |

| 최소 역할 | 주요 API |
|---|---|
| viewer | `GET /api/overview`, `/api/edges[/{edge}[/config|/trace]]`, `/api/broker/{listeners,metrics,clients,acl-denials,config,license,retained,diff}`, `/api/bridge/{status,events}`, `/api/certs`, `/api/deploy`, `/api/ext/{sources,status}`, `/api/alerts`, `/api/audit`, `/api/wizard` |
| operator | 엣지 등록·수정, 토큰 발급·삭제, `PUT …/config`, `POST …/config/{validate,import-csv,publish}`, `POST …/{rebirth,disconnect}`, 추적 시작·중지, `POST /api/certs/{serial}/revoke`, `POST /api/alerts/{id}/ack` |
| admin | 엣지 삭제, `PUT /api/broker/limits`, `POST /api/broker/{apply,diff/revert}`, `DELETE /api/broker/retained`, `POST /api/broker/sessions/{clientId}/purge`, ext 소스 관리, `POST /api/{preflight,postflight,wizard}/run`, `POST /api/kafka/package` |

- 설정 어긋남 검사: 리스너, zone 값, 전역 `mqtt`, ACL 규칙, 권한 소스. zone은 REST로 읽을 수 없어 확인용 접속(`site-console-{site}-cfgcheck-{zone}`)으로 읽는다.
- retained 삭제 허용 범위: `spBv1.0/STATE/#`, `iiot/v1/+/+/shadow/#`. 범위 밖은 400.
- 사후 점검: 콘솔 안의 스텁 엣지 `CHECK-EDGE-999`가 등록 → 토큰 → EST → 8883 접속 → STATE → BIRTH·DATA → 브리지 Kafka ack까지 수행한다.

### 6.7 엣지 스텁 (`testkit/edge-stub`)

- 환경변수: `STUB_SITE`, `STUB_BROKER_URL`, `STUB_CERT_MODE`(`ca`·`dir`·`est`), `STUB_EDGES`, `STUB_DEVICES`, `STUB_TAGS`, `STUB_PERIOD_MS`, `STUB_REPLAY_FACTOR`
- 제어: `POST /stub/{start,stop,load,storm}`, `POST /stub/edges/{E}/seq-gap?skip=`, `POST /stub/edges/{E}/probe?kind=cross-edge|dcmd|foreign-group`

### 6.8 수용 기준 (S4-01–S4-23, 스모크 PASS 120 / FAIL 0)

| 상태 | 항목 |
|---|---|
| 확인 | S4-01 설치·마법사(44초), 03 다른 엣지 토픽 거부, 04 DCMD 거부, 06 Kafka 차단(5.9초 offline, 10.6초 online), 07 seq 누락, 08 BIRTH, 11–12 등록·폐기, 14–16 ext·어댑터·역할, 17–23 어긋남·한도·retained·세션 큐·추적·라이선스 경보 |
| 부분 | S4-02 (TCK 미실행), S4-13 (실제 C15와 미연동) |
| 미확인 | S4-05 브리지 강제 종료, S4-09 50대 × 5,000태그, S4-10 50대 동시 재접속 |

- 하지 않은 것: Helm, 브리지 이중화, NTP·로그 수집기, PKI 폐기 전달, 브로커의 CRL·OCSP 확인, 엣지별 발행률 한도 경보.
- 알려진 한계: 세션 큐 길이는 새 세션부터 적용, 세션 큐 비우기는 세션 자체를 지움, 한도 변경이 `.render/emqx.conf`를 다시 만들지 않음, 어긋남 경보는 자동으로 닫히지 않음.

---

## 7. P5 Kafka 영역 (스펙 05 v1.1)

### 7.1 구성

| 경로 | 내용 |
|---|---|
| `catalog/` | `topics.yaml`(원본), `acls.yaml`(원본), `acls.dev.yaml`(개발 덧씌움), `sites.yaml`(콘솔 관리) |
| `install/` | `kafka-area.yaml`(단일 노드), `kafka-area.3node.yaml`, `iiot-kafka`, `compose/`, `test/` |
| `catalog-core/` | 카탈로그·ACL 모델, 차이 계산, 운영 규칙, 접속 패키지, AdminClient |
| `console/api/`, `console/ui/` | 콘솔 API, 화면 K1–K10 |
| `testkit/` | `raw-gen`, `cmd-pub`, `catalog-check` |

`kafka-area.yaml`

```yaml
apiVersion: iiot/v1
kind: KafkaAreaConfig
division: D01
bootstrap: kafka-d01.hhi.local:9093
cluster:
  controllers: 1
  brokers: 1
  storageGbPerBroker: 20
  defaults: { replicationFactor: 1, minInsyncReplicas: 1 }
auth: { mode: mtls, caFile: /etc/iiot-kafka/ca.pem }   # Compose 설치는 mtls만
schemaRegistry: { upstream: https://schema.hd.local }
console: { oidcIssuer: https://sso.hd.local/realms/iiot }
contractVer: "1.0"
dev: { pkiDir: ../../../shared/dev-pki/out, kafkaHeapMb: 384, consoleUiPort: 3002,
       devOverlay: true, plaintextListener: false, schemaRegistry: false }
```

### 7.2 설치 도구 `iiot-kafka`

| 명령 | 동작 |
|---|---|
| `install -f kafka-area.yaml [--apply]` | 설치. `--apply`는 카탈로그 적용까지 |
| `onboard {site} -o {file}` | 토픽 7개 + ACL 10건 생성, 접속 패키지 저장 |
| `check --overlay acls.dev.yaml` | 카탈로그 검사 (차이 1, 실행 오류 2) |
| `testkit raw-gen …` | 브리지처럼 raw·birth·lifecycle·health에 씀 |
| `testkit cmd-pub --dev --site --edge --device --tag --value --value-type` | 명령 시험 발행 (`dev-test` 계정) |
| `testkit catalog-check --offline --production` | CI용 카탈로그 검사 |
| `status`, `down -v` | 상태, 내리기 |

- 토픽·ACL 목록은 아키텍처 문서 §8.2–§8.3과 같다.

### 7.3 콘솔

| 화면 | 최소 역할 | 주요 API |
|---|---|---|
| K1 설치 점검 | admin | `/api/install/{check,apply}`, `/api/cluster/{diff,diff/revert,info,admin-use}` |
| K2 대시보드 | viewer | `/api/overview` |
| K3 토픽 카탈로그 | admin | `/api/catalog/{diff,apply,history,reload}`, `/api/topics/usage`, `DELETE /api/topics/{name}` |
| K4 사이트 | operator | `/api/sites/*`, `/api/sites/{site}/package` |
| K5 계정·ACL | admin | `/api/acls[/diff|/apply]` |
| K6 컨슈머 그룹 | viewer (재설정 admin) | `/api/groups/*`, `…/offsets/{preview,reset}` |
| K7 레코드 뷰어·키 추적 | operator | `/api/records[/export]`, `/api/trace` |
| K8 DLQ·미매핑 | operator (삭제 admin) | `/api/{dlq,unmapped}/{summary,purge}`, `/api/edges/{site}/{edge}/retire` |
| K9 스키마 | viewer | `/api/schemas[/sync]` |
| K10 경보·감사 | viewer | `/api/alerts*`, `/api/audit` |

- 역할 규칙은 `RoleRules.java` 한 곳에 있다.
- 레코드 뷰어는 alias를 birth 토픽으로 이름으로 바꿔 보여 준다. 500건·1시간을 넘는 조회는 거부한다.
- 활성 그룹과 `bridge-*` 그룹의 오프셋 재설정은 거부한다. 레코드 삭제는 DLQ·미매핑만 된다.
- 사이트 상태: 대기 → 수신 중 → 무수신(마지막 수신 뒤 5분) / 중지.

### 7.4 수용 기준 (S5-01–S5-22)

| 상태 | 항목 |
|---|---|
| 확인 | S5-01, 02, 04, 05, 08, 09, 11, 12, 13, 15, 16, 17, 18, 20, 21, 22 |
| 일부 | S5-03 (실제 브리지 미연결), 06 (복제 부족 경보 미대기), 10·19 (실제 compact 미대기), 14 (정적 설정은 되돌리지 못함) |
| 미확인 | S5-07 최악 부하 12.5MB/s 1시간 |

- 하지 않은 것: Strimzi·Helm, MirrorMaker 2, Kafka Connect, 외부 통지, Apicurio 프로필 실행.

---

## 8. 허브 stub (`l4-it/hub-stubs`)

| 대신하는 것 | stub 동작 | 입력 → 출력 |
|---|---|---|
| C09 | alias 복원, StdRecord 기록 | `iiot.raw.*`, `iiot.device.birth.*` → `iiot.std.{site}`, `iiot.unmapped.{site}`, `iiot.dlq.{site}` |
| C13 | 정적 `config/bindings.yaml` | — |
| C14 | 자산·메트릭별 최신값 메모리 보관 | `/api/std/latest` |
| C16 → C17 | UNS 경로별 현재값 | `/api/uns` |
| C18 → C19 | Shell `urn:hhi:aas:{assetId}`, Submodel `OperationalData`, Property | `/api/aas/shells[/{id}/submodels/OperationalData]` |

- 주체 `c09-ingest`, 컨슈머 그룹 `c09-ingest-stub`, `c16-uns-stub`. 화면 `http://localhost:3003` (2초 갱신).

`bindings.yaml` (자산 `AST-000731`, 원천 `HHI-D01-P03` / `WELD-EDGE-012` / `PLC-03`)

| 원천 태그 | 메트릭 ID | 단위 | UNS (…/robot-07/) | AAS idShort |
|---|---|---|---|---|
| `weld/current` | `WELD_CURRENT` | A | `current` | `WeldingCurrent` |
| `weld/voltage` | `WELD_VOLTAGE` | V | `voltage` | `WeldingVoltage` |
| `weld/current_sp` | `WELD_CURRENT_SP` | A | `current-setpoint` | `WeldingCurrentSetpoint` |

---

## 9. 통합 실행 (`integration/`)

### 9.1 `up.sh` 6단계

| 단계 | 동작 |
|---|---|
| 1/6 | 개발 PKI 생성 |
| 2/6 | `iiot-kafka install --apply` → `iiot-kafka onboard HHI-D01-P03 -o .run/bridge-conn.json` |
| 3/6 | `.run/site.yaml` 생성(없을 때만) → `iiot-site install --dev` → 브리지 컨테이너만 `iiot-it`에 연결 |
| 4/6 | 시뮬레이터 이미지 빌드 → 엣지 런타임을 개발 모드로 기동(`bundle/compose.yaml` + `dev/compose.dev.yaml` + `edge.override.yaml`) → 사이트 브로커를 `iiot-edge_edge-uplink`에 별칭 `mqtt.p03.local`로 연결 → `cmd-switch`에 `enabled` 기록 |
| 5/6 | 허브 stub 기동 |
| 6/6 | 사이트 콘솔에 로그인 → `WELD-EDGE-012`를 `ring-25`로 등록 |

- 이 경로는 C15를 쓰지 않는다. C15 방식은 `up-agent.sh`가 privileged 컨테이너 `iiot-edge-host` 안에서 `iiot-agent enroll`을 돌린다 (개발 전용).
- 확인: `integration/check.sh --cmd` (값 흐름 + 명령 왕복), 내리기: `integration/down.sh [-v]`.

### 9.2 제약

- 요구: Docker Engine 24+, Compose v2.20+, python3, curl. 전체 기동 약 3.5GB, 최소 8GB.
- 최초 빌드는 20분 이상 걸릴 수 있다.
- 브리지나 브로커를 다시 만들면 `docker network connect` 연결이 사라진다. `up.sh`를 다시 돌린다.
- Docker 주소 풀이 겹치면 네트워크 생성이 실패한다 (엣지는 `10.210.x.0/24`, 사이트는 `IIOT_SITE_SUBNET`로 우회).

### 9.3 통합 순서와 현재 위치

| 순서 | 묶음 | 확인 내용 | 상태 |
|---|---|---|---|
| 1 | P1 + P3 | 시뮬레이터 값이 로컬 버스와 저널에 들어감 | 완료 |
| 2 | P3 + P4 | Sparkplug가 브로커·브리지 통과. STATE, Rebirth, 저널 재전송 | 완료 |
| 3 | P4 + P5 | `iiot.raw`, birth, lifecycle, health 적재 | 완료 |
| 4 | P2 + P3 + P4 | 등록 명령 1회로 엣지 ONLINE | 개발 컨테이너에서 완료 |
| 5 | 전체 | 장애 시험 F01–F11, 성능 (엣지 50대 × 태그 5,000개 × 1초) | **미실시** |

---

# 2부. 추가 개발 사양

## 10. 백로그 요약

| ID | 항목 | 단계 | 우선 | 변경 파트 | 상태 |
|---|---|---|---|---|---|
| B01 | 통합 순서 5: 장애·성능·TCK | 1차 잔여 | 1 | 전체 | 도구만 있음 |
| B02 | 업링크 신뢰성 (jid, 데이터 ack, 샘플링, 백필) | 1.5차 | 1 | 스펙 00, P3, P4, P5 | [설계] |
| B03 | 브리지 이중화 | 1.5차 | 1 | P4 | [제안] |
| B04 | TPM 키 공급자, 사내 PKI 연동, 폐기 확인 | 1.5차 | 1 | P2, P3, P4 | [설계] |
| B05 | 수집 모듈 jar 배포 (수집 호스트 + 드라이버 팩), 쓰기 대행, 추가 드라이버 | 1.5차 | 1 | 스펙 00, P2, P3, P4, P1 | [설계] |
| B06 | 계약 라이브러리 이관 | 1.5차 | 2 | 스펙 00, 전 파트 | 후보 목록 있음 |
| B07 | 운영 설치 (Helm·Strimzi, NTP, 로그, 골든 이미지) | 1.5차 | 2 | P2, P4, P5 | [설계] |
| B08 | C15 자체 갱신 | 1.5차 | 3 | P2 | [제안] |
| B09 | 허브 서비스 C09·C11·C12·C13·C14 | 2차 | — | 신규 | [설계] |
| B10 | C16·C17 UNS, C10 명령 + 제어 보완 | 3차 | — | 신규, P3 | [설계]·[제안] |
| B11 | 실행 유형 D 연계 커넥터 | 4차 (수요 시 앞당김) | — | P3 | [설계] |
| B12 | C18·C19 AAS | 4차 | — | 신규 | [설계] |
| B13 | 고주기 데이터 경로, 엣지 분석 앱 | 수요 확인 후 | — | P3 | [제안] |
| B14 | 엣지 온보딩·관리 CLI 보완 (골든 이미지, 등록 꾸러미, `preflight`·`reenroll`·`unenroll`, `iiot-site edge`), 대시보드 `ui`, 수동 동기화·갱신 | 1.5차 | 1 | 스펙 00, P2, P3, P4 | (1)–(7) [제안], (8)–(10) [설계] |
| B15 | DinD 다중 엣지 개발 환경 (`integration/edges.sh`, 엣지·설비 호스트 쌍) | 1.5차 | 1 | `integration/`, P2 시험 키트 | [설계] 스크립트 초안 있음 |

---

## 11. 항목별 사양

### B01 통합 순서 5

| 시험 | 내용 | 도구 | 기준 |
|---|---|---|---|
| F01 | 사이트 브로커 72시간 중단 | `iiot-site`, `journal-inspect` | 복구 후 유실 0 |
| F02 | 브리지 강제 종료 | — (B03 선행) | 30초 이내 전환 |
| F03 | Kafka 브로커 1대 중단 | `install/test/failover-test.sh` | 발행·소비 지속 |
| F04 | DMZ ↔ IT 단절 | 네트워크 분리 | 엣지 `HOLD` → 복구 후 `REPLAY` → `LIVE` |
| F07 | seq 누락 주입 | `POST /stub/edges/{E}/seq-gap` | Rebirth 60초 1회 이하 |
| F09 | 업링크 컨테이너 재기동 | `docker restart` | 로컬 버스 큐로 유실 0 |
| F10 | 헬스 미통과 번들 | `bad-health` 번들 | 120초 뒤 직전 릴리스 |
| 전원 | 엣지 전원 차단 (S3-09, S2-13) | 실제 전원 | 저널 무결성, 커밋분 유실 0 |
| 성능 | 엣지 50대 × 태그 5,000 × 1초, 1시간 | `/stub/load`, `raw-gen` | 수집 지연 p95 1초, 드롭 0 |
| 버스트 | 50대 동시 재접속 + 5배 재전송 | `/stub/storm` | 브로커 큐 드롭 0 |
| TCK | Sparkplug TCK edge·host profile | Eclipse TCK | 전 항목 통과 |

- 유실 판정은 엣지가 만든 저널 행 목록과 Kafka 레코드를 대조해서 한다. 레코드 수 비교만으로 판정하지 않는다.
- TCK에서 자체 `SparkplugCodec`이 걸리면 Eclipse Tahu로 바꾼다.

### B02 업링크 신뢰성

스펙 00 변경 (계약 `1.1`, N-1 엣지는 ack 없이 기존 방식으로 동작)

| 대상 | 변경 |
|---|---|
| IF-3 | 채널 `data/ack` 추가 (브리지 → 엣지, QoS 1, retain no) |
| IF-3 | DDATA에 MQTT 5 User Property `jid`(범위 목록, 예 `1001-1050,1063`), `tier`(`live`·`backfill`) |
| IF-4 | Kafka 헤더 `jid`, `tier` 추가 |
| IF-3 헬스 | `uplink_mode`, `sampling_divisor`, `journal_unacked`, `journal_unsent`, `journal_complete_until_ts`, `journal_resent`, `ack_rtt_p95_ms`, `localbus_dropped` 추가. 기존 `buffer_*`·`journal_state`는 유지 |
| 섀도 | `config.uplink` (태그 그룹, 전송 등급, 윈도우). 변경은 L2 승인 대상 |
| ACL | 엣지 `…/data/ack` 구독, 브리지 `…/+/data/ack` 발행 |

`data/ack` 페이로드

```json
{
  "v": 1,
  "edgeNodeId": "WELD-EDGE-012",
  "ranges": [[1001, 1850], [1901, 1950]],
  "bridgeTs": 1795400006120,
  "backfill": { "allowed": true, "maxKBps": 256 }
}
```

P3 `uplink/` 변경

| 항목 | 사양 |
|---|---|
| `jid` | 세그먼트를 넘어 단조 증가하는 64비트. 10,000 단위 블록 예약 후 메모리 부여. 재사용 금지 |
| 행 상태 | 0 미송신, 1 송신·미확인. 확인받으면 삭제 대상 |
| 세그먼트 삭제 | "보존 시간 경과" 또는 "세그먼트의 모든 행 확인" 중 먼저 온 쪽 |
| 로컬 버스 PUBACK | 저널 커밋 뒤에 보낸다 (manual ack). Receive Maximum을 커밋 묶음 크기 이상으로 |
| 샘플러 | (장치, 태그 그룹)별 1/N. Boolean·상태 값 변화, `quality` 변화, `alwaysLive` 그룹, DBIRTH 직후 첫 행은 항상 즉시 |
| 단계 | S0 1/1 → S1 1/5(미확인 1,000건 또는 ack 왕복 p95 2초) → S2 1/10(1,500건 또는 5초) → S3 1/60(윈도우 포화 10초). 상향 즉시, 하향은 30초 유지 후 한 단계씩 |
| 송신 윈도우 | 미확인 2,000건 또는 8MB. 20%는 실시간 예약 |
| 재전송 | `ackTimeout = min(300초, max(30초, ack 왕복 p95 × 3))` 지나면 미송신으로 되돌림 |
| `is_historical` | 송신 시점에 `현재 − 메트릭 시각 > 5초`면 true. 백필은 항상 true |
| 운전 상태 | `LIVE`·`HOLD`·`REPLAY`에 `CONGESTED` 추가. `journal_state`에 그대로 노출 |

P4 `bridge/` 변경

| 항목 | 사양 |
|---|---|
| ack 생성 | Kafka 송신 콜백 성공 시 `jid` 범위를 엣지별 확인 집합에 넣고 1초 또는 1,000건마다 병합 발행 |
| BIRTH 미수신 | 해당 엣지·장치의 DDATA는 발행도 ack도 하지 않고 Rebirth 요청 |
| 백필 허가 | 사이트 동시 10대, 엣지당 256KB/s. Kafka 발행 지연 p95 200ms 미만이면 1MB/s까지. 실시간 지연 p95 1초 이상이면 신규 허가 중단 |
| Rebirth 억제 | 재정렬 대기 5초 추가 (60초 제한은 이미 있음) |
| 리더 전환 | 확인 집합은 넘기지 않는다. 엣지가 시간 초과 후 재전송 |
| 지표 | `iiot_bridge_data_ack_sent_total`, `iiot_bridge_backfill_granted_edges`, `iiot_bridge_ddata_without_birth_total` |

P5·허브 변경

| 항목 | 사양 |
|---|---|
| 레코드 뷰어 (K7) | `jid`·`tier` 헤더 표시 |
| 멱등 키 | `iiot.raw`: (`edgeNodeId`, `deviceId`, `source_metric`, `ts_ms`). `iiot.std`: (`asset_id`, `metric_id`, `ts_ms`) |
| C09 | `is_historical=true`는 현재값 캐시를 갱신하지 않는다 |

수용 기준

| # | 시나리오 | 기대 |
|---|---|---|
| F12 | 상위 구간 1Mbps·지연 300ms·손실 5% 1시간 (`tc netem`) | Kafka에 `jid` 누락 0, 현재값 갱신 지속, 복구 후 확정 시각 정상화 |
| F13 | 브리지 처리 60초 정지 | 유실 0 |
| F14 | 커밋 전 C03 `kill -9` | 로컬 버스 재전달, 유실 0 |
| F16 | `data/ack` 5분 차단 | 시간 초과 후 재전송, 중복만 |
| F18 | 50대 동시 72시간분 백필 | 동시 백필 10대 이하, 실시간 지연 p95 1초 이내 |
| F20 | 저널 100% | 오래된 것부터 삭제, `buffer_dropped_total` 증가·경보 |
| 적합성 | User Property·`data/ack` 추가 상태 | Sparkplug TCK 재통과 |

- 시험 도구 보강: `journal-inspect`에 `jid` 목록 내보내기, P5 testkit에 Kafka `jid` 헤더 대조 추가.

### B03 브리지 이중화

| 항목 | 사양 |
|---|---|
| 방식 | active-standby. 액티브만 MQTT 구독·STATE 발행 |
| Kubernetes | 기존 `LeaderElector`(Lease) 사용 |
| Compose | Kafka 컨슈머 그룹 리더 선출. 토픽 `iiot.bridge.leader.{site}`(파티션 1), `session.timeout.ms=10000`, `heartbeat.interval.ms=3000`, `max.poll.interval.ms=15000` |
| 이중 액티브 방지 | 리더 갱신 실패 시 스스로 MQTT 연결 종료. 두 인스턴스가 같은 MQTT Client ID 사용 |
| 스탠바이 준비 | `iiot.device.birth.{site}`를 소비해 BIRTH 캐시 유지 |
| 카탈로그 | `iiot.bridge.leader.{site}`를 사이트별 토픽에 추가 → 사이트별 8개, `bridge-{site}` ACL 추가 |
| 관리 API | `POST /admin/failover`를 Compose에서도 동작시킴 |

- 수용 기준: S4-05(액티브 강제 종료 후 30초 이내 STATE online 재발행, 엣지는 `HOLD` → `REPLAY`), 이중 액티브 0건, B02 적용 시 유실 0.
- 처리량이 인스턴스 1개 한계를 넘으면 `group_id`를 나눠 브리지 쌍을 늘린다. 이 경우 브리지 ACL이 `group_id` 단위라 변경은 `site.yaml`과 인증서 발급뿐이다.

### B04 TPM·PKI·폐기

| 대상 | 사양 |
|---|---|
| P2 `internal/keys/` | TPM 2.0 키 공급자 구현. 운영 빌드(`prod` 태그)는 TPM이 없으면 종료 12 |
| P3 `uplink` | `/dev/tpmrm0` 매핑 주석 해제, PKCS#11로 mTLS 키 사용 |
| P4 C20 | `ra.mode: pki`를 실제 PKI API에 맞춤. 대상은 장비 인증서 PKI 과제의 RA/EST 게이트웨이 |
| P4 C06 | 폐기 인증서 차단. CRL 또는 OCSP 확인, 폐기 목록 1시간 이내 반영 |
| P4 콘솔 | 폐기 시 PKI로 폐기 요청 전달 + 브로커 세션 즉시 종료 |
| P2 레지스트리 인증 | Harbor Bearer 토큰 흐름 |
| P3 OPC UA | Basic256Sha256 + 사용자 인증 |

- 수용 기준: 폐기 후 1시간 이내 8883 재접속 거부, TPM 키 반출 불가 확인, S2-12에서 갱신 중 데이터 유실 0.
- 선행 결정: 인증서 도메인과 NameConstraints, EST 최초 인증 방식 (아키텍처 O-05).

### B05 수집 모듈 jar 배포 (드라이버 팩) [설계]

- 결정 (2026-12-31): ① 수집 모듈은 이미지에 굽지 않고 jar로 따로 배포한다. ② 제작은 과제 조직·벤더도 하되 서명은 검수 뒤 플랫폼 조직만 한다. ③ jar 드라이버도 C04가 검증한 쓰기를 대행한다.
- 이전 안(드라이버가 늘면 드라이버별 이미지로 분리)은 폐기한다.
- 근거 한계: `collector/` 소스를 열지 못했다. README에는 드라이버 인터페이스가 나오지 않는다. 아래는 목표 구조이고, 현재 클래스에서 옮기는 세부 순서는 소스를 본 뒤 정한다.

**(1) 산출물**

| 산출물 | 위치 (안) | 내용 |
|---|---|---|
| `iiot-collector-spi` (jar) | `shared/` 아래 새 모듈 | 드라이버 SPI. 계약 라이브러리와 함께 버전 관리 |
| `iiot/collector-host` (이미지) | P3 `collector/`를 개편 | JVM + 공통 코드(로컬 버스, 주기·백오프, 커넥터 설정, 헬스). 프로토콜 코드 없음 |
| 공식 드라이버 팩 `opcua`·`modbus`·`lora` | P3 `drivers/{이름}/` | 지금 내장된 3종을 같은 형식으로 분리 |
| 드라이버 SDK | P3 `driver-sdk/` | SPI jar, 예제 드라이버, 적합성 시험 `driver-tck`, 포장 도구 |
| `bundlectl push-driver` / `verify-driver` | P2 `cmd/bundlectl/` | 드라이버 팩 게시·검증 |
| C15 드라이버 처리 | P2 `internal/agent/`, `oci/`, `render/`, `policy/` | 수신·검증·풀기·서비스 렌더링·드라이버 단위 롤백 |
| 드라이버 카탈로그 화면 D11 | P4 콘솔 | 미러에 있는 드라이버·버전·서명 상태·쓰는 엣지 수. 엣지 설정 편집에서 드라이버 선택 |
| 개발 PKI | `shared/dev-pki/` | `driver-sign/driver-sign-2027.{key,pub}` 추가 |

**(2) 드라이버 SPI** (`com.myiot.edge.spi`, `spiVersion: "1"`)

| 메서드 역할 | 내용 |
|---|---|
| 연결 | 장치 1대의 연결·재연결. 백오프(1–30초)는 호스트가 맡음 |
| 태그 선언 | `birth`에 실을 태그 목록·타입·단위 반환 |
| 수집 | 구독형(변경 통지) 또는 폴링형(주기 읽기) 중 하나를 구현. 변경분 판정은 호스트가 함 |
| 쓰기 (선택) | 명령 영역 핸드셰이크를 1회 수행하고 결과를 반환. `write` 권한 드라이버만 |
| 진단 | 연결 상태, 오류 수, 드라이버 버전 |

```java
package com.myiot.edge.spi;

public interface CollectorDriverFactory {
    String name();                                   // driver.yaml의 name과 같아야 함
    String spiVersion();                             // "1"
    CollectorDriver create(DriverContext ctx);       // 장치 1대당 1개
}

public interface CollectorDriver extends AutoCloseable {
    void connect() throws DriverException;
    List<TagDescriptor> describe();                  // tag, type, engUnit
    Mode mode();                                     // POLL | SUBSCRIBE
    List<TagSample> poll() throws DriverException;   // POLL 전용
    void subscribe(SampleSink sink) throws DriverException;   // SUBSCRIBE 전용
    default WriteOutcome write(CommandWrite cmd) throws DriverException {
        throw new UnsupportedOperationException();   // write 권한 드라이버만 구현
    }
    DriverHealth health();
}
```

| 규칙 | 수준 |
|---|---|
| 드라이버는 로컬 버스 토픽·JSON을 직접 만들지 않는다. 호스트가 계약 형식으로 바꾼다 | MUST |
| 등록은 `META-INF/services/com.myiot.edge.spi.CollectorDriverFactory`로 한다 | MUST |
| 드라이버는 전용 클래스 로더로 올린다. 부모에는 SPI와 JDK만 보인다. 호스트의 라이브러리와 버전이 달라도 충돌하지 않는다 | MUST |
| 컨테이너 하나에 드라이버 하나만 올린다 | MUST |
| 드라이버가 만든 스레드·소켓은 `close()`에서 모두 닫는다 | MUST |
| 금지: 프로세스 실행, 네이티브 로드, 서버 소켓 열기, 지정 경로 밖 파일 쓰기, 리플렉션으로 호스트 클래스 접근, `System.exit` | MUST |

- 금지 항목은 `driver-tck`가 바이트코드에서 찾는다. 찾아내지 못하는 우회가 있을 수 있으므로 컨테이너 설정(읽기 전용 루트, 비-root, 포트 미게시)이 2차 방어다.

**(3) 드라이버 팩 형식** (스펙 00 IF-6에 추가, 계약 `1.1`)

| 항목 | 값 |
|---|---|
| 저장소 | `iiot/edge-driver/{name}` |
| 태그 | `{version}` (바꾸지 않음), `{ring}` (단계 배포 때 이동) |
| layer | `application/vnd.iiot.edge.driver.layer.v1.tar+gzip` (`driver.tar.gz`) |
| 서명 | 번들과 같은 형식(`sha256-<hex>.sig`). 키는 `driver-sign-{연도}` |
| 공개키 배포 | 공통 배포 번들 `trust/driver-sign-{연도}.pub`. 현재 키 + 다음 키, 최대 2개 |

```
driver.yaml
lib/xgt-driver-1.0.0.jar
lib/<의존 jar>
schema/connector.schema.json
sbom.cdx.json
```

```yaml
apiVersion: iiot/v1
kind: EdgeDriver
name: xgt                      # ^[a-z][a-z0-9]{1,15}$  → 서비스 이름 collector-xgt
version: 1.0.0
spiVersion: "1"
minHostVer: 2.0.0              # 수집 호스트 이미지 최소 버전
maker: 제작 조직 또는 벤더 이름
mode: poll                     # poll | subscribe
capabilities: [read]           # read | write
egress:
  - { proto: tcp, port: 2004 }
resources: { cpus: "0.5", memory: 512m }    # 상한 cpus 1.0, memory 1g
native: false
review: { id: DRV-2027-0012, level: read }  # 검수 번호와 등급 (read | write)
```

**(4) 엣지 설정 변경** (`edge-config.yaml`)

```yaml
profiles: [core, cmd]
drivers:
  - name: opcua                # version 생략 → 엣지의 ring 태그를 따름
  - name: xgt
    version: 1.0.0             # 고정
    allowWrite: false
devices:
  - deviceId: PLC-07
    connector: xgt
    endpoint: 10.20.3.17:2004
    scanIntervalMs: 1000
    tags:
      - { tag: weld/current, address: "%DW100", type: Float, engUnit: A }   # 주소 표기는 드라이버가 정함 (예시)
```

| 규칙 | 수준 |
|---|---|
| `devices[].connector`는 `drivers[].name` 중 하나여야 한다. 콘솔(`EdgeConfigValidator`)과 C15가 둘 다 검사한다 | MUST |
| `profiles`의 `conn-{name}`은 `drivers: [{name}]`과 같은 뜻으로 읽는다 (N-1 호환) | MUST |
| `allowWrite: true`는 팩이 `capabilities`에 `write`를 선언했을 때만 유효하다 | MUST |
| 장치에 `command`가 있는데 그 드라이버가 쓰기 불가이면 게시를 거부한다 | MUST |
| 장치의 드라이버 고유 항목은 팩의 `schema/connector.schema.json`으로 검증한다 | SHOULD |

**(5) C15 처리 순서**

1. 엣지 설정의 `drivers`를 읽어 각 드라이버 참조(버전 또는 ring 태그)를 다이제스트로 푼다.
2. 서명을 `driver-sign-*.pub`로 검증한다. 실패하면 풀지 않고 종료 20.
3. `driver.yaml`을 검사한다: `name` 일치, `spiVersion`·`minHostVer`가 번들의 수집 호스트와 맞는지, `resources` 상한, `native: false`, 거부 목록에 없는지.
4. `/opt/iiot/drivers/{name}/{digest}/`에 푼다. 드라이버별로 최근 2개를 둔다.
5. 공통 번들의 `driver-service.tmpl.yaml`로 `render/compose.drivers.yaml`을 만든다.
6. `compose.yaml`과 합친 결과에 R1–R12를 검사한다.
7. `up -d --wait` 후 헬스 게이트. 통과하지 못한 드라이버만 직전 다이제스트로 되돌리고 나머지는 그대로 둔다.

```yaml
# render/compose.drivers.yaml (C15가 생성, 사람이 고치지 않음)
services:
  collector-xgt:
    image: ${IIOT_REGISTRY}/iiot/collector-host@sha256:<공통 번들이 고정한 값>
    environment:
      COLLECTOR_DRIVER: xgt
      COLLECTOR_DRIVER_DIR: /opt/iiot/driver
      COLLECTOR_CONFIG_DIR: /opt/iiot/current/render/connectors
    volumes:
      - /opt/iiot/drivers/xgt/<digest>:/opt/iiot/driver:ro
      - /opt/iiot/current/render/connectors:/opt/iiot/current/render/connectors:ro
    networks: [edge-internal, edge-ot-xgt]
    read_only: true
    tmpfs: [/tmp]
    restart: unless-stopped
    oom_score_adj: 0
    deploy: { resources: { limits: { cpus: "0.5", memory: 512M } } }
    # healthcheck는 템플릿 값 (지금의 collector 서비스와 같음)
networks:
  edge-ot-xgt: {}
```

| 항목 | 사양 |
|---|---|
| 로컬 버스 계정 | 드라이버마다 `c01-{name}`. C15가 엣지 설정으로 ACL을 렌더링: 자기 장치의 `raw`·`birth`·`conn` 발행만 |
| 설비망 | 드라이버마다 `edge-ot-{name}`. 나가는 목적지를 (엣지 설정의 그 드라이버 장치 주소) ∩ (`driver.yaml`의 `egress` 포트)로 제한하는 DOCKER-USER 규칙을 C15가 만든다 (운영 호스트 SHOULD) |
| 거부 목록 | 공통 번들 `config/driver-denylist.yaml`(다이제스트 목록). 목록에 있으면 적용하지 않고, 이미 적용돼 있으면 직전 버전으로 되돌린다 |
| 호스트 이미지 갱신 | 새 수집 호스트와 맞지 않는 드라이버가 하나라도 있으면 그 번들 적용을 통째로 거부한다 (종료 20) |
| `.env` | 키 추가 없음. 드라이버 경로는 compose 파일에 직접 들어간다 |
| 헬스 | `_sys/connector_ver`를 `{name}@{version}` 목록으로 확장 |

| 명령 | 동작 |
|---|---|
| `iiot-agent driver ls` | 설치된 드라이버: 이름, 버전, 다이제스트, 권한(read·write), 검수 번호, 상태 |
| `iiot-agent driver show {name}` | `driver.yaml`, 서명 검증 결과, 물린 장치 목록 |
| `iiot-agent driver rollback {name}` | 그 드라이버만 직전 버전으로 |
| `iiot-agent driver install --file {tgz} --dev` | 무서명 로컬 설치. 개발 빌드에만 있음 |

**(6) 쓰기 대행** (스펙 00 IF-2 변경)

| 토픽 | 발행 | 구독 | QoS | 내용 |
|---|---|---|---|---|
| `local/v1/cmd/write/{deviceId}` | C04 | 그 장치의 드라이버 | 1 | 쓰기 지시. 형식을 이번에 확정 |
| `local/v1/cmd/result/{deviceId}` | 드라이버 | C04 | 1 | 쓰기 결과 (신규) |
| `local/v1/cmd/alive` | C04 | 쓰기 허용 드라이버 | 0 | `{ts}`, 1초 주기 (신규) |

```json
{ "writeId": "6f1c2b0e-8a7d-4c1e-9f3a-2d5b7e9c1a04/1",
  "commandId": "6f1c2b0e-8a7d-4c1e-9f3a-2d5b7e9c1a04",
  "deviceId": "PLC-07", "cmdSeq": 41237, "commandCode": 1201,
  "value": 245.0, "valueType": "Float",
  "ackTimeoutMs": 2000, "deadlineTs": 1798685010000 }
```

```json
{ "writeId": "6f1c2b0e-8a7d-4c1e-9f3a-2d5b7e9c1a04/1",
  "commandId": "6f1c2b0e-8a7d-4c1e-9f3a-2d5b7e9c1a04",
  "outcome": "DONE", "plcReason": null, "result": 245.0, "plcTs": 1798685006080 }
```

| `outcome` | C04의 처리 |
|---|---|
| `DONE` | `EXECUTED` 발행 → `result`를 허용오차로 판정 → `VERIFIED` 또는 `E_READBACK` |
| `NAK` | `REJECTED(E_PLC_REJECT)` + `plcReason` |
| `TIMEOUT` | `REJECTED(E_PLC_TIMEOUT)` |
| 회신 없음 | `deadlineTs`가 지나면 `EXPIRED`. PLC 반영 여부는 미확정으로 기록 |

| 규칙 | 수준 |
|---|---|
| 드라이버는 판정하지 않는다. 서명·대상·만료·중복·화이트리스트·스위치·사전조건은 C04, 인터록은 PLC | MUST |
| `cmdSeq`는 C04가 정한다. 드라이버는 같은 `writeId`를 다시 받으면 PLC에 쓰지 않고 직전 결과를 회신한다 | MUST |
| C04는 장치별 직렬 실행을 유지한다. 결과를 받거나 기한이 지나기 전에는 같은 장치에 다음 지시를 내지 않는다 | MUST |
| 쓰기 허용 장치의 `HB_EDGE`는 드라이버가 1초마다 올린다. `cmd/alive`를 3초 넘게 못 받으면 멈춘다 | MUST |
| 사전조건용 현재값: C04가 쓰기 허용 장치의 `local/v1/raw/{deviceId}`를 구독해 최근값을 둔다. 수집 주기 × 2보다 오래되면 `E_PRECONDITION` | MUST |
| 로컬 버스 ACL: `cmd/write` 발행은 C04만. 드라이버 계정은 `allowWrite: true`일 때만 자기 장치의 `cmd/write` 구독·`cmd/result` 발행·`cmd/alive` 구독 | MUST |
| 시험: 새 프로토콜의 명령 영역 서버를 P1 시뮬레이터에 추가해 핸드셰이크 5종(수락, 거부, 무응답, 재읽기 불일치, SEQ 재전송)을 통과 | MUST |

- 현재 코드와의 차이: C04는 `connector: vendor` 장치에 `cmd/write`를 내보내고 `EXECUTED`에서 끝난다. 받는 쪽, 결과 토픽, `VERIFIED` 판정, 생존 신호가 새로 만들 것이다.

**(7) 검수 절차**

| 단계 | 읽기 전용 드라이버 | 쓰기 권한 드라이버 |
|---|---|---|
| 제출물 | jar 또는 소스, `driver.yaml`, SBOM, `driver-tck` 결과 | 소스 필수 + 왼쪽 전부 |
| 자동 검사 | 적합성 시험, 금지 API, 취약점, 라이선스 | 같음 + 핸드셰이크 시험 5종 |
| 수동 검수 | 1인 | 2인 코드 리뷰 (명령 영역 밖 쓰기가 없는지) |
| 서명 | CI가 드라이버 서명 키로. 사람이 키를 직접 쓰지 않음 | 같음. `review.level: write` 기록 |
| 기록 | 검수자, 일시, 다이제스트를 드라이버 저장소에 남기고 `review.id`로 연결 | 같음 |

- 검수를 통과한 jar가 명령 영역 밖에 쓰는 것을 실행 시점에 막을 수단은 없다. 그래서 쓰기 권한 드라이버는 소스 제출과 2인 리뷰를 조건으로 건다 (아키텍처 §6.5.2, O-21).

**(8) 수용 기준**

| ID | 시나리오 | 기대 |
|---|---|---|
| S3-19 | 새 드라이버 팩을 게시하고 엣지 설정에 추가 | 공통 번들 다이제스트 변화 없음, `collector-{name}` 1개만 생성, 다른 컨테이너 재시작 0 |
| S3-20 | 서명 없는 팩, 번들 서명 키로 서명한 팩 | 풀지 않음, 종료 20 |
| S3-21 | `spiVersion` 불일치, `minHostVer` 미달 | 적용 전 거부, 기존 수집 유지 |
| S3-22 | 드라이버 갱신본이 헬스 게이트 미통과 | 그 드라이버만 직전 버전, 나머지 서비스 무중단 |
| S3-23 | 드라이버가 다른 장치의 토픽에 발행 시도 | 로컬 버스 ACL 거부 |
| S3-24 | 자원 상한 초과, `native: true` | 거부 |
| S3-25 | 쓰기 대행 정상 흐름 | `RECEIVED` → `EXECUTED` → `VERIFIED`, PLC 값 반영 |
| S3-26 | `allowWrite: false`인 엣지에 명령 | C04가 거부, `cmd/write` 발행 0 |
| S3-27 | C04 강제 종료 | 3초 안에 `HB_EDGE` 정지 |
| S3-28 | 다른 컨테이너가 `cmd/write` 발행 시도 | ACL 거부, PLC 쓰기 0 |
| S3-29 | 같은 `writeId` 재전달 | PLC 재실행 0, 직전 결과 회신 |
| S3-30 | 거부 목록에 오른 다이제스트 | 적용하지 않음. 적용돼 있었으면 직전 버전 복귀 |
| S3-31 | 기존 3종을 팩으로 옮긴 뒤 | 스펙 03 기존 수용 기준 재통과, IF-1 검사 통과 |
| S4-25 | 콘솔에서 `drivers`에 없는 `connector`를 쓴 설정 게시 | 게시 거부 |

**(9) 추가 드라이버** (우선순위는 아키텍처 O-07에서 결정)

| 드라이버 | 팩 이름 | 연결 | 확인할 것 |
|---|---|---|---|
| LS XGT | `xgt` | FEnet TCP 2004 | XGK / XGI / XGB 주소 체계, Cnet·Modbus 대체 여부 |
| CIMON | `cimon` | 미정 | PLC / SCADA 구분, CPU·통신 모듈 |
| UR RTDE | `rtde` | 30004/TCP, 읽기 전용 | 주기와 변수 수 → B13 |
| S7 | `s7` | 102/TCP | PUT/GET 허용 설정, 라이브러리 라이선스 |
| MC | `mc` | 설비별 | 3E / 4E 프레임 |

- 드라이버마다 P1 시뮬레이터 또는 가짜 PLC에 같은 프로토콜 서버를 추가해 IF-1 검사를 통과시킨다.
- Modbus 코덱은 양쪽에 따로 두고, 워드 순서·타입 크기를 스펙 00에 시험 벡터로 넣어 양쪽이 같은 벡터를 통과하게 한다.

### B06 계약 라이브러리 이관

| 후보 | 출처 | 이관 위치 |
|---|---|---|
| `CmdField` (명령 영역 이름·타입·방향) | P1, P3 | `CommandArea` 확장 |
| Modbus 워드 규칙 시험 벡터 | P1 `WordCodec`, P3 `ModbusCodec` | `schemas/` |
| `SysTypes` (`_sys/*` 타입 표), `_sys/*` → health JSON 변환 | P3, P4 `Routing.health` | `SysMetrics` |
| 섀도 desired·reported JSON 형식, `CmdAck.plcReason` | P3 | 신규 |
| OCI 미디어 타입·서명 payload 생성·검증 | P4 `OciPublisher` | `BundleSpec` |
| 엣지 설정 저장소 소문자 규칙 | P2 | `BundleSpec.configRepo()` |
| 접속 패키지 검증 | P4 `KafkaConnection.validate`, `WizardService.validatePackage` | `ConnectionPackage` |
| `ext/v1/` 토픽, DCMD 금지 토픽, 토픽 필터 매칭 | P4 `ExtTopics`, `BrokerOpsService.matches` | `Topics` |
| `is_historical` 판정 | P4 `UplinkRouter.historical` | 신규 |
| MQTT Client ID 조립 (`edge-{E}`), `edge_node_id` 정규식 | P3, P4 | `Topics` |
| `ConnectorFiles`, `LoraUplink` | P3 | 신규 |

- 함께 고칠 스펙 00 본문: R8·R9 추가, C15 헬스 감시 20초 × 2회, `current` 링크 교체 시점, 최초 CSR은 `CN`만 담음.

### B07 운영 설치

| 대상 | 사양 |
|---|---|
| P5 | Strimzi로 컨트롤러 3 + 브로커 3 분리, RF 3·minISR 2. 카탈로그·콘솔은 그대로 |
| P4 | Helm 차트. `site.yaml`을 그대로 값 원본으로 사용. EMQX Enterprise 3노드(엣지 50대 이상) |
| P4 추가 | 사이트 NTP(chrony) 2대, 로그 수집기, 레지스트리 미러 복제(F6) |
| P2 | 골든 이미지 빌드, deb·rpm 실제 설치 검증, Fluent Bit·nftables·chrony 포함 |
| 인증 | 콘솔 두 종을 Keycloak OIDC로 전환 |
| P5 | MirrorMaker 2 (`iiot.std.*`, `iiot.device.state`만) |

- 개발용 대체물은 설치 프로파일로만 켠다. 운영 설치에서 `--dev`·`ra.mode: dev`·`devOverlay`가 켜져 있으면 설치 도구가 거부한다 (이미 일부 구현).

### B08 C15 자체 갱신

| 항목 | 사양 |
|---|---|
| 경로 | 사이트 패키지 미러 (플로우 F14 신설) |
| 실행 | systemd timer. C15 자신이 아니라 OS 패키지 관리자가 교체 |
| 검증 | 패키지 GPG 서명 |
| 순서 | 번들의 `minAgentVer`가 올라가면 엣지는 번들을 거부(종료 20)하고 에이전트 갱신을 기다림 |
| 지표 | `_sys/deployer_ver` 추가 |

### B09 허브 서비스 (2차)

| 서비스 | 입력 | 출력 | 핵심 규칙 |
|---|---|---|---|
| C09 | `iiot.raw.*`, `iiot.device.birth.*`, `iiot.registry.change` | `iiot.std.*`, `iiot.unmapped.*`, `iiot.dlq.*` | alias는 birth 토픽으로 복원. 바인딩은 `ts` 시점 기준. 미바인딩은 unmapped, 계약 위반만 DLQ. 바인딩 등록 이벤트로 unmapped 자동 재처리 |
| C11 | REST, `iiot.device.shadow.reported` | `iiot.device.shadow.desired.*` | 사이트 콘솔 간이 레지스트리의 `edge`·`enroll_token`·`cert` 테이블을 옮김. C20의 `Registry` 인터페이스 구현체 교체 |
| C12 | `iiot.device.lifecycle`, `iiot.device.health` | `iiot.device.state` (compact) | `ONLINE`·`DEGRADED`·`OFFLINE`·`MAINTENANCE`. OFFLINE = NDEATH 또는 헬스 180초 무수신 |
| C13 | REST | `iiot.registry.change` | 테이블 `asset_node`, `std_metric`, `metric_binding`(유효기간), `uns_policy`, `aas_binding`. 그룹 원본 → 사업부 읽기 전용 복제 |
| C14 | `iiot.std.*` | 시계열 DB | upsert 키 `asset_id + metric_id + ts_ms` |

`StdRecord`

```protobuf
syntax = "proto3";
package hd.iiot.std.v1;

message StdRecord {
  string asset_id      = 1;
  string metric_id     = 2;
  int64  ts_ms         = 3;
  oneof value { double d = 4; int64 i = 5; bool b = 6; string s = 7; }
  string quality       = 8;   // GOOD | UNCERTAIN | BAD
  string unit          = 9;
  bool   is_historical = 10;
  string site          = 11;
  string edge_node_id  = 12;
  string device_id     = 13;
  string source_metric = 14;
  string contract_ver  = 15;
}
```

- 수용 기준: 파일럿 사이트의 표준 데이터가 시계열 DB에 적재, `iiot.raw` → `iiot.std` p95 500ms, 바인딩 등록 후 unmapped가 자동으로 `iiot.std`에 들어감, 같은 구간 재적재 시 중복 행 0.
- stub의 `bindings.yaml`은 C13 초기 데이터로 쓴다.

### B10 UNS·명령 (3차)

| 구성 | 사양 |
|---|---|
| C16 | `iiot.std` + `asset_node` 부모 체인 + `std_metric.uns_name` → UNS 경로. Kafka `iiot.uns.state`에 먼저 쓰고 C17에 발행. 상태형 retain, 10분 재발행, 30분 만료 |
| C17 | 읽기 전용 MQTT 브로커. 발행 주체는 C16뿐. 보안 등급은 토픽 루트로 분리 |
| C10 | REST `/iiot/v1/commands` 등. G1(Keycloak scope) → G2(OPA) → G3(KMS/HSM Ed25519 JWS) → `iiot.cmd.request.{site}`. 요청은 자산 키로 받고 C13 역조회로 장비 키·`commandCode`를 얻음 |
| 감사 | `iiot.cmd.audit` → 변경 불가 저장소. 보존 365일 (사내 규정 확인) |

C04·시뮬레이터에 미치는 제어 보완 (채택 시)

| 항목 | 사양 |
|---|---|
| 종결 상한 | `issuedAt` + 20초 안에 최종 상태 또는 `INDETERMINATE` |
| 기한 분리 | 전달 기한, 실행 시작 기한, 완료 대기 시간을 따로 둠 |
| 시계 | 엣지 시각 오차가 한도를 넘으면 전용 사유 코드로 거부 |
| G2 입력 | 현재값 캐시는 `is_historical=false`만, 상태 나이 상한 적용 |
| 킬 스위치 | 효력 발생 상한 명시, 전송 중 명령 처리 규칙 |

- 명령 안전 시험 S01–S17(서명 위조, 만료, 중복, 대상 불일치, 범위·변화율·빈도, 킬 스위치, 로컬 스위치, PLC 거부·무응답, 사전조건, 브리지 탈취 가정, DCMD, 본인 승인, AI scope)을 전부 통과해야 한다.
- 1차 코드로 이미 확인된 것: 엣지 쪽 G4 판정과 핸드셰이크, DCMD 거부, 다른 엣지 토픽 거부.

### B11 실행 유형 D 연계 커넥터

| 항목 | 사양 |
|---|---|
| 위치 | 드라이버 팩 `amqp` (B05 SPI의 구독형, 읽기 전용). 서비스 `collector-amqp` |
| 번들 | 서비스 `localbus`, `uplink`, `health`, `collector-amqp`. `cmd` 프로파일 금지 |
| 네트워크 | `edge-internal` + 연계 전용 egress `edge-src` (목적지 5671·15671·8086만) |
| 소비 | manual ack, prefetch 1,000. ack는 로컬 버스 PUBACK 뒤. 파싱 실패는 ack 후 격리 저장 |
| 매핑 | `mapping.yaml`을 엣지 설정 번들의 `devices[]`에 넣어 배포. 라우팅 키 토큰 → `device_id`, 필드 → 태그 |
| 장치 상태 | `staleSec`(기본 `max(300초, 수집 주기 × 3)`) 무수신 시 `conn(false)` → DDEATH |
| 결손 보정 | 큐 적재율 95%에서 결손 구간 시작, 80%에서 종료. InfluxDB를 야간에 장치 1대 × 1시간 창으로 조회해 `local/v1/raw`에 발행 |
| 자격 증명 | 번들에 넣지 않음. 엣지 로컬 암호화 저장 |
| 엣지 설정 | `uplink`에 명령 채널 미구독 옵션 추가 |
| 브로커 ACL | D형 엣지는 `iiot/v1/{G}/{E}/cmd/#` 거부 규칙을 콘솔이 생성 |
| 헬스 | `_sys/src_conn`, `src_rate`, `src_lag_p95_ms`, `src_queue_msgs`, `src_queue_pct`, `src_gap_open`, `src_gap_pending_s`, `src_parse_err`, `src_unmapped`, `src_ts_invalid`, `src_backfill_rows` |

- 수용 기준: D01–D14 (연계 추가 명세 §11). 그중 D01(적용 전후 24시간 타 시스템 지표 차이 0), D02(커넥터 2시간 정지 시 큐가 한도에서 버리고 타 시스템 알람 0), D12(큐 정책 검수)는 운영 전환 필수 조건이다.
- 선행: B02(PUBACK = 저널 커밋), B05(SPI), 타 시스템 운영 조직과의 연계 협약.

### B12 AAS (4차)

- C18: `iiot.std` → Submodel Property 갱신, 갱신 주기 미정. 이력은 Time Series Data의 LinkedSegment로 시계열 DB를 참조한다.
- C19: 서버 제품 미정. stub의 Shell `urn:hhi:aas:{assetId}` / Submodel `OperationalData` 구조를 초기 모델로 쓴다.
- 수용 기준: 파일럿 자산의 Shell 조회, `iiot.std` → AAS 10초 이내.

### B13 고주기·엣지 분석 (수요 확인 후)

| 항목 | 사양 방향 |
|---|---|
| 고주기 | 1초분 묶음 행(안 A)을 기본으로 검토. 저널 행 하나에 배열을 담고 Sparkplug에는 DataSet 또는 묶음 메트릭으로 싣는 계약 변경 필요 |
| 엣지 분석 앱 | 로컬 버스 계정·ACL을 하나 더 만들고, 결과를 가상 장치의 `raw`·`birth`로 발행. 모델은 서명된 OCI 아티팩트로 배포. PLC 쓰기 경로 없음 |

### B14 엣지 온보딩·관리 CLI 보완 [제안]

- 목표: 골든 이미지가 깔린 엣지 PC에서 **명령 2개**(`preflight`, `enroll`)로 등록을 끝내고, 이후 관리도 CLI만으로 한다. 현장 작업자가 직접 넣는 값은 등록 꾸러미 1개다.
- 선행: B04(TPM 키 공급자, PKI 연동, 폐기 확인, Harbor Bearer), B07(골든 이미지 빌드).

**(1) 골든 이미지에 들어 있어야 하는 것** (P2 `packaging/golden-image/`)

| 구분 | 내용 | 비고 |
|---|---|---|
| 패키지 | `iiot-agent`(prod 빌드), Docker Engine + Compose v2(버전 고정), chrony, Fluent Bit, nftables, TPM 도구 | deb postinst가 디렉터리 생성·유닛 등록 |
| 디렉터리 | `/etc/iiot/{certs,trust,local}`, `/opt/iiot/releases`, `/var/lib/iiot/{agent,buffer,cmd}`, `/run/iiot` | `buffer`는 전용 파티션 |
| 신뢰 앵커 | `/etc/iiot/trust/cosign.pub`, `/etc/iiot/trust/ca-roots.pem` | 이미지 빌드 때 넣음. 번들로 바꿀 수 없음 |
| 로컬 스위치 | `/etc/iiot/local/cmd-switch` = `disabled` | 현장 조작으로만 켬 |
| 유닛 | `iiot-agent.service` enable 상태. 등록 전에는 대기만 함 | 등록 전 `run`은 오류 없이 대기해야 함 |
| 호스트 설정 | `daemon.json`, INPUT 기본 거부, 디스크 암호화(TPM 연동), USB 저장장치 차단 | 아키텍처 §6.1 |
| 넣지 않는 것 | 엣지 ID, 토큰, 인증서, 사이트 주소 | 이미지는 전 사이트 공용 |

- 이미지에는 버전 파일(`/etc/iiot/image-release`)을 두고 `_sys/image_ver`로 보고한다.
- 루트 CA나 `cosign.pub`을 바꾸려면 OS 패키지(`iiot-trust`)로 배포한다. 경로는 B08과 같다.

**(2) 등록 꾸러미** (스펙 00 IF-5 추가)

- 사이트 콘솔이 토큰과 함께 발급하는 JSON 한 덩어리다. 엣지에서 4개 값을 따로 치지 않게 한다.

```json
{
  "v": 1,
  "edgeNodeId": "WELD-EDGE-012",
  "groupId": "HHI-D01-P03",
  "registry": "harbor.p03.local",
  "ra": "https://est.p03.local:8443",
  "raCaSha256": "9f2c…",
  "hosts": { "mqtt.p03.local": "10.30.1.10", "est.p03.local": "10.30.1.11", "harbor.p03.local": "10.30.1.12" },
  "token": "…",
  "expiresAt": 1798600000000
}
```

| 규칙 | 수준 |
|---|---|
| 꾸러미는 표준 입력 또는 파일로만 받는다. 명령 인자·환경변수 금지 | MUST |
| 파일로 받으면 등록 성공 직후 에이전트가 지운다. 토큰은 디스크·로그에 남기지 않는다 | MUST |
| `raCaSha256`이 이미지의 `ca-roots.pem`에 있는 CA와 맞지 않으면 중단 | MUST |
| `hosts`는 사이트 DNS가 없을 때만 쓴다. 에이전트가 `/etc/hosts`의 관리 구역에만 쓴다 | MAY |
| 꾸러미 유효기간은 토큰과 같다 (24시간, 1회) | MUST |

- 전달 수단: 콘솔 화면의 복사 버튼, 파일 내려받기, QR(시리얼 콘솔 스캐너 입력). USB 저장장치는 차단돼 있으므로 쓰지 않는다.

**(3) `iiot-agent` 명령 추가**

| 명령 | 동작 | 종료 코드 |
|---|---|---|
| `preflight [--pack -]` | TPM 존재, Docker·Compose 버전, `buffer` 파티션 용량, 신뢰 앵커, 시각 오차, 이름 해석, RA·레지스트리 도달, 설비망·상위망 NIC 분리, 인바운드 포트 0 확인. 항목별 통과·실패 출력 | 30 (하나라도 실패) |
| `enroll --pack -` | 기존 `enroll`과 같음. 값은 꾸러미에서 읽음. 내부에서 `preflight`를 먼저 돌림 | 기존 10·11·12 + 30 |
| `status [--json] [--watch]` | 상태, 인증서(일련번호·잔여일), `deployRev`·`configRev`, 컨테이너별 헬스, 저널 상태, 마지막 동기화 결과 | 기존과 같음 |
| `cert show` | Subject, SAN, 발급자, 유효기간, 지문, 키 위치(TPM 핸들) | 0 |
| `config show [--rendered]` | 적용 중인 엣지 설정, `.env`, 프로파일 | 0 |
| `logs [서비스] [-f]` | 에이전트·컨테이너 로그 | 0 |
| `endpoint set --registry … --ra …` | 사이트 주소 변경. 새 주소에 도달·검증된 뒤에만 `agent.yaml` 교체 | 31 (검증 실패) |
| `local cmd-switch on\|off\|show` | 로컬 명령 스위치 조작. 콘솔 로그인 세션에서만 허용, 원격 세션 거부 | 32 (원격 세션) |
| `reenroll --pack -` | 같은 ID로 다시 발급. 로컬 키·인증서를 새로 만듦. 저널과 릴리스는 유지 | 10·11·12 |
| `unenroll [--purge]` | 컨테이너 중지, 인증서·상태 삭제. `--purge`는 저널·릴리스까지. TPM 키 삭제 포함 | 33 (확인 문구 불일치) |
| `diag --out` | 기존. 꾸러미·토큰·키는 넣지 않음 | 0 |

- 모든 변경 명령은 `/var/log/iiot-agent-audit.log`에 누가(OS 계정)·언제·무엇을 남기고, 다음 헬스 주기에 `_sys/last_local_op`로 올린다.
- 공용 계정 금지 원칙에 따라 개인 계정 + `sudo`로만 실행한다.
- `--dev` 전용 옵션(`--plain-http`, PEM 키, 사설 CA)은 prod 빌드에 아예 들어가지 않는다 (현행 유지).

**(4) 사이트 쪽 CLI `iiot-site edge`** (P4 `install/iiot-site`에 추가, 콘솔 REST를 감쌈)

| 명령 | 대응 API |
|---|---|
| `edge add {edge} --ring ring-25 --org …` | `POST /api/edges` |
| `edge config put {edge} -f edge-config.yaml` / `validate` / `publish` | `PUT …/config`, `POST …/config/validate`, `POST …/config/publish` |
| `edge pack {edge} [-o file\|--qr]` | `POST /api/edges/{edge}/tokens` + 꾸러미 조립 |
| `edge list` / `edge show {edge}` | `GET /api/edges[/{edge}]` |
| `edge revoke {edge}` | `POST /api/certs/{serial}/revoke` |
| `edge reissue {edge}` | 폐기 + 새 꾸러미 발급을 한 번에 |
| `edge remove {edge}` | `DELETE /api/edges/{edge}` (admin) |

- 인증: 운영은 OIDC 장치 코드 흐름, 개발은 설정 파일 사용자. 역할은 콘솔과 같다 (`operator` 이상, 삭제는 `admin`).
- 콘솔 API에 새로 필요한 것은 꾸러미 조립 1건뿐이다. 나머지는 이미 있다.

**(5) 상황별 절차**

| 상황 | 사이트 쪽 | 엣지 쪽 |
|---|---|---|
| 신규 등록 | `edge add` → `edge config put·publish` → `edge pack` | `preflight` → `enroll --pack -` → `status` |
| 디스크 교체·재설치 (같은 ID) | `edge reissue` (기존 인증서 폐기 + 새 꾸러미) | `enroll --pack -` |
| PC 교체 (새 ID) | 새 ID로 `edge add`, 자산 바인딩을 새 `edge_node_id`로 재지정, 옛 ID `edge revoke` | 새 PC에서 `enroll` |
| 인증서 만료 뒤 발견 | `edge reissue` (만료 인증서로는 갱신 불가) | `reenroll --pack -` |
| 사이트 주소 변경 | `site.yaml` 변경, 서버 인증서 SAN 갱신 | `endpoint set` |
| 폐기 | `edge revoke` → `edge remove` | `unenroll --purge` |
| 키 유출 의심 | `edge reissue` | `reenroll --pack -` |

**(6) C20·콘솔 보완**

| 항목 | 사양 |
|---|---|
| 409 처리 | `reissue`가 기존 인증서를 폐기한 뒤 토큰을 내므로, 로컬 인증서가 없는 엣지도 409 없이 발급받는다 |
| 토큰 사용 기록 | 사용 시각·출발지 IP·CSR 공개키 지문을 `cert_event`에 남긴다 |
| 등록 대기 화면 | 토큰 발급 후 미사용·만료 임박·사용 완료를 엣지 목록에 표시 |
| 폐기 반영 | 폐기 즉시 브로커 세션 종료, 1시간 이내 재접속 거부 (B04) |
| TPM 증명 | CSR에 TPM 키 증명을 붙여 "이 키가 TPM 안에 있다"를 RA가 확인 (SHOULD, PKI 지원 시) |

**(7) 수용 기준**

| ID | 시나리오 | 기대 |
|---|---|---|
| S2-15 | 골든 이미지로 설치한 실제 PC에서 `preflight` → `enroll --pack -` | 10분 이내 `RUNNING`, 사람이 넣은 값은 꾸러미 1개 |
| S2-16 | TPM이 없는 PC | `preflight` 30, 등록 시도 안 함 |
| S2-17 | 시각 오차 5분 주입 | `preflight` 30, 사유 표시 |
| S2-18 | 꾸러미의 `raCaSha256` 변조 | 중단, 토큰 미소모 |
| S2-19 | 등록 후 디스크·로그·프로세스 목록에서 토큰 검색 | 0건 |
| S2-20 | 디스크 교체 뒤 `edge reissue` → `enroll` | 발급 성공, 옛 인증서로 8883 접속 거부 |
| S2-21 | `unenroll --purge` | 인증서·TPM 키·저널 삭제, 컨테이너 0개, 브로커 접속 불가 |
| S2-22 | 원격 SSH 세션에서 `local cmd-switch on` | 종료 32 |
| S2-23 | `endpoint set`에 잘못된 주소 | 종료 31, 기존 설정 유지, 수집 지속 |
| S2-24 | 전원 재투입 | systemd가 `run`을 올리고 5분 안에 동기화, 수집 재개 |
| S4-24 | `iiot-site edge` 명령 전부 | 콘솔 화면 조작 없이 신규 등록 완료, 감사 기록 남음 |

**(8) 대시보드 `iiot-agent ui`** [설계]

- 엣지 PC에 들어가 `iiot-agent ui`를 치면 뜨는 전체 화면이다. P2 `cmd/iiot-agent/`와 새 패키지 `internal/tui/`에 만든다.
- 의존성: 터미널 raw 모드와 크기 조회에 `golang.org/x/term` 하나만 더한다. 화면은 ANSI 이스케이프로 직접 그린다. TUI 프레임워크는 쓰지 않는다 (지금 외부 의존성은 2개).

```
 IREX 엣지  WELD-EDGE-012 @ HHI-D01-P03                    RUNNING   11:43:07
 에이전트 1.1.0 · 번들 ring-25 1.0.0 (3f9a2c1) · 설정 (b71e0d4) · 시각 오차 +3ms
─ 수집 ─────────────────────────────────────────────────────────────────────
  장치      드라이버   연결   마지막 수집   태그(GOOD/전체)   건/초   오류
  PLC-03    opcua      ●      0.4초 전      4/4               4.0     0
  PUMP-01   modbus     ●      0.9초 전      8/8               8.0     0
─ 업링크·저널 ──────────────────────────────────────────────────────────────
  브로커 ● 연결   호스트 STATE online   저널 LIVE   밀린 행 0   잔여 71.8h   삭제 0
─ 서비스 ───────────────────────────────────────────────────────────────────
> uplink             running   healthy   재시작 0   CPU  3%   메모리 412M/2G
  localbus           running   healthy   재시작 0   CPU  1%   메모리  38M/256M
  health             running   healthy   재시작 0   CPU  1%   메모리 120M/512M
  cmd                running   healthy   재시작 0   CPU  1%   메모리 180M/1G
  collector-opcua    running   healthy   재시작 0   CPU  2%   메모리 240M/1G
  collector-modbus   running   healthy   재시작 0   CPU  1%   메모리 150M/512M
─ 인증서 ──────────────────────────── ─ 동기화 ─────────────────────────────
  CN WELD-EDGE-012  OU HHI-D01-P03     마지막 11:41:02 성공 (변경 없음)
  만료 2027-12-30 (잔여 364일)         다음 자동 실행 3분 12초 뒤
  일련번호 4A:1F:…:9C                  명령 스위치 꺼짐
 ↑↓ 이동  Enter 상세  s 지금 동기화  r 인증서 갱신  l 로그  d 진단  ? 도움말  q 종료
```

- 위 값은 배치를 보이기 위한 예시다.

| 화면 | 내용 | 들어가는 법 |
|---|---|---|
| 홈 | 수집, 업링크·저널, 서비스, 인증서, 동기화, 명령 스위치 | 기본 |
| 서비스 상세 | 이미지 다이제스트, 드라이버 이름·버전(수집 서비스), 시작 시각, 헬스 이력 5건, CPU·메모리 추이, 서비스별 지표, 최근 로그 50줄 | 서비스에서 Enter |
| 장치 상세 | 엔드포인트, 수집 주기, 태그별 품질, 최근 오류 사유와 시각, 연결 이력 | 장치에서 Enter |
| 인증서 상세 | Subject, SAN, 발급자, 유효기간, 지문, 갱신 이력, 다음 자동 확인 시각 | 인증서 영역에서 Enter |
| 동기화 상세 | 최근 10회 결과, 현재 조합(번들·설정·드라이버 다이제스트), 대기·실패·거부 조합 | 동기화 영역에서 Enter |
| 로그 | 선택한 서비스 또는 에이전트 로그 따라가기 | `l` |

| 서비스 | 상세 화면의 서비스별 지표 |
|---|---|
| `uplink` | 브로커 주소·연결 시각, 저널 상태, 세그먼트 수, 밀린 행, 초당 전송, 재전송 속도, 마지막 Rebirth |
| `collector-*` | 드라이버 팩 이름·버전·검수 번호, 장치 목록, 장치별 초당 건수·오류 |
| `cmd` | 로컬 스위치, 최근 명령 10건(`commandId` 앞 8자, 단계, 사유), 장치별 `HB_EDGE` |
| `health` | 마지막 `sys` 발행 시각, 섀도 버전과 적용 결과 |
| `localbus` | 접속 클라이언트 수, 큐 적재, 폐기 수 |

| 키 | 동작 | 확인 |
|---|---|---|
| ↑ ↓, Tab, Enter, Esc | 이동, 영역 전환, 상세, 뒤로 | — |
| `s` | 지금 동기화 (아래 (9)항) | y/N |
| `r` | 인증서 지금 갱신 (아래 (9)항) | y/N |
| `x` | 선택한 서비스 재시작. `cmd`는 경고 문구를 한 번 더 보여 줌 | 서비스 이름 입력 |
| `l`, `d`, `?`, `q` | 로그, 진단 파일, 도움말, 종료 | — |

| 규칙 | 수준 |
|---|---|
| 2초마다 다시 그린다. 80×24 터미널에서 홈 화면이 잘리지 않는다 | MUST |
| 색에만 의존하지 않는다. 상태는 글자(`healthy`, `HOLD`)로도 적는다 | MUST |
| 터미널이 아니거나 `--once`면 같은 내용을 글자로 한 번 출력하고 끝낸다 | MUST |
| 조회는 누구나, 변경 조작(`s`, `r`, `x`)은 root 권한이 있을 때만 메뉴에 보인다 | MUST |
| 변경 조작은 `/var/log/iiot-agent-audit.log`에 남긴다 | MUST |
| 토큰·키·인증서 개인키는 어느 화면에도 나오지 않는다 | MUST |

수집 상태 파일 (스펙 00 IF-7에 추가)

- C15는 `edge-internal`에 붙지 않으므로 수집·저널 상태를 직접 볼 수 없다. C05가 이미 모으는 값(`GET /internal/stats`)을 파일로 내려 준다.

| 항목 | 값 |
|---|---|
| 경로 | `/run/iiot/status/edge-status.json` |
| 쓰는 쪽 | `health`(C05). 5초마다, 임시 파일 → rename |
| 읽는 쪽 | C15 (`ui`, `status`) |
| 마운트 | `/run/iiot/status`만 `health`에 읽기·쓰기로 붙인다. `/run/iiot`의 나머지는 지금처럼 읽기 전용 |
| 신선도 | `ts`가 15초보다 오래되면 "상태 정보 지연" |

```json
{
  "ts": 1798685000000,
  "edgeNodeId": "WELD-EDGE-012",
  "uplink": { "brokerConnected": true, "hostStateOnline": true, "journalState": "LIVE",
              "backlogRows": 0, "oldestAgeS": 0, "bufferBytes": 1234567, "bufferRemainH": 71.8,
              "droppedTotal": 0, "sentPerSec": 12.0, "lastSentTs": 1798684999000 },
  "collectors": [
    { "service": "collector-opcua", "driver": "opcua", "driverVer": "1.0.0",
      "devices": [ { "deviceId": "PLC-03", "connected": true, "reason": null,
                     "lastCollectTs": 1798684999500, "tags": 4, "tagsGood": 4,
                     "ratePerSec": 4.0, "errCnt": 0 } ] }
  ],
  "cmd": { "localEnabled": false, "received": 3, "verified": 2, "rejected": 1,
           "last": { "commandId": "6f1c2b0e", "stage": "VERIFIED", "reasonCode": null, "ts": 1798684000000 } },
  "health": { "lastSysTs": 1798684980000, "shadowVersion": 17 }
}
```

- P3 변경: `health-agent`가 위 파일을 쓴다. `collector`의 `/internal/stats`에 장치별 `tags`·`tagsGood`·`ratePerSec`가 없으면 추가한다 (현재 응답 형식은 README에 없음).
- 공통 번들 `compose.yaml`: `health`에 `/run/iiot/status` 마운트 추가. R1–R12에 어긋나지 않는다.

**(9) 수동 동기화·수동 인증서 갱신** [설계]

- 실행 위치는 엣지 CLI뿐이다 (`ui`의 `s`·`r` 키, 또는 명령). 사이트 콘솔 원격 실행은 만들지 않는다.

| 명령 | 동작 | 종료 코드 |
|---|---|---|
| `sync` | 지금 한 번 동기화. 단계별 진행과 변경 요약(프로파일, 드라이버, 다시 만들 서비스)을 출력 | 0, 20, 21 (기존) + 23 |
| `sync --check` | 받아서 검증하고 무엇이 바뀔지만 보여 줌. 적용하지 않음 | 0 (변경 없음), 1 (변경 있음), 20 |
| `sync --retry-failed` | 실패로 기록된 조합도 다시 시도 | 같음 |
| `renew` | 잔여일과 무관하게 지금 갱신. 현재 키로 `simplereenroll` → 파일 교체 → `uplink` 재시작 | 0, 12 (기존) + 23, 24 |
| `renew --if-due` | 잔여 30일 이하일 때만 갱신. 데몬의 자동 확인이 쓰는 방식 | 0, 12 |
| `renew --rekey` | 새 키를 만들어 갱신 | 같음 |

| 항목 | 사양 |
|---|---|
| 잠금 | 데몬 루프와 CLI가 `/run/iiot/agent.lock`을 같이 쓴다. 동기화·적용·롤백·갱신은 한 번에 하나만 |
| 잠금 대기 | CLI는 30초까지 기다린다. 그래도 못 잡으면 종료 23 "다른 작업 진행 중" |
| 자동 주기 | 수동 동기화가 끝나면 데몬의 다음 자동 동기화는 그 시점 + `sync-interval` |
| 갱신 제한 | C20이 엣지당 `simplereenroll`을 1시간 3회로 제한한다. 넘으면 429, 에이전트는 종료 24 |
| 갱신 중 영향 | `uplink`가 재시작되는 수 초 동안 저널이 `HOLD`, 복귀 후 `REPLAY`. 유실 0 |
| 이전 인증서 | C20이 `cert_event`에 대체됨으로 기록한다. 폐기 반영(B04)이 되면 폐기 목록에 넣는다 |
| 진행 표시 | 설정 수신 → 서명 → 번들 → 드라이버 → 정책 → 렌더링 → 이미지 받기 → 기동 → 헬스 게이트. `ui`에서는 단계 목록으로 표시 |
| 감사 | 수동 실행은 누가·언제·결과를 감사 기록에 남기고 `_sys/last_local_op`로 올린다 |

- 현재 코드: `sync`와 `renew` 명령은 있다. `renew`가 잔여일 조건을 무시하는지, 데몬 실행 중 `sync`가 어떻게 겹치는지는 README에 없어 소스 확인이 필요하다.
- 콘솔에서 엣지 설정을 고쳐 게시한 뒤 바로 반영하려면: 엣지에서 `iiot-agent sync` 또는 `ui`의 `s`. 기다리면 최대 5분 뒤 자동 반영된다.

**(10) 수용 기준 추가**

| ID | 시나리오 | 기대 |
|---|---|---|
| S2-25 | `iiot-agent ui` 실행 | 2초 안에 홈 화면, 수집·서비스·인증서·동기화 값이 `status --json`·Docker와 일치 |
| S2-26 | ↑↓로 서비스 선택 후 Enter | 그 서비스의 상세와 최근 로그 표시, Esc로 복귀 |
| S2-27 | `health` 컨테이너 정지 | 15초 뒤 수집 영역에 "상태 정보 지연", 서비스 영역은 계속 갱신 |
| S2-28 | 콘솔에서 수집 주기를 바꿔 게시 후 `s` | 5분을 기다리지 않고 반영, 해당 수집 서비스만 재시작 |
| S2-29 | 데몬의 자동 동기화 도중 `sync` 실행 | 기다렸다 실행하거나 종료 23. 두 적용이 겹치지 않음 |
| S2-30 | 잔여 300일 인증서에 `r` | 새 일련번호 발급, `uplink` 재연결, 저널 `HOLD` → `LIVE`, 유실 0 |
| S2-31 | 1시간 안에 4번째 `renew` | 종료 24, 기존 인증서 유지 |
| S2-32 | `sync --check` | 변경 목록만 출력, 컨테이너 재시작 0 |
| S2-33 | 터미널이 아닌 곳에서 `ui --once` | 글자 출력 후 종료 0 |
| S2-34 | 일반 계정으로 `ui` | 조회만 가능, `s`·`r`·`x` 메뉴 없음 |

### B15 DinD 다중 엣지 개발 환경 [설계]

- 개발·시험 전용이다. 바깥 컨테이너가 `privileged`로 돈다. 엣지 안쪽 번들에는 R1–R12가 그대로 적용된다.
- 결정 (2026-12-31): 엣지 PC 1대 + 설비 호스트 1대를 한 쌍으로, 쌍마다 전용 설비망을 둔다.

**(1) 구성**

| 구성 | 컨테이너 이름 | 이미지 | 메모리 한도 | 볼륨 |
|---|---|---|---|---|
| 엣지 호스트 | `iiot-edge-host-{edge 소문자}` | `iiot/edge-host:dev` (기존. `docker:27-dind` + 개발 빌드 `iiot-agent`) | 2g | `…-etc`(`/etc/iiot`), `…-opt`(`/opt/iiot`), `…-var`(`/var/lib/iiot`), `…-docker`(`/var/lib/docker`) |
| 설비 호스트 | `iiot-equip-host-{edge 소문자}` | `docker:27-dind` (새 이미지 없음) | 768m | `…-docker` |
| 안쪽 시뮬레이터 | `simulator` (설비 호스트의 내부 Docker) | `iiot/equipment-simulator:dev` (바깥에서 `docker save` → 안쪽 `docker load`) | 512m | 설정·CSV는 저장소 디렉터리를 읽기 전용으로 |

| 네트워크 | 대역 | 붙는 것 |
|---|---|---|
| `iiot-edge-dmz` (공용, 기존) | `10.210.6.0/24` | 모든 엣지 호스트, 사이트 브로커(`mqtt.p03.local`), C20(`est.p03.local`), 레지스트리(`harbor.p03.local`) |
| `edge-ot-{edge 소문자}` (쌍마다) | `10.211.{n}.0/24` | 설비 호스트 `.10` (별칭 `plc-sim`), 엣지 호스트 `.20` |

- `{n}`은 쌍 번호(1–250)이고 스크립트가 빈 번호를 배정해 `integration/.run/edges/{edge 소문자}.env`에 적어 둔다.
- 설비 호스트는 안쪽 시뮬레이터의 포트를 자기 주소에 그대로 연다: OPC UA 4840–4859, Modbus 502–521. 화면(8090)만 개발 PC의 `8190 + n`번으로 게시한다.
- 엣지 설정은 `integration/edge-config.yaml`을 본으로 삼아 `edgeNodeId`, `ring`, PLC 주소(`10.211.{n}.10`)만 바꿔 만든다. `--config`로 다른 파일을 줄 수 있다.
- PLC 주소는 이름이 아니라 IP로 적는다. 저장소의 엣지 설정 주석이 "안쪽 Docker는 바깥 이름을 풀지 못한다"고 적고 있다.

**(2) 스크립트 `integration/edges.sh`**

| 명령 | 동작 |
|---|---|
| `up {EDGE} [옵션]` | ① 선행 확인(사이트 스택, 개발 PKI) ② 이미지·번들 준비 ③ 망·설비 호스트·엣지 호스트 기동 ④ 콘솔에 등록·설정 게시·토큰 발급 ⑤ 토큰을 표준 입력으로 넘겨 `iiot-agent enroll` ⑥ 상태 출력 |
| `up-many {부서코드} {시작} {끝} [옵션]` | `{부서코드}-EDGE-{번호 3자리}`를 차례로 `up`. 동시에 띄우지 않는다 |
| `ls` | 쌍 목록: 엣지 ID, 번호, 두 컨테이너 상태, PLC 주소, 시뮬레이터 화면 포트 |
| `sh {EDGE}` | 엣지 호스트 셸 |
| `ui {EDGE}` | `iiot-agent ui`. 그 명령이 없는 빌드면 2초 갱신 상태 화면(`status` + 컨테이너 목록)으로 대체 |
| `status {EDGE}`, `sync {EDGE}`, `renew {EDGE}` | 안쪽에서 `iiot-agent status`·`sync`·`renew` 실행 |
| `exec {EDGE} -- 명령…` | 엣지 호스트에서 임의 명령 |
| `cmd-switch {EDGE} on\|off` | 로컬 명령 스위치 |
| `stop {EDGE}`, `start {EDGE}` | 두 컨테이너 정지·시작. 볼륨은 유지 → 전원 차단·재투입 시험 |
| `down {EDGE} [-v]` | 쌍 삭제. `-v`는 볼륨, 설비망, 콘솔 등록까지 삭제 |
| `stop-direct` | `up.sh`가 직접 띄운 엣지 런타임(`WELD-EDGE-012`)을 내림 |

| `up` 옵션 | 기본값 | 뜻 |
|---|---|---|
| `--ring` | `ring-25` | 등록할 링. 그 링의 공통 번들이 레지스트리에 없으면 게시부터 함 |
| `--org` | `시험조직` | 콘솔에 적을 담당 조직 |
| `--config FILE` | `integration/edge-config.yaml` | 엣지 설정 본 |
| `--sim-config FILE` | `/etc/sim/sim.yaml` | 시뮬레이터 설정 (설비 호스트 안 경로) |
| `--no-sim` | — | 설비 호스트 없이 엣지 호스트만 |
| `--cmd-enabled` | 꺼짐 | 로컬 명령 스위치를 켠 채로 시작 |
| `--mem` | `2g` | 엣지 호스트 메모리 한도 |

- 기존 `up-agent.sh`와의 차이: 컨테이너 이름에 엣지 ID를 넣음, 등록 정보를 볼륨에 둠, 시뮬레이터를 쌍마다 따로 둠, 명령 스위치 기본 꺼짐, 번들은 링에 없을 때만 게시.
- 같은 엣지에 `up`을 다시 치면 있는 것은 건너뛴다. 인증서가 볼륨에 남아 있으면 토큰을 새로 받지 않는다.

**(3) 자원** (한도 기준 계산값, 실측 아님)

| 개발 PC | 공용 스택 | 쌍당 한도 | 띄울 수 있는 쌍 |
|---|---|---|---|
| 8GB | 약 3.5GB | 약 2.8GB (2g + 768m) | 1 |
| 16GB | 약 3.5GB | 약 2.8GB | 3–4 |
| 32GB | 약 3.5GB | 약 2.8GB | 8–9 |

- 엣지마다 내부 Docker가 번들 이미지 5종을 따로 받는다. 디스크도 엣지 수만큼 든다.
- 최초 `up`은 이미지 받기 때문에 오래 걸린다. 헬스 게이트를 `240s`로 넉넉히 준다 (기존 스크립트 값).

**(4) 알아 둘 점**

| 항목 | 내용 |
|---|---|
| 실행 검증 | 스크립트는 문법 검사만 했다. 저장소에서 돌려 보지 못했다 |
| ID 충돌 | `up.sh`의 직접 실행 런타임과 같은 엣지 ID를 동시에 쓰지 않는다 |
| 재등록 | `down`(볼륨 유지) 뒤 `up`은 등록이 이어진다. `down -v` 뒤 같은 ID로 `up` 하려면 콘솔에서 옛 인증서가 정리돼야 한다. 스크립트가 엣지 삭제를 요청하지만, 삭제가 인증서 폐기까지 하는지는 확인하지 못했다 |
| 시계 | 컨테이너는 개발 PC의 시계를 같이 쓴다. 시각 오차 시험은 시뮬레이터의 `clockSkew`로 한다 |
| TPM | 없음. 개발 빌드의 PEM 키를 쓴다 |
| 허브 stub | `bindings.yaml`은 `WELD-EDGE-012`/`PLC-03`만 매핑한다. 다른 엣지의 값은 `iiot.unmapped`로 간다 |

**(5) 수용 기준**

| ID | 시나리오 | 기대 |
|---|---|---|
| S6-01 | `edges.sh up WELD-EDGE-013` | 쌍 생성, `RUNNING`, 콘솔 엣지 목록에 ONLINE, `iiot.raw`에 그 엣지 키로 적재 |
| S6-02 | `up-many WELD 13 15` | 3쌍이 서로 다른 설비망·인증서로 동작, 엣지 간 토픽 침범 0 |
| S6-03 | `stop` → 5분 뒤 `start` | 저널 `REPLAY` 후 `LIVE`, 유실 0, 재등록 없음 |
| S6-04 | 한 쌍의 시뮬레이터에 `disconnect` 주입 | 그 엣지만 DDEATH, 다른 쌍 영향 0 |
| S6-05 | `down` 후 같은 ID로 `up` | 토큰 발급 없이 기존 인증서로 복귀 |
| S6-06 | `sh`로 들어가 `iiot-agent ui`, `sync`, `renew` | B14 (10) 기준과 같음 |
| S6-07 | 쌍 하나에 드라이버 팩 추가 (B05) | 그 엣지에만 `collector-{name}` 생성 |

---

## 12. 미결 사항 (구현 관점)

| # | 항목 | 관련 | 결정 주체 |
|---|---|---|---|
| I-01 | 저널 커밋을 `NORMAL` 1초로 둘지 `FULL` 100ms로 바꿀지 | B02 | 플랫폼 개발·운영 조직 |
| I-02 | Compose를 운영 설치 형태로 인정할지 (브리지 이중화 방식이 갈림) | B03, B07 | 플랫폼 개발·운영 조직 |
| I-03 | 자체 `SparkplugCodec` 유지 여부 | B01 | 플랫폼 개발·운영 조직 |
| I-04 | Kafka 콘솔의 슈퍼유저 인증서 사용 방식 | P5 | 정보보안 조직 |
| I-05 | 사내 PKI API 계약 | B04 | 정보보안 조직 |
| I-06 | 추가 드라이버 우선순위, 상용 라이브러리 사용 여부 | B05 | IoT 관리부서, 과제 조직 |
| I-07 | 기존 3종(opcua·modbus·lora)을 드라이버 팩으로 옮기는 시점 (이전 항목 "드라이버별 이미지 분리 시점"을 대체) | B05 | 플랫폼 개발·운영 조직 |
| I-08 | Spring Boot 상향 (현재 3.3.5) | 전 파트 | 플랫폼 개발·운영 조직 |
| I-09 | 시계열 DB 제품과 upsert 방식 | B09 | 데이터표준 담당 조직 |
| I-10 | 태그 그룹·전송 등급 분류 기준 | B02 | IoT 관리부서, 과제 조직 |
| I-11 | MQTT 5 User Property의 TCK 영향·브로커 보존 확인 | B02 | 플랫폼 개발·운영 조직 |
| I-12 | 화면(시뮬레이터 5종, D1–D10, K1–K10)의 브라우저 조작 검수 | 1부 | 플랫폼 개발·운영 조직 |
| I-13 | 등록 꾸러미 전달 수단 (복사·파일·QR)과 현장 반입 절차 | B14 | 정보보안 조직, 과제 조직 |
| I-14 | 골든 이미지를 전 사이트 공용으로 둘지, 사이트별 주소를 미리 넣을지 | B14 | 플랫폼 개발·운영 조직 |
| I-15 | TPM 키 증명을 발급 조건으로 둘지 | B14, B04 | 정보보안 조직 |
| I-16 | `renew`의 현재 동작(잔여일 조건 무시 여부)과 데몬·CLI 겹침 처리 — 소스 확인 | B14 | 플랫폼 개발·운영 조직 |
| I-17 | `collector`의 현재 클래스 구조에서 SPI로 옮기는 순서, `/internal/stats` 응답 형식 — 소스 확인 | B05, B14 | 플랫폼 개발·운영 조직 |
| I-18 | 드라이버 검수 담당·처리 기한, 벤더가 소스를 내지 못할 때의 처리 | B05 | 플랫폼 개발·운영 조직, 정보보안 조직 |
| I-19 | 쓰기 대행 드라이버의 남는 위험 수용, L3 명령 제외 여부 | B05 | 현장 안전 담당 |
| I-20 | 네이티브 라이브러리가 필요한 드라이버의 예외 기준 | B05 | 정보보안 조직 |
| I-21 | 대시보드에서 서비스 재시작(`x`)을 허용할지, 허용 계정 범위 | B14 | 플랫폼 개발·운영 조직, 과제 조직 |
| I-22 | 콘솔의 엣지 삭제가 인증서 폐기까지 하는지 — 소스 확인 (`edges.sh down -v` 뒤 재등록에 영향) | B15 | 플랫폼 개발·운영 조직 |

---

## 부록 A. 수용 기준 종합

| 파트 | 전체 | 확인 | 부분 | 미확인 | 자동 시험 결과 |
|---|---|---|---|---|---|
| P1 시뮬레이터 (S1) | 10 | 8 | 2 | 0 | 단위 30건, 시나리오 7종 통과 |
| P2 C15 (S2) | 14 | 12 | 2 | 0 | PASS 78 / FAIL 0 |
| P3 엣지 런타임 (S3) | 18 | 9 | 5 | 4 | — |
| P4 사이트 스택 (S4) | 23 | 18 | 2 | 3 | PASS 120 / FAIL 0 |
| P5 Kafka 영역 (S5) | 22 | 16 | 5 | 1 | — |
| 합계 | 87 | 63 | 16 | 8 | |

- 미확인 8건은 모두 TCK, 성능·장시간, 전원 차단, 브리지 이중화에 해당한다 → B01·B03.

## 부록 B. 변경 이력

| 버전 | 일자 | 내용 |
|---|---|---|
| v1.0 | 2026-11-30 | 스펙 00–05 (파트별 분리 문서) |
| v1.1 | 2026-12-01 | 스펙 04·05에 설정 어긋남 검사, 운영 조작, 흐름 추적 추가 |
| v2.0 | 2026-12-30 | 1차 구현 결과를 한 문서로 통합(1부), 추가 개발 백로그 B01–B13과 수용 기준 정의(2부) |
| v2.1 | 2026-12-30 | 신규 엣지 PC 등록 점검 결과(§4.7), 온보딩·관리 CLI 보완 사양 B14, 미결 I-13–I-15 추가 |
| v2.2 | 2026-12-31 | B05를 수집 모듈 jar 배포(드라이버 팩)와 쓰기 대행으로 다시 씀, B14에 대시보드 `ui`·수집 상태 파일·수동 동기화·갱신 추가, B15 DinD 다중 엣지 환경 신설, §4.7 점검 항목 5건·미결 I-16–I-22 추가 |
