# 스펙 03. 엣지 런타임 (C01–C05, 업링크 저널) v1.0

> **이력 문서 (현재 기준 아님).** 스펙 03 v1.0 (정적 수집 서비스·`conn-*` 프로파일 기준). 내용은 현재 문서에 흡수됐고 어긋나면 현재 문서가 맞다. 현재 기준은 [아키텍처 v2.5](../specs-v2.3/iiot-platform-architecture.md)와 [구현 사양서 v2.4](../specs-v2.3/iiot-implementation-spec.md)(계약 2.0)이다.

| 항목 | 내용 |
|---|---|
| 버전 | 1.0 |
| 일자 | 2026-11-30 |
| 파트 | P3 |
| 상위 문서 | `iiot-architecture-v1.0.md`, `iiot-spec-00-interface-contract-v1.0.md` (IF-1, IF-2, IF-3, IF-6, IF-7) |
| 맞물리는 파트 | P1 시뮬레이터, P2 배포 모듈, P4 DMZ |

## 1. 목적과 범위

- 설비 값을 읽어 Sparkplug로 사이트 브로커에 올리고, 검증된 명령만 설비에 쓴다.
- 산출물은 컨테이너 이미지와 공통 배포 번들이다. 설치는 C15가 한다. 이 파트는 C15의 구현을 모른 채 규약(IF-6, IF-7)만 따른다.

| 포함 | 제외 |
|---|---|
| C01 표준 수집 커넥터 (OPC UA, Modbus, LoRa 구독형) | 호스트 설치, 번들 적용 (P2) |
| C02 로컬 버스 설정 | 사이트 브로커, 브리지 (P4) |
| C03 업링크 에이전트와 업링크 저널 | 명령 서명 (C10, 2차) |
| C04 명령 에이전트 | 상용 SW 자체 (어댑터만 포함) |
| C05 헬스·섀도 에이전트 | |
| 공통 배포 번들 (`compose.yaml`, 기본 설정, CI) | |
| 시험 키트 (사이트 스텁, 명령 시험 서명기) | |

## 2. 구성

```mermaid
%%{init: {"theme": "neutral"}}%%
flowchart BT
  PLC["설비 또는 시뮬레이터"]
  subgraph OT["edge-ot"]
    C01["C01 수집 커넥터"]
    C04["C04 명령 에이전트"]
  end
  subgraph IN["edge-internal (외부 통신 없음)"]
    C02["C02 로컬 버스"]
    C05["C05 헬스·섀도"]
  end
  subgraph UP["edge-uplink"]
    C03["C03 업링크"]
  end
  JRN[("업링크 저널")]
  BRK["사이트 브로커"]
  C01 --> PLC
  C04 --> PLC
  C01 --> C02
  C04 --> C02
  C05 --> C02
  C03 --> C02
  C03 --- JRN
  C03 --> BRK
```

| 서비스 | 이미지 | 프로파일 | 네트워크 | CPU / 메모리 한도 | oom_score_adj |
|---|---|---|---|---|---|
| `localbus` (C02) | `iiot/mosquitto` | `core` | edge-internal | 0.5 / 256MB | −300 |
| `uplink` (C03) | `iiot/uplink-agent` | `core` | edge-internal, edge-uplink | 1.0 / 2GB | −300 |
| `health` (C05) | `iiot/health-agent` | `core` | edge-internal | 0.5 / 512MB | 0 |
| `cmd` (C04) | `iiot/cmd-agent` | `cmd` | edge-internal, edge-ot | 1.0 / 1GB | −500 |
| `collector-opcua` (C01) | `iiot/collector` | `conn-opcua` | edge-internal, edge-ot | 1.0 / 1GB | 0 |
| `collector-modbus` (C01) | `iiot/collector` | `conn-modbus` | edge-internal, edge-ot | 0.5 / 512MB | 0 |
| `collector-lora` (C01) | `iiot/collector` | `conn-lora` | edge-internal, edge-ot | 0.5 / 512MB | 0 |

- `edge-internal`은 `internal: true`다. 로컬 버스는 이 네트워크에만 붙는다 (MUST).
- `edge-uplink`에는 `uplink`만 붙는다 (MUST).
- 모든 서비스는 스펙 00의 R1–R11을 지킨다.

## 3. 기술 기준

| 항목 | 선택 |
|---|---|
| 언어·프레임워크 | Java 21, Spring Boot 3 |
| Sparkplug | Eclipse Tahu |
| OPC UA 클라이언트 | Eclipse Milo |
| 로컬 버스 | Eclipse Mosquitto |
| 저널 | SQLite (sqlite-jdbc), WAL |
| TPM 키 사용 | PKCS#11 (`/dev/tpmrm0`) |
| 계약 | 공통 계약 라이브러리 `iiot-contract` (토픽 빌더·파서, 스키마) |
| 빌드 | 이미지 다이제스트 고정, 번들은 cosign 서명 |

## 4. C02 로컬 버스

| 항목 | 값 |
|---|---|
| 리스너 | 1883, `edge-internal`에서만 |
| 인증 | 서비스별 계정 (번들의 기본 설정). 익명 금지 |
| ACL | 서비스별 발행·구독 토픽을 스펙 00의 4장 표대로 제한. `local/v1/cmd/write/#`는 `cmd`만 발행 |
| 영속 | `persistence true`, 볼륨 `localbus-data` |
| 큐 | `max_queued_messages` 10,000 (PLC 20대 × 120초분의 4배) |

## 5. C01 수집 커넥터

### 5.1 공통

- 이미지 하나에 드라이버를 플러그인으로 담는다. 프로파일마다 드라이버 하나로 실행한다.
- 설정은 `/opt/iiot/current/render/connectors/{deviceId}.yaml`(C15가 렌더링)에서 읽는다.
- 장치마다 독립된 수집 루프를 돈다. 한 장치가 느려도 다른 장치에 영향을 주지 않는다 (MUST).

| 동작 | 규칙 |
|---|---|
| 기동·재연결 | `local/v1/birth/{deviceId}` 발행 → `local/v1/conn/{deviceId}` (connected=true) |
| 수집 | 주기마다 변경된 태그만 모아 `local/v1/raw/{deviceId}`로 1건 발행 |
| 시각 | 엣지 수신 시각을 `ts`로 쓴다. PLC 시각은 쓰지 않는다 (아키텍처 O21) |
| 끊김 | `conn`(connected=false, reason) 발행. 지수 백오프로 재연결 (1초부터 최대 30초) |
| 오류 | 읽기 실패 태그는 `quality: BAD`로 발행. 오류 수를 C05에 전달 |

### 5.2 드라이버

| 드라이버 | 방식 | 설정 키 |
|---|---|---|
| `opcua` | 구독(MonitoredItem). samplingInterval = `scanIntervalMs` | `endpoint`, `security`, `tags[].nodeId` |
| `modbus` | 주기 폴링. 연속 주소는 묶어서 읽음 | `host`, `port`, `unitId`, `tags[].address`, `words` |
| `lora` | LNS 브로커에 접속해 uplink 토픽을 구독 | `brokerUrl`, `topicFilter`, `fields` 매핑 |

LoRa 드라이버

- `devEUI`(대문자)를 `device_id`로 쓴다. 엣지 설정에 등록된 `devEUI`만 받는다.
- `ts`는 LNS 수신 시각이다. RSSI, SNR, 배터리를 태그로 함께 발행한다.
- 센서별 기대 주기의 N배(기본 3) 동안 수신이 없으면 `conn`(connected=false)을 낸다.

### 5.3 상용 SW 연결

| 설치 형태 | 방식 |
|---|---|
| 컨테이너 | `vendor-*` 프로파일로 올리고 `local/vendor/#`에 발행. 어댑터 서비스가 계약 JSON으로 변환 |
| Windows VM·네이티브 | OPC UA 서버로 노출하게 하고 `opcua` 드라이버가 읽음 |

## 6. C03 업링크 에이전트

### 6.1 모듈

| 모듈 | 하는 일 |
|---|---|
| Identity | 인증서 SAN에서 `{G}`, `{E}`를 읽음. 실패하면 기동하지 않음 |
| LocalIngest | 로컬 버스 구독(영속 세션). 받은 메시지를 정규화 |
| Journal | 업링크 저널 읽기·쓰기 (7장) |
| Sender | 상태 기계(LIVE, HOLD, REPLAY)에 따라 저널에서 읽어 전송 |
| SparkplugCodec | BIRTH·DATA·DEATH 인코딩, alias와 seq 관리 |
| HostWatch | `spBv1.0/STATE/bridge-{G}` 구독. online·offline을 Sender에 전달 |
| Downlink | `cmd/req`, `shadow/desired`, `NCMD` 수신. 로컬 버스로 전달하거나 Rebirth 실행 |
| Metrics | 저널·전송 지표를 C05에 제공 |

### 6.2 접속과 BIRTH

1. 로컬 버스에 접속하고 구독을 건다.
2. 사이트 브로커에 mTLS로 접속한다. Will은 NDEATH다.
3. STATE, NCMD, `cmd/req`, `shadow/desired`를 구독한다.
4. STATE online을 확인하면 NBIRTH, 그다음 장치별 DBIRTH를 보낸다.
5. `local/v1/birth`를 아직 받지 못한 장치는 DBIRTH를 보내지 않고 그 장치의 DATA도 보내지 않는다.

### 6.3 전송 규칙

- 한 장치의 한 수집 주기가 DDATA 1건이다. 256KB를 넘으면 나눈다.
- `local/v1/birth`의 태그 구성이 바뀌면 그 장치의 DBIRTH를 다시 보낸다.
- `conn`(connected=false)을 받으면 DDEATH를 보낸다.
- `device_id`가 형식에 맞지 않거나 등록되지 않은 장치의 메시지는 버리고 오류 수에 더한다.
- 명령과 ACK는 저널을 거치지 않는다 (MUST).

### 6.4 하향 처리

| 수신 | 동작 |
|---|---|
| NCMD `Node Control/Rebirth` | NBIRTH와 모든 DBIRTH를 다시 발행 |
| `cmd/req` | 원문 그대로 `local/v1/cmd/req`로. 검증하지 않음 |
| `shadow/desired` | 원문 그대로 `local/v1/shadow/desired`로 |
| STATE offline | Sender를 HOLD로 |
| STATE online | 밀린 분량이 있으면 REPLAY, 없으면 LIVE로 |

## 7. 업링크 저널

### 7.1 저장 구조

```
/var/lib/iiot/buffer/
  seg-2026113014.db      # 1시간에 1개 (UTC)
  seg-2026113015.db
  cursor.db              # 전송 위치
```

```sql
-- seg-*.db
CREATE TABLE msg (
  id        INTEGER PRIMARY KEY AUTOINCREMENT,
  ts_ms     INTEGER NOT NULL,     -- 수집 시각
  device_id TEXT    NOT NULL,     -- 노드 메시지는 ''
  kind      INTEGER NOT NULL,     -- 1 data, 2 birth 정의, 3 conn, 4 sys
  payload   BLOB    NOT NULL      -- 정규화된 메트릭 묶음 (Protobuf)
);

-- cursor.db
CREATE TABLE cursor (
  name       TEXT PRIMARY KEY,    -- 'sent'
  segment    TEXT NOT NULL,
  last_id    INTEGER NOT NULL,
  updated_ms INTEGER NOT NULL
);
```

| 설정 | 값 |
|---|---|
| `journal_mode` | WAL |
| `synchronous` | NORMAL |
| 커밋 | 1초마다 또는 500건마다 (먼저 닿는 쪽) |
| 세그먼트 전환 | 매시 정각 (UTC) |
| 보존 | `retainHours`(기본 72). 지난 세그먼트 파일 삭제 |
| 용량 한도 | 파티션의 95%. 넘으면 가장 오래된 세그먼트부터 삭제 |

### 7.2 상태 기계

| 상태 | 들어오는 조건 | 동작 |
|---|---|---|
| LIVE | 연결됨, STATE online, 커서가 끝에 있음 | 쓰고 바로 전송 |
| HOLD | 연결 끊김 또는 STATE offline | 쓰기만 함. 커서 정지 |
| REPLAY | 복귀했고 커서가 끝보다 뒤 | 새 메시지는 바로 전송, 밀린 메시지는 `is_historical=true`로 제한 속도 전송 |

- 복귀하면 커서를 `rewindSeconds`(기본 10초)만큼 되감는다. 되감은 구간은 `is_historical=true`로 보낸다.
- REPLAY 속도는 실시간 유입률 × `replayFactor`(기본 5) 이하다.
- 커서는 소켓에 쓴 뒤 1초마다 저장한다. 비정상 종료 뒤에는 최대 1초분이 다시 전송될 수 있다 (중복 허용).

### 7.3 지표

`buffer_bytes`, `buffer_remain_h`, `buffer_oldest_age_s`, `buffer_dropped_total`, `replay_rate`, `journal_state`

## 8. C04 명령 에이전트

### 8.1 G4 검증 (순서대로, 하나라도 실패하면 REJECTED)

| # | 검사 | 실패 코드 |
|---|---|---|
| 1 | JWS 서명과 `kid`가 `/etc/iiot/trust/`의 키와 맞는가 | `E_SIG` |
| 2 | `target`의 site, edgeNodeId, deviceId가 자기 것인가 | `E_TARGET` |
| 3 | `expiresAt`이 지나지 않았는가 (엣지 시계 기준) | `E_EXPIRED` |
| 4 | `commandId`를 처리한 적이 없는가 (24시간 보관) | `E_DUP` |
| 5 | 로컬 명령 스위치가 켜져 있는가 | `E_LOCAL_DISABLED` |
| 6 | `commandCode`와 값이 엣지 설정의 화이트리스트 범위 안인가 | `E_WHITELIST` |
| 7 | `precondition`의 현재값 조건이 맞는가 | `E_PRECONDITION` |

### 8.2 실행

1. 수신 즉시 `RECEIVED` ACK.
2. 검증 통과 후 스펙 00의 3.3 순서로 PLC에 쓴다. ACK·NAK 대기는 2초다.
3. NAK이면 `REJECTED`(`E_PLC_REJECT`, 사유 코드 포함), 무응답이면 `E_PLC_TIMEOUT`.
4. DONE을 확인하면 `EXECUTED`, 대상 태그를 다시 읽어 허용오차 안이면 `VERIFIED`, 아니면 `E_READBACK`.
5. `HB_EDGE`를 1초마다 올린다.

- 상용 SW가 쓰기를 대행하는 구성에서는 2 대신 `local/v1/cmd/write/{deviceId}`를 발행한다.
- 처리 이력은 컨테이너 볼륨의 SQLite에 24시간 보관한다.
- 한 장치에 동시에 한 명령만 실행한다. 겹치면 뒤 명령은 TTL 안에서 기다린다.

## 9. C05 헬스·섀도 에이전트

- 60초마다 `local/v1/sys`를 발행한다. 호스트 지표는 `/run/iiot/host-metrics.json`에서, 저널 지표는 C03에서, 연결 상태는 `local/v1/conn`에서 모은다.
- `shadow/desired`를 받아 허용된 항목(수집 주기, 로그 수준)만 적용하고 `shadow/reported`를 발행한다.
- 소프트웨어 버전, 신뢰 키, 화이트리스트, 로컬 스위치는 섀도로 바꾸지 않는다 (MUST).

## 10. 공통 배포 번들과 CI

| 단계 | 내용 |
|---|---|
| 빌드 | 이미지 5종을 만들고 다이제스트를 얻음 |
| 조립 | `compose.yaml`에 다이제스트를 넣고 `bundle.yaml`, 기본 설정, 신뢰 키를 묶음 |
| 검사 | R1–R11 정책 검사, 스펙 00 스키마 검사. 위반이면 중단 |
| 서명 | cosign 서명 |
| 게시 | 그룹 Harbor에 올리고 `ring-5` 태그를 옮김. 이후 링은 관찰 뒤 수동 승격 |

- 링 승격 조건과 자동 롤백은 아키텍처와 v0.2-C의 규칙을 따른다.

## 11. 독립 개발과 시험

### 11.1 개발 모드

C15 없이 `docker compose -f compose.yaml -f compose.dev.yaml up`으로 실행한다.

| 항목 | 개발 모드 | 운영 |
|---|---|---|
| 인증서·키 | 파일 (개발 CA) | TPM, C15가 발급 |
| `.env`, 커넥터 설정 | 손으로 작성한 예시 | C15가 렌더링 |
| 포트 | 디버깅용 게시 허용 | 금지 |
| 설비 | P1 시뮬레이터 | 실제 설비 |

- `compose.dev.yaml`은 번들에 넣지 않는다 (MUST).

### 11.2 시험 키트

| 도구 | 내용 |
|---|---|
| 사이트 스텁 | 브로커 1개 + STATE 발행기 + NCMD 발신. STATE를 수동으로 offline·online 전환 |
| 명령 시험 서명기 | 개발 키로 JWS 명령을 만들어 `cmd/req`로 발행. 개발 환경 전용 |
| 저널 검사기 | 세그먼트와 커서를 읽어 유실·중복·순서를 판정 |

## 12. 수용 기준

| # | 시험 | 기준 |
|---|---|---|
| S3-01 | Sparkplug TCK edge profile + 사내 확장 | 전 항목 통과 |
| S3-02 | 시뮬레이터 PLC 20대 × 태그 250개, 1초 주기 | 수집 → 브로커 도착 p95 500ms 이내, 1시간 유실 0 |
| S3-03 | 사이트 스텁 72시간 중단 (아키텍처 F01) | 복귀 후 `is_historical` 재전송, 유실 0 |
| S3-04 | STATE offline 10분 | 발행 중지, 저널 적재, online 뒤 REPLAY |
| S3-05 | REPLAY 속도 | 실시간의 5배 이하, 실시간 메시지 지연 p95 1초 이내 |
| S3-06 | 연결을 강제로 끊고 재접속 | 직전 10초분 재전송, 저널 검사기 유실 0 |
| S3-07 | seq 누락 주입 뒤 NCMD (F07) | BIRTH 재발행 |
| S3-08 | `uplink` 재기동 (F09) | 로컬 버스 큐로 유실 0 |
| S3-09 | 저널 기록 중 전원 차단 | 재기동 후 파일 정상, 유실 1초분 이하 |
| S3-10 | 저널 파티션 가득 참 | 오래된 세그먼트 삭제, `buffer_dropped_total` 증가, 서비스 지속 |
| S3-11 | PLC 끊김 10분 | DDEATH, 복귀 후 DBIRTH |
| S3-12 | 명령 수락 | RECEIVED → EXECUTED → VERIFIED |
| S3-13 | 명령 거부 10종 | 사유 코드별 REJECTED, PLC에 쓰지 않음 (G4 실패분) |
| S3-14 | 만료 명령, 같은 `commandId` 재전송 | `E_EXPIRED`, `E_DUP` |
| S3-15 | 로컬 스위치 끔 | 모든 명령 `E_LOCAL_DISABLED` |
| S3-16 | 번들 정책 검사 | 위반 0건 |
| S3-17 | 엣지 시각 오차 500ms 주입 (F06) | 헬스 지표에 반영 |
| S3-18 | LoRa 드라이버: 센서 100개, 5분 주기 | 전건 수집, 미수신 센서 conn=false |

## 13. 개발 순서

| 순서 | 내용 |
|---|---|
| 1 | 공통 계약 라이브러리, 로컬 버스, OPC UA 커넥터 (시뮬레이터와 연결) |
| 2 | C03 접속·BIRTH·DATA, 사이트 스텁 (S3-01, 02) |
| 3 | 업링크 저널과 상태 기계 (S3-03–10) |
| 4 | C05, 헬스 지표 |
| 5 | C04 명령 (S3-12–15) |
| 6 | Modbus·LoRa 드라이버, 번들 CI (S3-16, 18) |

## 부록. 변경 이력

| 버전 | 일자 | 내용 |
|---|---|---|
| 1.0 | 2026-11-30 | 최초 작성. 업링크 저널, 인증서 기반 ID, 프로파일, LoRa 드라이버를 더함 |
