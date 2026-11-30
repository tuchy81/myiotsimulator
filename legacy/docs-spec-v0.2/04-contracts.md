# 공통 계약 (토픽 · 페이로드 · 헤더 · 명령 서명)

> 구현: `contracts/` Java 라이브러리. C01·C03·C07·hub-service·site-admin·cmd-stub가 모두 이 라이브러리로 토픽을 조립·파싱하고 페이로드를 직렬화한다.
> 토픽 문자열을 각 모듈에서 직접 만들지 않는다. 컨셉의 "토픽 규칙은 공통 계약 라이브러리에 있고 엣지 설정으로 바꿀 수 없다"를 코드로 보장한다.

`contractVer` 현재 값: **`1.0`**. 호환되지 않는 변경은 메이저 증가.

## 1. 식별자 규칙 (`IdRules`)

| 식별자 | 정규식 | 예 | 원천 |
|---|---|---|---|
| site / group_id `{G}` | `^[A-Z0-9-]{1,32}$` | `HHI-D01-P03` | C11 등록 |
| edge_node_id `{E}` | `^[A-Z0-9-]{1,32}$` | `WELD-EDGE-012` | C11 등록 → 인증서 SAN |
| device_id `{D}` | `^[A-Z0-9-]{1,32}$` | `PLC-03` | C01 설정 → 로컬 토픽 |
| 로컬 태그 / 메트릭 이름 | `^[a-z0-9_]+(/[a-z0-9_]+)*$`, 최대 128자 | `weld/current` | C01 설정 |
| asset_id | `^AST-[0-9]{6}$` | `AST-000731` | C13 채번 |
| metric_id | `^[A-Z0-9_]{1,64}$` | `WELD_CURRENT` | C13 |
| commandId | UUIDv7 | | C10 |
| SAN URI | `urn:iiot:{G}:{E}` | `urn:iiot:HHI-D01-P03:WELD-EDGE-012` | dev CA |

`/`, `+`, `#`는 모든 ID에서 금지. 규칙 위반 값은 받는 쪽에서 버리고 오류 카운터를 올린다.

## 2. 토픽 (`Topics`)

### 2.1 로컬 버스 (C02)

| 토픽 | 발행 | 구독 | QoS / retain |
|---|---|---|---|
| `local/v1/raw/{D}` | C01 | C03 | 0 / false |
| `local/v1/birth/{D}` | C01 | C03 | 1 / true |
| `local/v1/conn/{D}` | C01 | C03, C05 | 1 / true |
| `local/v1/cmd/req` | C03 | C04 | 1 / false |
| `local/v1/cmd/ack` | C04 | C03 | 1 / false |
| `local/v1/cmd/write/{D}` | C04 | C01 (B형) | 1 / false |
| `local/v1/sys` | C05 | C03 | 0 / false |
| `local/v1/shadow/desired` · `reported` | C03 · C05 | C05 · C03 | 1 / true (2차) |

### 2.2 사이트 브로커 (C06)

| 토픽 | 발행 | 구독 | QoS / retain |
|---|---|---|---|
| `spBv1.0/STATE/bridge-{G}` | C07 | C03, site-admin | 1 / true |
| `spBv1.0/{G}/NBIRTH/{E}` | C03 | C07 | 0 / false |
| `spBv1.0/{G}/NDEATH/{E}` | C03 (Will) | C07 | 1 / false |
| `spBv1.0/{G}/NDATA/{E}` | C03 | C07 | 0 / false |
| `spBv1.0/{G}/DBIRTH/{E}/{D}` | C03 | C07 | 0 / false |
| `spBv1.0/{G}/DDATA/{E}/{D}` | C03 | C07 | 0 / false |
| `spBv1.0/{G}/DDEATH/{E}/{D}` | C03 | C07 | 0 / false |
| `spBv1.0/{G}/NCMD/{E}` | C07 | C03 | 0 / false |
| `spBv1.0/{G}/DCMD/#` | **사용 금지 (ACL 전면 차단)** | | |
| `iiot/v1/{G}/{E}/cmd/req` | C07 | C03 | 1 / false |
| `iiot/v1/{G}/{E}/cmd/ack` | C03 | C07 | 1 / false |
| `iiot/v1/{G}/{E}/shadow/desired` · `reported` | C07 · C03 | C03 · C07 | 1 / true (2차) |

### 2.3 Kafka

[01-hub-kafka.md §1.2](01-hub-kafka.md) 토픽 표가 기준. 라이브러리는 `KafkaTopics.raw(site)`, `.std(site)`, `.dlq(site)`, `.cmdRequest(site)` 및 상수(`LIFECYCLE`, `HEALTH`, `CMD_RESULT`, `DEVICE_STATE`, `CMD_AUDIT`)를 제공한다.

## 3. 로컬 버스 페이로드 (JSON, UTF-8)

### 3.1 `local/v1/raw/{D}`
```json
[
  { "tag": "weld/current", "ts": 1795400006080, "value": 245.0, "quality": "GOOD" },
  { "tag": "weld/voltage", "ts": 1795400006080, "value": 31.2,  "quality": "GOOD" }
]
```
`quality`: `GOOD` | `BAD` | `UNCERTAIN`. `value`: number | boolean | string.

### 3.2 `local/v1/birth/{D}`
```json
{ "deviceId": "PLC-03", "protocol": "modbus-tcp", "ts": 1795400000000,
  "tags": [
    { "name": "weld/current", "type": "float", "unit": "A" },
    { "name": "run/state",    "type": "int32", "unit": null }
  ] }
```
`type`: `bool` | `int32` | `int64` | `float` | `double` | `string` (Sparkplug 데이터 타입으로 1:1 매핑).

### 3.3 `local/v1/conn/{D}`
```json
{ "online": false, "ts": 1795400010000, "error": "connect timeout" }
```

### 3.4 `local/v1/cmd/req`
JWS compact 문자열 원문 (§5). C03는 바이트 그대로 중계.

### 3.5 `local/v1/cmd/ack` (= `iiot/v1/{G}/{E}/cmd/ack` 페이로드)
```json
{ "commandId": "0193f2a4-7b1e-7c3a-9f00-1a2b3c4d5e6f", "stage": "EXECUTED",
  "reasonCode": null, "readbackValue": 240.0, "edgeTs": 1795400020123, "plcTs": 1795400020100 }
```
`stage`: `RECEIVED` | `EXECUTED` | `VERIFIED` | `REJECTED` | `EXPIRED`
`reasonCode`: `E_SIG` | `E_TARGET` | `E_EXPIRED` | `E_DUP` | `E_WHITELIST` | `E_LOCAL_DISABLED` | `E_PRECONDITION` | `E_PLC_REJECT` | `E_PLC_TIMEOUT`

## 4. Kafka 헤더 (`KafkaHeaders`, 값은 UTF-8 문자열)

C07이 상향 레코드에 붙인다.

| 헤더 | 필수 | 예 | 설명 |
|---|---|---|---|
| `site` | Y | `HHI-D01-P03` | |
| `groupId` | Y | `HHI-D01-P03` | MVP는 site와 동일 |
| `edgeNodeId` | Y | `WELD-EDGE-012` | |
| `deviceId` | 장치 메시지만 | `PLC-03` | |
| `msgType` | Y | `DDATA` | NBIRTH, NDEATH, NDATA, DBIRTH, DDATA, DDEATH, CMD_ACK |
| `seq` | Sparkplug만 | `42` | |
| `bdSeq` | NBIRTH·NDEATH | `7` | |
| `brokerRecvTs` | Y | `1795400006102` | 브리지 수신 시각(ms) |
| `bridgeId` | Y | `bridge-HHI-D01-P03#1` | 인스턴스 구분 |
| `contractVer` | Y | `1.0` | |

하향(`iiot.cmd.request.{site}`)에는 C10이 `edgeNodeId`, `commandId`, `contractVer`를 붙인다.

## 5. 명령 JWS

- 알고리즘: `EdDSA` (Ed25519), JWS compact serialization
- 헤더: `{"alg":"EdDSA","kid":"hub-cmd-2026-01","typ":"iiot-cmd+jwt"}`
- 클레임:

```json
{ "commandId": "0193f2a4-7b1e-7c3a-9f00-1a2b3c4d5e6f",
  "site": "HHI-D01-P03", "edgeNodeId": "WELD-EDGE-012", "deviceId": "PLC-03",
  "tag": "weld/current_setpoint", "action": "WRITE", "value": 240.0,
  "assetId": "AST-000731", "metricId": "WELD_CURRENT",
  "iat": 1795400020, "exp": 1795400030, "requestedBy": "operator01" }
```

- `exp - iat` = ttlSec (기본 10초). 엣지는 `exp` 경과 시 `E_EXPIRED`.
- 엣지 검증 순서(C04·cmd-stub): 서명·kid → `site`·`edgeNodeId` = 자기 ID → `exp` → `commandId` 중복 → (C04) 화이트리스트·로컬 스위치·사전조건.
- 라이브러리 제공: `CommandJws.sign(claims, signer)`, `CommandJws.verify(jws, publicKeys)` (nimbus-jose-jwt 사용).

## 6. 허브 출력 페이로드

### 6.1 StdRecord (`iiot.std.{site}`, key = `asset_id`)
```json
{ "asset_id": "AST-000731", "metric_id": "WELD_CURRENT", "ts_ms": 1795400006080,
  "value": 245.0, "quality": "GOOD", "unit": "A", "is_historical": false,
  "site": "HHI-D01-P03", "edge_node_id": "WELD-EDGE-012", "device_id": "PLC-03",
  "source_metric": "weld/current", "contract_ver": "1.0" }
```

### 6.2 DeviceState (`iiot.device.state`, compacted)
key `HHI-D01-P03/WELD-EDGE-012` (엣지) 또는 `HHI-D01-P03/WELD-EDGE-012/PLC-03` (장치)
```json
{ "kind": "EDGE", "site": "HHI-D01-P03", "edgeNodeId": "WELD-EDGE-012", "deviceId": null,
  "state": "ONLINE", "reason": "NBIRTH", "bdSeq": 7, "buffering": false,
  "since": 1795400000000, "lastSeen": 1795400060000,
  "health": { "uptime_s": 3600, "buffer_bytes": 0, "buffer_remain_h": 71.5, "plc_conn": "2/2", "cert_days_left": 364 } }
```
`state`: `ONLINE` | `OFFLINE` | `STALE`

### 6.3 Command audit (`iiot.cmd.audit`)
```json
{ "commandId": "…", "event": "SENT", "actor": "operator01", "ts": 1795400020001,
  "detail": { "site": "HHI-D01-P03", "target": "AST-000731/WELD_CURRENT", "value": 240.0 } }
```

## 7. Sparkplug 사용 규칙 요약

- 네임스페이스 `spBv1.0`, Sparkplug B 3.0, Tahu 인코딩
- STATE 페이로드는 JSON `{"online":bool,"timestamp":ms}` (3.0 규격)
- DATA는 alias만 싣는다(이름 생략). alias는 DBIRTH에서 부여
- 메트릭 속성: `engUnit`(DBIRTH). 품질은 Sparkplug `quality` 속성(192=GOOD, 0=BAD, 64=UNCERTAIN)으로 전달
- `is_historical`: 메트릭 플래그 사용
- 메시지 최대 256KB

## 8. 계약 테스트 (TCK)

`contracts/src/testFixtures`에 공통 테스트 벡터(토픽 조립/파싱, 페이로드 직렬화, JWS 서명/검증, Sparkplug 인코딩 왕복)를 두고 C03·C07·hub-service 테스트가 이를 재사용한다.
