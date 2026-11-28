# ③ 엣지: 업링크 에이전트 · 로컬 버스 · 수집 커넥터 개발 스펙

> L2 엣지 호스트에서 docker compose로 함께 뜨는 모듈. 메시지 형식은 [04-contracts.md](04-contracts.md)를 따른다.
> 엣지 1대 = compose 프로젝트 1개(`edge-{E}`). 시뮬레이터에서는 같은 템플릿으로 엣지 N대를 띄운다.

## 1. 엣지 내부 네트워크

| 네트워크 | 속성 | 붙는 모듈 |
|---|---|---|
| `edge-internal` | `internal: true` (외부 라우팅 없음) | C01, C02, C03, cmd-stub |
| `edge-ot` | PLC 대역만 | C01, (2차 C04), plc-sim, opc-plc |
| `edge-uplink` | 사이트 브로커로만 | **C03만** |

C02는 호스트 포트를 게시하지 않는다. C01은 `edge-uplink`에 붙지 않으므로 사이트 브로커로 갈 경로가 없다(인수 시나리오에서 검증).

## 2. C02 로컬 버스 (`edge/local-bus`)

| 항목 | 값 |
|---|---|
| 제품 | `eclipse-mosquitto:2.0.x` |
| 리스너 | 1883 TCP, `edge-internal`에서만 (TLS 없음 — 네트워크 격리로 보호) |
| 인증 | `password_file` — 모듈별 계정 `c01`, `c03`, `c04`(cmd-stub), `c05`(2차) |
| ACL | 아래 표 (`acl_file`) |
| 영속 | `persistence true`, 재기동 대비 QoS 1 메시지 보관. `max_queued_messages 10000`, 영속 세션 만료 120초 (`persistent_client_expiration 2m`) |
| 메시지 크기 | `message_size_limit 262144` |

**ACL**

| 계정 | write (발행) | read (구독) |
|---|---|---|
| `c01` | `local/v1/raw/+`, `local/v1/birth/+`, `local/v1/conn/+` | `local/v1/cmd/write/+` (B형만, MVP 미사용) |
| `c03` | `local/v1/cmd/req`, `local/v1/shadow/desired` | `local/v1/raw/+`, `local/v1/birth/+`, `local/v1/conn/+`, `local/v1/sys`, `local/v1/cmd/ack`, `local/v1/shadow/reported` |
| `c04` | `local/v1/cmd/ack`, `local/v1/cmd/write/+` | `local/v1/cmd/req` |
| `c05` | `local/v1/sys`, `local/v1/shadow/reported` | `local/v1/shadow/desired`, `local/v1/conn/+` |

`local/v1/cmd/write/+`는 `c04`만 발행할 수 있다.

## 3. C03 업링크 에이전트 (`edge/uplink`)

### 3.1 개요

사이트 브로커와 연결하는 **유일한** 엣지 모듈. 로컬 JSON ↔ Sparkplug B 변환, 디스크 버퍼링, 하향 메시지 중계를 맡는다. 명령을 검증하지 않는다.

| 항목 | 값 |
|---|---|
| 기술 | Java 21, Spring Boot 3, HiveMQ MQTT Client(로컬·업링크 2개), Eclipse Tahu, SQLite(xerial, WAL) |
| 네트워크 | `edge-internal` + `edge-uplink` |
| 포트 | 8082 `/actuator/health`, `/actuator/prometheus`, `/api/uplink/status` (edge-internal 내부) |
| 볼륨 | `/data/buffer` (디스크 버퍼), `/certs` (읽기 전용) |

### 3.2 설정

| 항목 | 출처 | 예 |
|---|---|---|
| `{G}`, `{E}` | **인증서 SAN URI** `urn:iiot:{G}:{E}` 파싱 | `HHI-D01-P03`, `WELD-EDGE-012` |
| 브로커 주소 | `.env` `IIOT_BROKER_URL` | `mqtts://mqtt.p03.local:8883` |
| 로컬 버스 | `.env` `IIOT_LOCAL_BUS_URL`, 계정 `c03` | `tcp://local-bus:1883` |
| 인증서 | `/certs/client.crt`, `/certs/client.key`, `/certs/ca.crt` | |
| 버퍼 | `UPLINK_BUFFER_MAX_GB` (기본 15), `UPLINK_REPLAY_RATE` (기본 500 msg/s) | |
| 테스트 모드 | `UPLINK_TEST_SEQ_SKIP_EVERY` (기본 0=끔) | N개마다 seq 1 건너뜀 — Rebirth 시험용 |

기동 시 검증: SAN URI가 없거나 형식이 틀리면, 또는 CN ≠ `{E}`이면 **기동 실패**. 토픽 규칙은 contracts 라이브러리에서만 가져오고 설정으로 바꿀 수 없다. 서버 인증서의 SAN이 `IIOT_BROKER_URL` 호스트명과 일치해야 한다(호스트명 검증 켬).

### 3.3 상태 머신

```
             ┌──────────────┐
  기동 ─────▶│ DISCONNECTED │◀──────────── 연결 끊김 (자동 재접속, 지수 백오프 1s→30s)
             └──────┬───────┘
                    │ CONNECT 성공 (Will=NDEATH, bdSeq)
                    ▼
             ┌──────────────┐  STATE offline 또는 STATE 없음
             │ WAIT_STATE   │─────────────────┐
             └──────┬───────┘                 │
                    │ STATE online            │
                    ▼                         │
             ┌──────────────┐                 │
             │ BIRTHING     │ NBIRTH → 알려진 장치 DBIRTH 전부
             └──────┬───────┘                 │
                    ▼                         ▼
             ┌──────────────┐  STATE offline  ┌──────────────┐
             │ ONLINE       │────────────────▶│ BUFFERING    │
             │ (버퍼 비면)   │◀── 재전송 완료 ─│ / REPLAYING  │
             └──────────────┘                 └──────────────┘
```

- **연결이 끊긴 동안(DISCONNECTED·WAIT_STATE)에도 수집 데이터는 버퍼에 쌓는다.**
- 재접속할 때마다 `bdSeq`를 1 증가시켜 Will(NDEATH)과 NBIRTH에 같은 값을 넣는다. bdSeq는 버퍼 DB에 저장해 재기동 후에도 이어간다.
- 구독(접속 직후): `spBv1.0/STATE/bridge-{G}`, `spBv1.0/{G}/NCMD/{E}`, `iiot/v1/{G}/{E}/cmd/req`, `iiot/v1/{G}/{E}/shadow/desired`(2차, 구독만).
- STATE 페이로드 `{"online":bool,"timestamp":ms}`. 이전보다 오래된 timestamp는 무시(Sparkplug 3.0 규칙).

### 3.4 상향 변환

| 로컬 입력 | 처리 | Sparkplug 출력 |
|---|---|---|
| `local/v1/birth/{D}` | 장치 메트릭 정의 저장(이름, 타입, 단위), alias 부여(장치별 1부터, 정의 변경 시 재부여) | 정의가 바뀌었거나 신규 장치면 `DBIRTH/{E}/{D}` |
| `local/v1/raw/{D}` | 알려진 장치만 처리(birth 없는 장치는 버리고 `_sys/collect_err_cnt++`). 이름 → alias, RBE(직전 발행값과 같으면 생략, 주기적 전체 발행은 안 함) | `DDATA/{E}/{D}` |
| `local/v1/conn/{D}` | `online=false`면 | `DDEATH/{E}/{D}` (재연결 시 DBIRTH) |
| `local/v1/cmd/ack` | 그대로 | `iiot/v1/{G}/{E}/cmd/ack` (QoS 1) |
| `local/v1/sys` (C05, 2차) | 값 병합 | NDATA `_sys/*` |

- 페이로드 크기 256KB를 넘으면 메트릭을 나눠 여러 DDATA로 보낸다.
- NBIRTH 메트릭: `bdSeq`, `Node Control/Rebirth`(bool, 쓰기 가능), `_sys/*` 정의.
- DBIRTH: 해당 장치의 전체 메트릭 정의 + 현재값 + engUnit 속성.
- `seq`: NBIRTH가 0, 이후 DBIRTH·DDATA·NDATA·DDEATH마다 1씩 증가(255 다음 0). Rebirth 시 다시 0부터.
- QoS: BIRTH·DATA는 QoS 0, retain false.

### 3.5 하향 중계

| 입력 | 동작 |
|---|---|
| NCMD `Node Control/Rebirth = true` | 현재 세션에서 NBIRTH + 전체 DBIRTH 재발행 (seq 리셋, bdSeq는 그대로) |
| NCMD 그 외 메트릭 | 무시 + 경고 로그 |
| `iiot/v1/{G}/{E}/cmd/req` | **검증 없이** 바이트 그대로 `local/v1/cmd/req` (QoS 1)로 발행 |

### 3.6 디스크 버퍼 · 재전송 (컨셉 ④)

- 저장소: SQLite `buffer(id INTEGER PK AUTOINCREMENT, device_id, created_ts, payload BLOB)` — 인코딩 직전의 메트릭 묶음(이름 기반)을 저장한다. alias·seq는 재전송 시점의 세션 기준으로 다시 매긴다.
- 적재 조건: 상태가 ONLINE이 아닐 때 생성된 모든 DDATA. 그리고 **REPLAYING 중 새로 들어온 데이터도 버퍼 뒤에 붙인다**(순서 보장).
- 재전송: STATE online → BIRTHING 완료 → REPLAYING. 오래된 순서대로 `UPLINK_REPLAY_RATE` 속도로 DDATA 발행, 각 메트릭에 `is_historical=true`. 발행 성공한 행만 삭제(배치 단위 100건).
- 재전송 중 STATE offline이 오면 즉시 멈추고 BUFFERING으로 돌아간다(삭제하지 않은 행은 남음).
- 용량: `UPLINK_BUFFER_MAX_GB` 초과 시 가장 오래된 행부터 삭제하고 `_sys/buffer_dropped_cnt` 증가. 90% 도달 시 경보 메트릭.
- 남은 시간: `buffer_remain_h = (최대 - 현재) / 최근 10분 평균 적재 속도`.

### 3.7 헬스 (MVP 대체, C05 대신)

60초마다 NDATA `spBv1.0/{G}/NDATA/{E}` 발행 (ONLINE일 때만, 오프라인 중엔 버퍼하지 않음):

`_sys/uptime_s`, `_sys/buffer_bytes`, `_sys/buffer_rows`, `_sys/buffer_remain_h`, `_sys/buffer_dropped_cnt`, `_sys/collect_err_cnt`, `_sys/plc_conn` (로컬 conn 집계: 연결된 장치 수 / 전체), `_sys/cert_days_left`, `_sys/uplink_state`.

### 3.8 지표 · 상태 API

`GET /api/uplink/status`: 상태 머신 상태, `{G}`, `{E}`, bdSeq, 현재 seq, 알려진 장치·메트릭 수, 버퍼 행·바이트, 마지막 STATE.
Prometheus: `uplink_state`, `uplink_published_total{type}`, `uplink_buffer_bytes`, `uplink_replay_total`, `uplink_rebirth_total`, `uplink_local_in_total`.

## 4. C01 수집 커넥터 (`edge/collector`)

### 4.1 개요

설비 프로토콜로 PLC·센서 값을 읽어 로컬 버스에 JSON으로 발행한다. 상위망과 단절되어 있다.

| 항목 | 값 |
|---|---|
| 기술 | Java 21, Spring Boot 3, digitalpetri modbus(client), Eclipse Milo(client) |
| 네트워크 | `edge-internal` + `edge-ot` |
| 드라이버 (MVP) | **Modbus TCP**(필수), **OPC UA**(필수, 구독 방식) |
| 드라이버 (2차) | Siemens S7, Mitsubishi MC — `ProtocolDriver` SPI로 추가 |
| 수용 한도 | 장치 20대, 태그 5,000개 / 엣지 |

### 4.2 드라이버 SPI

```java
public interface ProtocolDriver {
    String protocol();                                  // "modbus-tcp", "opcua"
    void connect(DeviceConfig cfg) throws Exception;
    List<TagValue> read(List<TagConfig> tags);          // 폴링형
    default void subscribe(List<TagConfig> tags, Consumer<List<TagValue>> sink) {} // 구독형(OPC UA)
    boolean isConnected();
    void close();
}
```

장치마다 전용 스레드(가상 스레드)로 폴링한다. 한 장치의 장애가 다른 장치에 영향을 주지 않는다.

### 4.3 설정 (`/config/collector.yml`)

```yaml
devices:
  - deviceId: PLC-03                 # ^[A-Z0-9-]{1,32}$
    protocol: modbus-tcp
    endpoint: tcp://plc-sim:5020
    unitId: 1
    pollMs: 1000
    tags:
      - name: weld/current           # 로컬 태그명 = Sparkplug 메트릭 이름
        address: HR40001             # HR/IR/CO/DI + 주소
        type: float32                # int16 | uint16 | int32 | float32 | bool
        byteOrder: ABCD
        scale: 0.1
        unit: A
        deadband: 0.5                # 이 값 미만 변화는 발행 생략 (선택)
  - deviceId: OPC-01
    protocol: opcua
    endpoint: opc.tcp://opc-plc:50000
    security: none                   # MVP. 2차: Basic256Sha256
    samplingMs: 1000
    tags:
      - name: line/temp
        nodeId: "ns=3;s=SlowUInt1"
        type: float64
        unit: degC
```

- 설정 로드 시 검증(ID 규칙, 중복 태그, 지원 타입). 오류면 기동 실패.
- 설정 변경은 재기동으로 반영(MVP). 반영 후 해당 장치의 birth를 다시 발행.

### 4.4 발행

| 시점 | 토픽 | 페이로드 | QoS / retain |
|---|---|---|---|
| 장치 첫 연결·설정 변경 | `local/v1/birth/{D}` | 태그 정의 목록 (04 문서 §3.2) | 1 / true |
| 폴링마다 (변경분 또는 deadband 초과) | `local/v1/raw/{D}` | `[{tag, ts, value, quality}]` | 0 / false |
| 연결 상태 변경 | `local/v1/conn/{D}` | `{online, ts, error?}` | 1 / true |

- 읽기 실패 태그는 `quality: "BAD"`로 발행하고, 장치 연결이 끊기면 conn offline 발행 후 재연결 시도(백오프 1s→30s).
- `ts`는 엣지 시각(ms). OPC UA는 서버 SourceTimestamp를 우선.
- 쓰기 기능 없음(MVP). 상용 SW 사용 시의 원격 쓰기·클라우드 연결 금지 원칙은 2차 운영 가이드에 둔다.

## 5. PLC 시뮬레이터 (`sim/plc-sim`)

| 항목 | 값 |
|---|---|
| 기술 | Java 21, digitalpetri modbus server |
| 포트 | 5020 (Modbus TCP), 8083 (제어 API) |
| 네트워크 | `edge-ot` |
| 신호 | 설정 파일로 레지스터별 파형 지정: `sine(amp, period)`, `ramp`, `random(min,max)`, `step`, `counter`, `const` |
| 제어 API | `POST /faults` — 응답 지연, 연결 끊기, 특정 레지스터 오류 응답 (장애 시나리오용) |
| 규모 | 단위 ID별 최대 5,000 레지스터 |

OPC UA는 `mcr.microsoft.com/iotedge/opc-plc` 컨테이너를 그대로 사용한다.

## 6. cmd-stub — C04 개발용 스텁 (`edge/cmd-stub`)

**운영 배포 금지.** 명령 경로 E2E 확인용.

- `local/v1/cmd/req` 구독 → JWS 검증(허브 공개키 파일, kid 일치), `exp`, 대상 `{E}`, 중복 `commandId`(메모리 10분) 확인
- 통과: `RECEIVED` → (200ms) `EXECUTED` → (200ms) `VERIFIED` (readbackValue = 요청값) 순으로 `local/v1/cmd/ack` 발행
- 실패: `REJECTED` + reasonCode(`E_SIG`, `E_TARGET`, `E_EXPIRED`, `E_DUP`)
- PLC에는 쓰지 않는다. 환경변수 `STUB_FORCE_REASON`으로 특정 거부를 강제할 수 있다.

## 7. 수용 기준 (③)

- [ ] plc-sim 값이 C01 → C02 → C03를 거쳐 DDATA로 브로커에 도착하고, 메트릭 이름·단위가 C01 설정과 일치한다.
- [ ] C03는 인증서 SAN만으로 `{G}`·`{E}`를 얻는다. `.env`에 group_id를 넣어도 무시된다. SAN 없는 인증서로는 기동하지 않는다.
- [ ] STATE online 확인 전에는 BIRTH·DATA를 발행하지 않는다.
- [ ] 브리지 정지 → 10분 대기 → 재기동 시 버퍼 데이터가 `is_historical=true`로 순서대로 재전송되고, 그 구간에 결손이 없다(plc-sim counter 신호로 검증).
- [ ] C03 재기동 후에도 버퍼와 bdSeq가 유지된다.
- [ ] NCMD Rebirth 수신 시 NBIRTH + 모든 DBIRTH를 재발행한다.
- [ ] C01 컨테이너 안에서 사이트 브로커로 접속을 시도하면 실패한다(네트워크 경로 없음).
- [ ] plc-sim 연결 끊기 장애 시 conn offline → DDEATH, 복구 시 DBIRTH가 나간다.
- [ ] OPC UA 장치(opc-plc)의 태그도 같은 경로로 수집된다.
- [ ] cmd/req는 C03에서 변경 없이 `local/v1/cmd/req`로 넘어간다(바이트 비교).
