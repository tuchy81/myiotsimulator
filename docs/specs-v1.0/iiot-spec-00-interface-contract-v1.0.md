# 스펙 00. 인터페이스 계약 v1.0

> **이력 문서 (현재 기준 아님).** 스펙 00 v1.0 (계약 1.0). 계약 2.0에서 엣지 설정 형식·쓰기 경로·번들 구성이 바뀌었다. 내용은 현재 문서에 흡수됐고 어긋나면 현재 문서가 맞다. 현재 기준은 [아키텍처 v2.5](../specs-v2.3/iiot-platform-architecture.md)와 [구현 사양서 v2.4](../specs-v2.3/iiot-implementation-spec.md)(계약 2.0)이다.

| 항목 | 내용 |
|---|---|
| 버전 | 1.0 (계약 버전 `contract_ver` = `1.0`) |
| 일자 | 2026-11-30 |
| 상위 문서 | `iiot-architecture-v1.0.md` |
| 적용 대상 | 스펙 01–05의 모든 파트 |

## 1. 목적

- 파트를 따로 개발하고 따로 설치해도 맞물리도록, 파트 사이의 모든 접점을 한 문서에 고정한다.
- 파트 스펙과 이 문서가 어긋나면 이 문서를 따른다 (MUST).
- 변경은 계약 버전을 올려서만 한다. 한 버전 전(N-1)까지 함께 지원한다 (MUST).

## 2. 식별자

| 식별자 | 형식 | 예 | 정하는 곳 |
|---|---|---|---|
| `group_id` (사이트 코드) | `{법인}-{사업부코드}-{위치코드}` | `HHI-D01-P03` | 엣지 등록 |
| `edge_node_id` | `{부서코드}-EDGE-{3자리}` | `WELD-EDGE-012` | 엣지 등록 |
| `device_id` | `^[A-Z0-9-]{1,32}$` | `PLC-03` | 엣지 설정 번들 |
| 로컬 태그 | 소문자, 숫자, `_`, `/` 구분 | `weld/current` | 엣지 설정 번들 |
| 브리지 호스트 ID | `bridge-{group_id}` | `bridge-HHI-D01-P03` | 사이트 설정 |
| 자산 ID (2차) | `AST-` + 6자리 | `AST-000731` | C13 |

- 엣지 ID의 원본은 등록값이고, 실행 중에는 인증서에서만 읽는다 (MUST).

## 3. IF-1 설비 ↔ 엣지

### 3.1 OPC UA

| 항목 | 규칙 |
|---|---|
| 엔드포인트 | `opc.tcp://{host}:{port}`. 가상 PLC마다 포트 1개 (기본 4840부터) |
| 보안 | 개발: None 허용. 통합 시험부터 Basic256Sha256 + 사용자 인증 |
| 노드 ID | 문자열 식별자. 예: `ns=3;s="DB10"."Weld"."Current"` |
| 값 | DataValue의 Value, StatusCode, SourceTimestamp |
| 단위 | 노드의 EngineeringUnits 속성 (없으면 엣지 설정 번들의 `engUnit`) |
| 수집 | 구독 방식. samplingInterval은 장치별 `scanIntervalMs` |

타입 대응

| PLC | OPC UA | 로컬 JSON `type` | Sparkplug datatype |
|---|---|---|---|
| BOOL | Boolean | `Boolean` | Boolean (11) |
| INT, DINT | Int16, Int32 | `Int32` | Int32 (3) |
| REAL | Float | `Float` | Float (9) |
| LREAL | Double | `Double` | Double (10) |
| STRING | String | `String` | String (12) |

품질 대응: StatusCode 상위 2비트가 00이면 `GOOD`, 01이면 `UNCERTAIN`, 10이면 `BAD`.

### 3.2 Modbus TCP

| 항목 | 규칙 |
|---|---|
| 포트 | 가상 PLC마다 1개 (기본 502부터) |
| 영역 | 측정값은 holding register. REAL은 2워드(big-endian, 상위 워드 먼저) |
| 주소 | 엣지 설정 번들의 `address`(0 기준)와 `words` |
| 품질 | 통신 오류와 예외 응답은 `BAD`. 그 외 `GOOD` |

### 3.3 명령 영역 (PLC 핸드셰이크)

베이스 주소에서의 오프셋이다. OPC UA에서는 같은 이름의 노드로 노출한다 (예: `"DB20"."Cmd"."CMD_REQ"`).

| 오프셋 | 이름 | 엣지 기준 | 타입 | 설명 |
|---|---|---|---|---|
| +0 | `HB_EDGE` | W | UInt16 | 엣지 하트비트 (1초마다 증가) |
| +1 | `HB_PLC` | R | UInt16 | PLC 하트비트 |
| +2 | `CMD_SEQ` | W | UInt16 | 명령 순번 (`commandId` 해시 하위 16비트) |
| +3 | `CMD_CODE` | W | UInt16 | 사전 정의 명령 번호 |
| +4–5 | `CMD_VALUE` | W | REAL | 설정값 |
| +6 | `CMD_REQ` | W | Bool | 요청 |
| +7 | `CMD_ACK` | R | Bool | 수락 |
| +8 | `CMD_NAK` | R | Bool | 거부 |
| +9 | `CMD_REASON` | R | UInt16 | 거부 사유 |
| +10 | `CMD_DONE` | R | Bool | 완료 |
| +11–12 | `CMD_RESULT` | R | REAL | 적용 후 값 |

- 순서: SEQ·CODE·VALUE 쓰기 → REQ=1 → ACK 또는 NAK(2초 대기) → DONE과 RESULT → REQ=0 → PLC가 ACK·DONE을 0으로.
- `HB_EDGE`가 5초 이상 멈추면 PLC는 원격 명령을 받지 않는다 (SHOULD).
- 같은 `CMD_SEQ`는 다시 실행하지 않는다 (SHOULD).

## 4. IF-2 로컬 버스 (엣지 내부)

브로커는 Mosquitto, 네트워크는 `edge-internal`, 발행은 QoS 1이다.

| 토픽 | 발행 | 구독 |
|---|---|---|
| `local/v1/raw/{deviceId}` | C01 | C03 |
| `local/v1/birth/{deviceId}` | C01 | C03 |
| `local/v1/conn/{deviceId}` | C01 | C03, C05 |
| `local/v1/sys` | C05 | C03 |
| `local/v1/cmd/req` | C03 | C04 |
| `local/v1/cmd/ack` | C04 | C03 |
| `local/v1/cmd/write/{deviceId}` | C04 | C01 (상용 SW가 쓰기를 대행할 때만) |
| `local/v1/shadow/desired` | C03 | C05 |
| `local/v1/shadow/reported` | C05 | C03 |

페이로드

```json
// local/v1/raw/PLC-03 — 한 수집 주기의 변경분
[ { "tag": "weld/current", "ts": 1795400006080, "value": 245.0, "quality": "GOOD" } ]

// local/v1/birth/PLC-03 — 커넥터 기동, 재연결, 태그 구성 변경 시
{ "deviceId": "PLC-03", "connector": "opcua",
  "tags": [ { "tag": "weld/current", "type": "Float", "engUnit": "A" } ] }

// local/v1/conn/PLC-03
{ "deviceId": "PLC-03", "connected": true, "ts": 1795400000000, "reason": null }

// local/v1/sys — 60초 주기
{ "ts": 1795400060000, "metrics": { "cpu_pct": 12.5, "buffer_bytes": 0, "cert_days_left": 334 } }
```

- `ts`는 엣지 수집 시각(UTC epoch ms)이다 (MUST).
- `quality`는 `GOOD`, `UNCERTAIN`, `BAD` 중 하나다 (MUST).
- `local/v1/cmd/write/*`는 C04만 발행하도록 로컬 버스 ACL로 제한한다 (MUST).
- C03는 영속 세션(세션 만료 3,600초)으로 구독한다. 브로커 큐 한도는 장치 수 × 120초분 이상이다.

## 5. IF-3 엣지 ↔ 사이트 브로커 (F1)

### 5.1 접속

| 항목 | 값 |
|---|---|
| 프로토콜 | MQTT 5 over TLS 1.2 이상 |
| 주소 | 엣지 설정 번들의 `brokerUrl` (예: `mqtts://mqtt.p03.local:8883`) |
| 인증 | 상호 TLS. 클라이언트 인증서는 7장 프로파일 |
| 서버 검증 | 서버 인증서 SAN의 DNS 이름이 접속 주소와 같아야 한다 (MUST) |
| client id | `edge-{edge_node_id}` |
| keepalive | 30초 |
| Will | `spBv1.0/{G}/NDEATH/{E}`, QoS 1, retain 없음, payload에 `bdSeq` |
| 재접속 | 지수 백오프(1초부터 최대 60초) + 지터 ±20% |

### 5.2 토픽

Sparkplug B 3.0: `spBv1.0/{group_id}/{message_type}/{edge_node_id}[/{device_id}]`

| 메시지 | QoS | retain | 발행 | 비고 |
|---|---|---|---|---|
| NBIRTH | 0 | 없음 | C03 | 노드 메트릭 정의(`_sys/*`), `bdSeq`, `Node Control/Rebirth` |
| DBIRTH | 0 | 없음 | C03 | 장치 메트릭 전체 정의, alias |
| NDATA | 0 | 없음 | C03 | `_sys/*` 헬스 |
| DDATA | 0 | 없음 | C03 | 변경분 |
| DDEATH | 0 | 없음 | C03 | 장치 연결 끊김 |
| NDEATH | 1 | 없음 | 브로커 (Will) | |
| NCMD | 0 | 없음 | C07 | `Node Control/Rebirth = true`만 |
| DCMD | — | — | 금지 | ACL로 전면 차단 |
| STATE | 1 | 있음 | C07 | `spBv1.0/STATE/bridge-{G}`, payload `{"online":true,"timestamp":…}` |

사내 확장: `iiot/v1/{group_id}/{edge_node_id}/{channel}`

| channel | QoS | retain | 방향 | 페이로드 |
|---|---|---|---|---|
| `cmd/req` | 1 | 없음 | 브리지 → 엣지 | JWS compact (EdDSA) |
| `cmd/ack` | 1 | 없음 | 엣지 → 브리지 | JSON |
| `shadow/desired` | 1 | 있음 | 브리지 → 엣지 | JSON |
| `shadow/reported` | 1 | 있음 | 엣지 → 브리지 | JSON |

### 5.3 메트릭 규칙

| 항목 | 규칙 | 수준 |
|---|---|---|
| 이름 | 로컬 태그명 그대로 (예: `weld/current`) | MUST |
| alias | DBIRTH에서 부여, DATA는 alias 사용 | MUST |
| timestamp | 수집 시각 `ts` | MUST |
| `engUnit` | BIRTH의 메트릭 property | MUST |
| `quality` | 메트릭 property. `GOOD`, `UNCERTAIN`, `BAD` | MUST |
| `is_historical` | 저널에서 재전송하는 메시지는 true | MUST |
| seq | 0–255 순환, 메시지마다 +1. BIRTH에서 0으로 | MUST |
| 메시지 크기 | 256KB 이하 | MUST |

### 5.4 동작 계약

- C03는 STATE가 online인 것을 확인한 뒤에만 BIRTH와 DATA를 발행한다 (MUST).
- STATE offline이나 연결 끊김이면 발행을 멈추고 저널에만 쓴다 (MUST).
- NCMD Rebirth를 받으면 NBIRTH와 모든 DBIRTH를 다시 보낸다 (MUST).
- 재접속하면 끊기기 직전 10초분을 `is_historical=true`로 다시 보낸다 (MUST).
- 밀린 분량의 재전송 속도는 실시간의 5배 이하다 (MUST).

### 5.5 명령 봉투와 ACK

JWS 헤더 `{ "alg": "EdDSA", "kid": "cmd-sign-2026q4", "typ": "iiot-cmd+jws" }`, 페이로드 예

```json
{ "schemaVersion": "1.0",
  "commandId": "6f1c2b0e-8a7d-4c1e-9f3a-2d5b7e9c1a04",
  "target": { "site": "HHI-D01-P03", "edgeNodeId": "WELD-EDGE-012", "deviceId": "PLC-03",
              "commandCode": 1201, "tag": "weld/current_sp" },
  "value": 245.0, "valueType": "Float", "unit": "A",
  "precondition": { "tag": "weld/current_sp", "equals": 240.0, "tolerance": 0.5 },
  "riskLevel": "L2",
  "requester": { "type": "user", "id": "u12345" },
  "issuedAt": 1795400005000, "expiresAt": 1795400015000,
  "nonce": "b64:Qm9vdHN0cmFwTm9uY2U=" }
```

ACK

```json
{ "commandId": "6f1c2b0e-8a7d-4c1e-9f3a-2d5b7e9c1a04", "stage": "VERIFIED",
  "reasonCode": null, "readbackValue": 245.0,
  "edgeTs": 1795400006120, "plcTs": 1795400006080, "agentVersion": "1.0.0" }
```

| `stage` | 발행 시점 |
|---|---|
| `RECEIVED` | 수신 즉시 |
| `REJECTED` | G4 또는 PLC 거부 즉시 |
| `EXECUTED` | DONE 확인 |
| `VERIFIED` | 재읽기 값이 목표값 ± 허용오차 |
| `EXPIRED` | TTL 경과 |

`reasonCode`: `E_SIG`, `E_TARGET`, `E_EXPIRED`, `E_DUP`, `E_WHITELIST`, `E_PRECONDITION`, `E_LOCAL_DISABLED`, `E_PLC_REJECT`, `E_PLC_TIMEOUT`, `E_READBACK`.

### 5.6 헬스 메트릭 (`NDATA _sys/*`)

기존: `cpu_pct`, `mem_pct`, `disk_pct`, `buffer_bytes`, `buffer_remain_h`, `clock_offset_ms`, `plc_conn/{deviceId}`, `last_collect_ts/{deviceId}`, `collect_err_cnt`, `agent_ver`, `connector_ver`, `contract_ver`, `deploy_rev`, `docker_ver`, `unhealthy_cnt`, `container_restarts`, `cert_days_left`, `cmd_local_enabled`

신규: `buffer_oldest_age_s`(UInt32), `buffer_dropped_total`(UInt64), `replay_rate`(Float, 건/초), `journal_state`(String: LIVE, HOLD, REPLAY)

## 6. IF-4 브리지 ↔ Kafka (F4)

### 6.1 라우팅

| 방향 | 입력 | 출력 토픽 | key | value |
|---|---|---|---|---|
| 상향 | DBIRTH, DDATA | `iiot.raw.{site}` | `edgeNodeId/deviceId` | Sparkplug 바이트 그대로 |
| 상향 | NBIRTH, DBIRTH | `iiot.device.birth.{site}` | `edgeNodeId[/deviceId]` | Sparkplug 바이트 그대로 |
| 상향 | NBIRTH, NDEATH, DBIRTH, DDEATH | `iiot.device.lifecycle` | `edgeNodeId[/deviceId]` | JSON |
| 상향 | NDATA `_sys/*` | `iiot.device.health` | `edgeNodeId` | JSON |
| 상향 | `cmd/ack` | `iiot.cmd.result` | `commandId` | JSON 그대로 |
| 상향 | `shadow/reported` | `iiot.device.shadow.reported` | `edgeNodeId` | JSON 그대로 |
| 하향 | `iiot.cmd.request.{site}` | `iiot/v1/{G}/{E}/cmd/req` | — | JWS 그대로 |
| 하향 | `iiot.device.shadow.desired.{site}` | `iiot/v1/{G}/{E}/shadow/desired` (retain) | — | JSON 그대로 |

### 6.2 헤더 (상향 레코드 공통)

| 헤더 | 예 |
|---|---|
| `site` | `HHI-D01-P03` |
| `groupId` | `HHI-D01-P03` |
| `edgeNodeId` | `WELD-EDGE-012` |
| `deviceId` | `PLC-03` (노드 메시지는 없음) |
| `msgType` | `DDATA` |
| `seq` | `42` |
| `brokerRecvTs` | `1795400006102` |
| `bridgeId` | `bridge-HHI-D01-P03` |
| `contractVer` | `1.0` |

### 6.3 JSON 값

```json
// iiot.device.lifecycle
{ "type": "NBIRTH", "site": "HHI-D01-P03", "edgeNodeId": "WELD-EDGE-012",
  "deviceId": null, "bdSeq": 7, "ts": 1795400000000 }

// iiot.device.health
{ "edgeNodeId": "WELD-EDGE-012", "ts": 1795400060000,
  "metrics": { "cpu_pct": 12.5, "buffer_bytes": 0, "journal_state": "LIVE", "cert_days_left": 334 } }
```

### 6.4 프로듀서·컨슈머 설정

- 프로듀서: `acks=all`, `enable.idempotence=true`, 압축 `lz4` (MUST).
- 하향 컨슈머 그룹: `bridge-{site}`. 오프셋은 MQTT 발행 성공 뒤에 커밋한다 (MUST).
- 5초 이상 쓰지 못하면 브리지는 STATE offline을 발행한다 (MUST).

### 6.5 접속 패키지 (P5 → P4)

Kafka 콘솔이 사이트를 온보딩하면서 내보내고, 사이트 콘솔이 가져온다.

```json
{ "site": "HHI-D01-P03",
  "bootstrapServers": "kafka-d01.hhi.local:9093",
  "principal": "bridge-HHI-D01-P03",
  "auth": "mtls",
  "topics": {
    "write": ["iiot.raw.HHI-D01-P03", "iiot.device.birth.HHI-D01-P03", "iiot.device.lifecycle",
              "iiot.device.health", "iiot.cmd.result", "iiot.device.shadow.reported"],
    "read":  ["iiot.cmd.request.HHI-D01-P03", "iiot.device.shadow.desired.HHI-D01-P03"] },
  "caCert": "-----BEGIN CERTIFICATE-----…",
  "contractVer": "1.0" }
```

## 7. IF-5 인증서 등록 (F11)

EST(RFC 7030) 경로를 쓴다. 주소는 `https://{ra}:8443`.

| 동작 | 경로 | 인증 | 요청 | 응답 |
|---|---|---|---|---|
| CA 인증서 받기 | `GET /.well-known/est/cacerts` | 없음 | — | PKCS#7 |
| 최초 발급 | `POST /.well-known/est/simpleenroll` | `Authorization: Bearer {1회용 토큰}` | PKCS#10 CSR | PKCS#7 인증서 |
| 갱신 | `POST /.well-known/est/simplereenroll` | 기존 인증서 mTLS | PKCS#10 CSR | PKCS#7 인증서 |

인증서 프로파일

| 항목 | 값 |
|---|---|
| Subject | `CN={edge_node_id}, OU={group_id}` |
| SAN | `URI:urn:iiot:{group_id}:{edge_node_id}` |
| 키 | ECDSA P-256. TPM에서 생성, 반출 금지 |
| 용도 | clientAuth |
| 유효기간 | 365일. 만료 30일 전부터 갱신 시도 |

오류

| HTTP | 뜻 | C15의 동작 |
|---|---|---|
| 401 | 토큰이 없거나 만료, 이미 사용 | 중단하고 운영자에게 표시 |
| 403 | CSR의 ID가 등록값과 다름 | 중단하고 운영자에게 표시 |
| 409 | 이미 유효한 인증서가 있음 (최초 발급) | 갱신 경로로 전환 |
| 503 | PKI에 닿지 않음 | 5분 뒤 재시도 |

## 8. IF-6 번들 (F3)

### 8.1 공통 배포 번들

| 항목 | 값 |
|---|---|
| 저장소 | `{registry}/iiot/edge-bundle` |
| 태그 | 링 태그 `ring-5`, `ring-25`, `ring-100`, `ring-cmd` (다이제스트를 가리킴) |
| artifactType | `application/vnd.iiot.edge.bundle.v1` |
| 서명 | cosign. 공개키는 골든 이미지의 `/etc/iiot/trust/cosign.pub` |

```
bundle.yaml          # version, contractVer, minAgentVer, 서비스 목록
compose.yaml         # 프로파일 포함. 이미지는 ${IIOT_REGISTRY}/…@sha256:… 고정
config/              # 서비스 기본 설정
trust/               # 명령 서명 공개키 (현재 + 다음, 최대 2개)
```

`compose.yaml` 규칙 (CI와 C15가 모두 검사)

| # | 규칙 |
|---|---|
| R1 | 이미지는 다이제스트 고정, 레지스트리는 `${IIOT_REGISTRY}` |
| R2 | `ports:` 금지 |
| R3 | `privileged`, `network_mode: host`, `pid: host` 금지 |
| R4 | Docker 소켓 마운트 금지 |
| R5 | 모든 서비스에 `healthcheck` |
| R6 | `restart: unless-stopped` |
| R7 | CPU·메모리 limit |
| R10 | `devices:`는 C03의 `/dev/tpmrm0`만 |
| R11 | 키·인증서는 파일 마운트. 환경변수 전달 금지 |

### 8.2 엣지 설정 번들

| 항목 | 값 |
|---|---|
| 저장소 | `{registry}/iiot/edge-config/{edge_node_id}` |
| 태그 | `current` |
| artifactType | `application/vnd.iiot.edge.config.v1` |
| 내용 | `edge-config.yaml` 1개 |

```yaml
apiVersion: iiot/v1
kind: EdgeConfig
edgeNodeId: WELD-EDGE-012        # 인증서 CN과 다르면 적용 거부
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
      whitelist: [ { commandCode: 1201, tag: weld/current_sp, min: 80.0, max: 320.0 } ]
```

- C15는 `edgeNodeId`가 자기 인증서 CN과 다르면 적용하지 않는다 (MUST).
- 스키마 검증에 실패하면 현재 설정을 유지하고 상태를 `CONFIG_INVALID`로 보고한다 (MUST).

## 9. IF-7 호스트 ↔ 컨테이너 규약

| 경로 | 주인 | 내용 | 컨테이너 마운트 |
|---|---|---|---|
| `/etc/iiot/certs/edge.crt`, `ca.crt` | C15 | 엣지 인증서, CA 체인 | C03 읽기 전용 |
| `/dev/tpmrm0` | 호스트 | TPM. 키 핸들은 `/etc/iiot/certs/key.ref` | C03 |
| `/etc/iiot/trust/` | C15 (번들에서 복사) | 명령 서명 공개키 | C04 읽기 전용 |
| `/etc/iiot/local/cmd-switch` | 현장 운영자 | 로컬 명령 스위치 (`enabled`, `disabled`) | C04 읽기 전용 |
| `/opt/iiot/current/` | C15 | 적용 중인 번들과 렌더링된 파일 | — |
| `/opt/iiot/current/render/.env` | C15 | Compose 변수 | Compose가 읽음 |
| `/opt/iiot/current/render/connectors/{deviceId}.yaml` | C15 | 커넥터 설정 | C01, C04 읽기 전용 |
| `/var/lib/iiot/buffer/` | C03 | 업링크 저널 | C03 읽기·쓰기 |
| `/run/iiot/host-metrics.json` | C15 | 호스트·컨테이너 지표 (30초) | C05 읽기 전용 |

`.env` 키: `IIOT_REGISTRY`, `IIOT_BROKER_URL`, `COMPOSE_PROFILES`, `IIOT_JOURNAL_RETAIN_HOURS`, `IIOT_JOURNAL_REPLAY_FACTOR`, `IIOT_JOURNAL_REWIND_SECONDS`, `IIOT_CONTRACT_VER`. 엣지 ID는 넣지 않는다.

`host-metrics.json`

```json
{ "ts": 1795400060000, "cpuPct": 12.5, "memPct": 41.0,
  "disk": { "rootPct": 22.0, "bufferPct": 3.1 },
  "clockOffsetMs": 3, "dockerVer": "27.3.1",
  "deployRev": "sha256:9f2c…", "configRev": "sha256:41ab…",
  "certDaysLeft": 334, "unhealthy": 0, "restarts": 0,
  "containers": [ { "name": "uplink", "state": "running", "health": "healthy", "restarts": 0 } ] }
```

헬스 규약: 자체 개발 서비스는 컨테이너 안 `http://localhost:{port}/actuator/health`에서 200을 돌려준다. 준비되지 않으면 503이다.

## 10. IF-8 운영 지표

| 항목 | 규칙 |
|---|---|
| 형식 | Prometheus 텍스트 |
| 경로 | 자체 개발 서비스 `/actuator/prometheus`, EMQX·Kafka는 제품 기본 exporter |
| 공통 라벨 | `site`, `component`, `instance` |
| 이름 | `iiot_{component}_{대상}_{단위}` (예: `iiot_bridge_produce_latency_seconds`) |
| 콘솔 인증 | Keycloak OIDC. 역할 `viewer`, `operator`, `admin` |
| 감사 | 콘솔의 변경 동작은 누가·언제·무엇을 남긴다 (MUST) |

## 11. 스텁 (파트 독립 개발용)

| 스텁 | 제공 파트 | 쓰는 파트 | 하는 일 |
|---|---|---|---|
| 설비 시뮬레이터 | P1 | P3 | IF-1 전체 |
| 사이트 스텁 | P3 시험 키트 | P3 | 단일 브로커 + STATE 발행기 + NCMD 발신 |
| 엣지 스텁 | P4 시험 키트 | P4, P5 | Sparkplug 엣지 N대를 흉내. 부하 생성 겸용 |
| 개발용 Kafka | P5 (Compose) | P4 | 단일 노드, 토픽 카탈로그 적용 |
| raw 생성기 | P5 시험 키트 | P5 | `iiot.raw`·birth·health 레코드 생성 |
| 개발용 EST | P4 (C20 개발 모드) | P2 | 내장 개발 CA로 발급 |
| 개발용 레지스트리 | P2 시험 키트 | P2, P3 | OCI 레지스트리 + 서명된 `hello` 번들 |
| 명령 시험 서명기 | P3 시험 키트 | P3, P4 | 개발 키로 JWS 명령 생성 (개발 환경 전용) |

- 스텁도 이 계약을 지킨다. 스텁으로 통과한 시험은 실제 파트와 붙여 다시 돌린다.

## 12. 적합성 시험 (TCK)

| 대상 | 시험 | 통과 기준 |
|---|---|---|
| 엣지 (P3) | Sparkplug TCK edge profile + 사내 확장 | 전 항목 통과 |
| 브리지 (P4) | Sparkplug TCK host profile + 라우팅·헤더 검사 | 전 항목 통과 |
| 시뮬레이터 (P1) | IF-1 주소·타입·핸드셰이크 검사 | 전 항목 통과 |
| 번들 (P2, P3) | R1–R11 정책 검사, 서명 검증 | 위반 0건 |
| Kafka (P5) | 토픽 카탈로그 드리프트 검사 | 차이 0건 |

## 부록. 변경 이력

| 버전 | 일자 | 내용 |
|---|---|---|
| 1.0 | 2026-11-30 | 최초 작성. v0.2-C의 연계 계약에 birth 토픽, 저널 지표, EST, 번들 2종, 접속 패키지를 더함 |
