# 스펙 01. 설비 영역 시뮬레이터 (P1)

실제 PLC와 센서 없이 엣지 런타임(C01 수집, C04 명령)을 개발·시험할 수 있게 설비 영역(L0–L1)을 소프트웨어로 대신한다.
기준 문서: `docs/specs-v2.3/iiot-implementation-spec.md`(구현 사양서 v2.4) §3·§2.2 (IF-1), `docs/specs-v2.3/iiot-platform-architecture.md`(아키텍처 v2.5) §6.5·§10.1. 이력: `docs/specs-v1.0/iiot-spec-01-equipment-simulator-v1.0.md`, 스펙 00 v1.0 §3.
개발·시험 환경 전용이다. 인증이 없고 컨테이너가 root로 돈다. 운영 망에 두지 않는다.

## 1. 구성

```
l1-equipment/spec01-equipment-simulator/
├── Dockerfile                 이미지 1개 (Vue 빌드 → Spring static → bootJar). 컨텍스트는 저장소 루트
├── settings.gradle.kts …      Gradle 빌드 (계약 라이브러리 includeBuild)
├── simulator/                 Java 21, Spring Boot 3.3.5
│   └── src/main/java/com/myiot/sim/
│       ├── SimRuntime.java    설정 읽기, 100ms 틱, PLC별 프로토콜 서버 열기·닫기(프로토콜 종류는 모름), 지표
│       ├── config/            SimConfig (sim/v1 설정, 템플릿 풀기, 범용 템플릿 생성)
│       ├── engine/            SignalEngine, VirtualPlc, Tag, Model (신호 모델 8종)
│       ├── expr/              Expr (formula 모델과 인터록 조건의 수식 평가기)
│       ├── command/           CommandProcessor (명령 영역 핸드셰이크·인터록), CmdField, CommandDriver (시험용 가상 엣지)
│       ├── fault/             Fault, FaultService (장애 10종)
│       ├── protocol/          프로토콜 서버 SPI (B16-9): ProtocolServerFactory, ProtocolServer, ProtocolContext,
│       │                      CommandAreaAccess, ProtocolFaults, ProtocolRegistry(ServiceLoader), ProtocolHost
│       │   └── demo/          예제 프로토콜 서버 demo (줄 단위 TCP 텍스트)
│       ├── opcua/             PlcOpcUaServer, PlcNamespace (Eclipse Milo 0.6.14), OpcUaProtocolFactory
│       ├── modbus/            ModbusTcpServer, WordCodec, ModbusProtocolFactory
│       ├── scenario/          ScenarioService (YAML 시간표 실행, 결과 JSON)
│       ├── mqtt/              MqttModules (일반 MQTT 장치, LoRa LNS 흉내. 기본 꺼짐)
│       └── api/               ApiController (제어 API)
│   └── src/main/resources/builtin-templates.yaml   기본 템플릿 weld-robot(12), pump(8)
│   └── src/main/resources/META-INF/services/com.myiot.sim.protocol.ProtocolServerFactory   내장 프로토콜 서버 등록 (opcua, modbus, demo)
├── ui/                        Vue 3 + TypeScript + Vite + vue-router + pinia + Element Plus (화면 5종)
├── config/
│   ├── sim.yaml               기본 설정 (PLC-03 용접 로봇, PUMP-01 펌프)
│   ├── sim-load-20x250.yaml   범용 템플릿 20대 × 250개 부하 설정
│   └── scenarios/             기본 제공 시나리오 7종
├── csv/                       csvReplay 예제 데이터
└── deploy/
    ├── compose.yaml           단독 실행 (프로젝트 iiot-sim)
    └── smoke-test.sh          올리기 → 확인 → down -v
```

## 2. 실행

저장소 루트에서. 무거운 Docker 작업은 공용 잠금을 잡는다 (`build-support/CONVENTIONS.md` §2).

```bash
# 이미지 빌드 (iiot/equipment-simulator:dev)
flock /tmp/iiot-docker.lock docker build -f l1-equipment/spec01-equipment-simulator/Dockerfile -t iiot/equipment-simulator:dev .

# 올리기
docker compose -f l1-equipment/spec01-equipment-simulator/deploy/compose.yaml up -d
# 화면: http://localhost:8090   헬스: /actuator/health   지표: /actuator/prometheus

# 내리기
docker compose -f l1-equipment/spec01-equipment-simulator/deploy/compose.yaml down -v
```

| 무엇 | 호스트에서 | 같은 Docker 네트워크(`edge-ot`)에서 |
|---|---|---|
| 화면·API | `http://localhost:8090` | `http://plc-sim:8090` |
| OPC UA (PLC-03) | `opc.tcp://localhost:4842` | `opc.tcp://plc-sim:4842` |
| Modbus TCP (PLC-03) | `localhost:1504` | `plc-sim:504` |
| OPC UA (PUMP-01) | `opc.tcp://localhost:4841` | `opc.tcp://plc-sim:4841` |
| Modbus TCP (PUMP-01) | `localhost:1503` | `plc-sim:503` |

compose 환경변수

| 변수 | 기본값 | 뜻 |
|---|---|---|
| `SIM_CONFIG` | `/etc/sim/sim.yaml` | 설정 파일. 부하는 `/etc/sim/sim-load-20x250.yaml` |
| `SIM_MEM_LIMIT` | `512m` | 컨테이너 메모리 한도. 20대 × 250개는 `768m` |
| `SIM_OPCUA_HOSTS` | `plc-sim,localhost` | OPC UA 엔드포인트 URL에 넣을 호스트 이름들 |
| `EDGE_OT_EXTERNAL` | `false` | `true`면 이미 있는 `edge-ot` 네트워크에 붙기만 한다 (엣지 스택이 먼저 만든 경우) |
| `SIM_MQTT_ENABLED`, `SIM_MQTT_BROKER_URL` | 빈 값 | 일반 MQTT 장치 모듈. 빈 값이면 설정 파일을 따른다 (기본 꺼짐) |
| `SIM_LNS_ENABLED`, `SIM_LNS_BROKER_URL` | 빈 값 | LoRa LNS 모듈. `--profile lns`로 `lns-broker`(mosquitto)를 같이 띄운다 |

이미지 환경변수 (`deploy/compose.yaml`에는 없다. 경로를 바꿀 때만 컨테이너에 직접 준다)

| 변수 | 기본값 | 뜻 |
|---|---|---|
| `SIM_SCENARIOS_DIR` | `/etc/sim/scenarios` | 시나리오 YAML 디렉터리 (§6) |
| `SIM_CSV_DIR` | `/var/sim/csv` | `csvReplay` 모델이 읽는 CSV 디렉터리 (상대 경로의 기준) |
| `SIM_RUNS_DIR` | `/tmp/sim-runs` | 시나리오 실행 결과를 쓰는 디렉터리 |

20대 × 250개 부하:

```bash
SIM_CONFIG=/etc/sim/sim-load-20x250.yaml SIM_MEM_LIMIT=768m \
  docker compose -f l1-equipment/spec01-equipment-simulator/deploy/compose.yaml up -d
```

LoRa LNS 흉내:

```bash
SIM_LNS_ENABLED=true docker compose -f l1-equipment/spec01-equipment-simulator/deploy/compose.yaml --profile lns up -d
# 엣지 lora 드라이버: brokerUrl tcp://lns-broker:1883, topicFilter application/+/device/+/event/up
```

## 3. 엣지 쪽이 맞춰야 하는 주소 규칙 (IF-1)

### OPC UA

| 항목 | 값 |
|---|---|
| 엔드포인트 | `opc.tcp://plc-sim:{port}` (경로 없음). 가상 PLC마다 포트 1개. PLC-03은 4842 |
| 보안 | SecurityPolicy `None`, MessageSecurityMode `None`, 익명 |
| 네임스페이스 | 번호는 설정의 `namespaceIndex` (기본 3). URI는 `urn:myiot:sim:plc:{deviceId}`. 2번은 자리 채움(`urn:myiot:sim:reserved:2`) |
| 태그 노드 ID | 문자열 식별자 = 태그 이름 그대로. `ns=3;s="DB10"."Weld"."Current"` (큰따옴표 포함) |
| 값 | Value, StatusCode(Good `0x00000000`, Uncertain `0x40000000`, Bad `0x80000000`), SourceTimestamp(100ms 틱 시각) |
| 타입 | Boolean, Int32, Int64, Float, Double, String (설정의 `type`은 계약 `TagType`으로 읽는다) |
| 단위 | 단위가 있는 태그는 `HasProperty` → `EngineeringUnits` (EUInformation, displayName = 단위). 속성 노드 ID는 `{태그 이름}.EngineeringUnits` |
| 탐색 | `Objects → {deviceId} → Tags → 태그들`, `Objects → {deviceId} → Cmd → 명령 영역 11개` |
| 구독 | MonitoredItem. 최소 samplingInterval 100ms (명령 영역 50ms) |
| 쓰기 | 태그에 쓰면 "값 직접 지정"(모델 일시 정지)이 된다. 명령 영역은 아래 표의 W 항목만 쓸 수 있다 (R은 `Bad_NotWritable`) |

엔드포인트 URL의 호스트 이름은 `SIM_OPCUA_HOSTS`의 이름마다 하나씩 광고한다. 클라이언트가 GetEndpoints 결과의 URL로 다시 붙는 방식이면 접속에 쓴 이름이 그 목록에 있어야 한다.

### Modbus TCP

| 항목 | 값 |
|---|---|
| 포트 | 가상 PLC마다 1개. 컨테이너 502–521, 호스트 1502–1521. PLC-03은 504 (호스트 1504) |
| unit id | 가리지 않는다 (아무 값이나 받음) |
| 기능 코드 | 03·04 읽기, 06·16 쓰기. 그 밖은 예외 01 |
| 주소 | 0 기준 holding register. 설정의 `modbus` 값 그대로 (`address`) |
| 워드 수 | Boolean 1, Int32·Float 2, Int64·Double 4. big-endian, 상위 워드 먼저. String은 Modbus에 없다 |
| 범위 | 0 … (가장 큰 주소 또는 명령 영역 끝). 태그가 없는 주소는 0으로 읽힌다. 범위 밖은 예외 02 |

PLC-03(weld-robot) 태그

| 노드 ID (ns=3) | 타입 | 단위 | HR | 워드 | 모델 | 명령 번호 |
|---|---|---|---|---|---|---|
| `"DB10"."Weld"."Current"` | Float | A | 100 | 2 | sine 180–260 | |
| `"DB10"."Weld"."Voltage"` | Float | V | 102 | 2 | randomWalk 18–30 | |
| `"DB10"."Weld"."CurrentSp"` | Float | A | 104 | 2 | constant 240 | 1201 |
| `"DB10"."Weld"."VoltageSp"` | Float | V | 106 | 2 | constant 24 | 1202 |
| `"DB10"."Weld"."Power"` | Float | kW | 108 | 2 | formula 전류×전압/1000 | |
| `"DB10"."Run"."State"` | Int32 | | 110 | 2 | step 0(5초)→1(120초)→2(10초) | |
| `"DB10"."Info"."Program"` | String | | 없음 | | constant | |
| `"DB10"."Weld"."GasFlow"` | Float | L/min | 114 | 2 | randomWalk 12–18 | |
| `"DB10"."Weld"."TipTemp"` | Float | degC | 116 | 2 | ramp 40→320 | |
| `"DB10"."Prod"."PartCount"` | Int32 | | 118 | 2 | counter | |
| `"DB10"."Run"."ArcOn"` | Boolean | | 120 | 1 | formula State == 1 | |
| `"DB10"."Energy"."Total"` | Double | kWh | 124 | 4 | counter | |

PUMP-01(pump)은 `"DB30"."Pump"."…"` 8개(HR 200–217, 명령 2101 → `SpeedSp`), 범용은 `"GEN"."Tag0001"`…(HR 0부터 2워드씩, 명령 1201 → `Tag0001`)이다. 전체는 `GET /api/plcs/{deviceId}/tags`와 `GET /api/templates`로 본다.

### 명령 영역 (스펙 00 §3.3)

오프셋·이름은 계약 라이브러리 `CommandArea`를 그대로 쓴다. OPC UA 노드 ID는 `CommandArea.node(base, 이름)`이다.

| 오프셋 | 이름 | 엣지 | OPC UA 타입 | OPC UA 노드 (PLC-03, ns=3) | Modbus (PLC-03) |
|---|---|---|---|---|---|
| +0 | `HB_EDGE` | W | UInt16 | `"DB20"."Cmd"."HB_EDGE"` | HR 2000 |
| +1 | `HB_PLC` | R | UInt16 | `"DB20"."Cmd"."HB_PLC"` | HR 2001 |
| +2 | `CMD_SEQ` | W | UInt16 | `"DB20"."Cmd"."CMD_SEQ"` | HR 2002 |
| +3 | `CMD_CODE` | W | UInt16 | `"DB20"."Cmd"."CMD_CODE"` | HR 2003 |
| +4–5 | `CMD_VALUE` | W | Float | `"DB20"."Cmd"."CMD_VALUE"` | HR 2004–2005 |
| +6 | `CMD_REQ` | W | Boolean | `"DB20"."Cmd"."CMD_REQ"` | HR 2006 (0/1) |
| +7 | `CMD_ACK` | R | Boolean | `"DB20"."Cmd"."CMD_ACK"` | HR 2007 |
| +8 | `CMD_NAK` | R | Boolean | `"DB20"."Cmd"."CMD_NAK"` | HR 2008 |
| +9 | `CMD_REASON` | R | UInt16 | `"DB20"."Cmd"."CMD_REASON"` | HR 2009 |
| +10 | `CMD_DONE` | R | Boolean | `"DB20"."Cmd"."CMD_DONE"` | HR 2010 |
| +11–12 | `CMD_RESULT` | R | Float | `"DB20"."Cmd"."CMD_RESULT"` | HR 2011–2012 |

엣지 설정 번들의 `command.base`는 OPC UA면 `"DB20"."Cmd"`, Modbus면 `"2000"`이다 (PUMP-01은 `"DB40"."Cmd"` / `"2000"`).

동작

- `CMD_REQ`가 0→1이 되는 순간의 SEQ·CODE·VALUE로 판정한다. 수락이면 `ackDelayMs`(기본 150ms) 뒤 ACK=1, `doneDelayMs`(기본 600ms) 뒤 값 적용·RESULT·DONE=1. 거부면 150ms 뒤 NAK=1, REASON.
- `CMD_REQ`를 0으로 쓰면 ACK·NAK·DONE이 0이 된다. REASON·RESULT는 다음 요청까지 남는다.
- 판정 순서: ① `HB_EDGE` 값이 5초 넘게 바뀌지 않음(한 번도 안 씀 포함) → 9 ② `cmdReject` 장애 → 지정 사유 ③ `writableByCommand`에 없는 CODE → 5 ④ 인터록 규칙을 위에서부터 (PLC-03: `State != 1` → 3, 1201 값이 80–320 밖 → 4, 1202 값이 10–40 밖 → 4).
- 같은 `CMD_SEQ`가 직전에 끝난 명령과 같으면 다시 실행하지 않고 직전 결과(ACK+DONE+직전 RESULT, 또는 NAK+직전 REASON)를 돌려준다. 직전 명령이 NAK였어도 같다.
- `HB_PLC`는 1초마다 1씩 는다 (65535 다음은 0).
- Modbus로는 R 항목에 써도 조용히 무시한다 (연속 블록 쓰기를 깨지 않으려고). 여러 항목을 FC16 한 번에 써도 되고, REQ는 오프셋 순서상 마지막에 처리된다.
- 수락된 명령은 대상 태그의 모델을 그 값의 `constant`로 바꾼다.

## 4. 설정 파일 (`sim/v1`)

`config/sim.yaml` 참고. 스펙 01 §4.1 형식에 아래를 더했다.

| 키 | 뜻 |
|---|---|
| `plcs[].tagCount` | `template: generic`일 때 태그 수 (1–1000, 기본 100) |
| `plcs[].protocol` | 이 PLC를 낼 프로토콜 서버 이름 하나 또는 목록 (`demo`, `[opcua, modbus, demo]`, `'opcua, demo'`). **없으면 `[opcua, modbus]`** (지금까지와 같음). §11 |
| `plcs[].params.{프로토콜}` | 프로토콜별 값. `port`는 공통 키. opcua·modbus 포트는 기존 `opcua.port`·`modbus.port`를 쓴다 |
| `plcs[].command.interlocks`, `.timing` | PLC별 인터록·타이밍. 없으면 템플릿의 것 |
| `templates.{이름}.interlocks[]` | `{ when, nak, code? }`. `code`가 있으면 그 명령 번호에만 적용 |
| `templates.{이름}.timing` | `{ ackDelayMs, doneDelayMs }` |
| `mqttDevices`, `lns` | 선택 모듈 (§7) |

- 포트를 적지 않은 PLC는 OPC UA 4840, Modbus 502부터 빈 번호를 차례로 받는다. `namespaceIndex` 기본은 3.
- 기본 템플릿 `weld-robot`(12개), `pump`(8개), `generic`은 이미지 안에 있다. 설정 파일의 `templates`에 같은 이름을 적으면 그것이 우선한다.
- 신호 모델: `constant`, `sine`, `ramp`, `randomWalk`, `step`, `counter`, `csvReplay`, `formula`. `randomWalk`의 `step`은 1초당 변화 폭 기준이고, `csvReplay`는 한 줄을 1초(`intervalSec`)로 보고 `speed`배로 재생하며 끝나면 처음부터 돈다.
- 수식(`formula.expr`, `interlocks[].when`): 사칙연산, 비교, `&&` `||` `!`, 괄호, `tag("이름")`(작은따옴표도 됨), `cmd.value` `cmd.code` `cmd.seq`, `min max abs sqrt pow floor ceil round sin cos if`.
- 결정성: 값은 seed, 태그 이름, 틱 번호로만 정해진다. 벽시계는 SourceTimestamp에만 쓴다. 모델을 바꾸면 그 태그의 난수열과 시간이 처음부터 다시 시작한다.

## 5. 제어 API

스펙 01 §8의 경로에 화면과 시험에 필요한 것을 더했다. 태그 이름은 URL 인코딩한다 (`"` → `%22`).

| 메서드 | 경로 | 내용 |
|---|---|---|
| GET | `/api/plcs` | 가상 PLC 목록, 엔드포인트, 접속 클라이언트 수, 진행 중인 장애 |
| GET | `/api/plcs/{deviceId}/tags` | 태그의 현재값, 품질, 모델, 노드 ID, Modbus 주소 |
| GET | `/api/plcs/{deviceId}/tags/{name}` | 태그 1개 (추가) |
| GET | `/api/plcs/{deviceId}/tags/{name}/trend` | 60초 추세, 1초 간격 (추가) |
| PUT | `/api/plcs/{deviceId}/tags/{name}/model` | 모델 변경. 본문은 모델 (`{"kind":"sine","min":200,"max":250,"periodSec":20}`) |
| PUT | `/api/plcs/{deviceId}/tags/{name}/value` | 값 직접 지정. 본문 `{"value": 1}` |
| DELETE | `/api/plcs/{deviceId}/tags/{name}/value` | 값 지정 해제 (추가) |
| GET | `/api/plcs/{deviceId}/command` | 명령 영역 현재 값과 주소 (추가) |
| POST | `/api/plcs/{deviceId}/command/test` | 시뮬레이터가 엣지 역할로 핸드셰이크 1회. 본문 `{"code":1201,"value":250}` (추가) |
| GET | `/api/commands?plc=&limit=` | 명령 처리 이력 |
| GET | `/api/faults` | 진행 중인 장애 (추가) |
| POST | `/api/faults` | 장애 시작. `{"kind":"disconnect","plc":"PLC-03","durationSec":600}` |
| DELETE | `/api/faults/{id}` | 장애 해제 |
| GET | `/api/scenarios` | 시나리오 목록 (추가) |
| POST | `/api/scenarios/{name}/run?speed=1` | 시나리오 실행. `speed`는 단계 시각과 장애 지속 시간을 나누는 배수 |
| GET | `/api/scenarios/runs`, `/api/scenarios/runs/{id}` | 실행 결과 JSON |
| DELETE | `/api/scenarios/runs/{id}` | 실행 중단 (추가) |
| GET | `/api/info`, `/api/templates` | 규모·틱 지터·모듈 상태, 템플릿 원문 (추가) |
| GET | `/actuator/health`, `/actuator/prometheus` | 헬스, 지표 |

장애 요청 본문: `kind`(필수), `plc`(필수, `*`는 전체), `durationSec`(없거나 0이면 해제할 때까지)와 종류별 값.

| kind | 추가 값 | 효과 |
|---|---|---|
| `disconnect` | | 그 PLC의 프로토콜 서버를 모두 닫는다 (접속 거부, 기존 접속 끊김). 끝나면 팩토리로 새로 만들어 연다 |
| `quality` | `tag` 또는 `tags`, `quality`(BAD 기본, UNCERTAIN) | StatusCode 변경 |
| `freeze` | `tag` 또는 `tags` | 값과 SourceTimestamp가 멈춘다 |
| `clockSkew` | `skewMs`(기본 5000) | SourceTimestamp에 오차 |
| `slow` | `delayMs`(기본 1000) | Modbus·demo 응답과 OPC UA Read·Write 응답 지연 (프로토콜 서버는 `ProtocolFaults`로 받는다) |
| `burst` | `tag` 또는 `tags` | 100ms마다 값이 반드시 바뀐다 |
| `cmdTimeout` | | 명령에 ACK·NAK를 보내지 않는다 |
| `cmdReject` | `reason`(기본 3) | 지정 사유로 NAK |
| `readbackDrift` | `drift`(기본 5) | `CMD_RESULT` = 적용 값 + drift |
| `noResponse` | | 접속은 두고 요청에 응답하지 않는다 (모든 프로토콜 서버, B16-9). Modbus·demo는 응답을 버리고, OPC UA는 Read·Write를 풀릴 때까지(최대 2분) 붙잡는다 |

지표: `sim_plcs`, `sim_tags`, `sim_clients{plc,protocol}`, `sim_tick_jitter_ms`(p50·p95·p99), `sim_tick_jitter_p95_ms`(최근 60초), `sim_faults_active`, `sim_commands_total{plc,verdict}`.

## 6. 시나리오

`config/scenarios/*.yaml` (컨테이너 `/etc/sim/scenarios`). 실행할 때마다 파일을 다시 읽는다.

| name | 제목 | 길이 |
|---|---|---|
| `normal-operation` | 정상 운전 | 7초 |
| `plc-outage-10min` | PLC 끊김 10분 | 705초 (`speed=60`이면 약 12초) |
| `quality-degrade` | 품질 저하 | 11초 |
| `command-accept` | 명령 수락 (+ 같은 SEQ 재전송) | 5초 |
| `command-reject` | 명령 거부 (사유 3·4·5·9, cmdReject) | 14초 |
| `command-no-response` | 명령 무응답, 재읽기 불일치 | 8초 |
| `bulk-tag-load` | 대량 태그 부하 (전 태그 burst) | 22초 |

단계는 `at`(예 `60s`, `10m`, `500ms`)과 `do` 또는 `expect` 하나다.

- `do`: `model {plc, tag, kind, …}`, `value {plc, tag, value}`, `release {plc, tag}`, `fault {…}`, `clearFaults {plc?}`, `command {plc, code, value, seq?, heartbeat?}` (`seq: repeat`은 직전 명령과 같은 SEQ).
- `expect`: `{plc, connected}`, `{plc, minClients}`, `{plc, tag, quality?, equals?, min?, max?, changing?}`, `{command: {outcome, reason?, result?, resultNot?, executed?, withinMs?}}`, `{engine: {jitterP95MaxMs?, minTags?, minPlcs?}}`. `within`(기본 3초) 안에 맞으면 성공이다.
- `expect.connected`는 "시뮬레이터가 접속을 받는 상태인가"다. 클라이언트가 실제로 다시 붙었는지는 `minClients`로 본다.
- 끝나면 시나리오가 건 장애와 값 직접 지정을 푼다. 결과는 API로 내주고 컨테이너의 `/tmp/sim-runs/{id}-{name}.json`에도 쓴다.

## 7. 선택 모듈 (기본 꺼짐)

| 모듈 | 동작 |
|---|---|
| 일반 MQTT 장치 (`mqttDevices`) | 지정 브로커의 `topic`에 `{"deviceId","ts",필드…}` JSON을 `intervalSec`마다 발행 |
| LoRa LNS (`lns`) | `application/{appId}/device/{devEUI}/event/up`에 ChirpStack v4 형식 uplink 발행. `object`(디코딩 값 + `battery`), `time`(수신 시각), `rxInfo[].rssi`·`snr`, `deviceInfo.devEui`, `fCnt`. 센서 수 `sensors`, 주기 `intervalMin`. devEUI는 `devEuiPrefix` + 4자리 16진 순번 (기본 소문자, `devEuiUpperCase: true`로 대문자) |

## 8. 시험

```bash
# 단위·통합 테스트 (Docker 안에서 Gradle). 끝에 스위트별 건수를 출력한다
flock /tmp/iiot-docker.lock docker build --progress=plain -f l1-equipment/spec01-equipment-simulator/Dockerfile --target test .

# 단독 스택 확인: 올리기 → 헬스·API·Modbus·명령 핸드셰이크·시나리오 7종 → down -v
flock /tmp/iiot-docker.lock bash l1-equipment/spec01-equipment-simulator/deploy/smoke-test.sh
```

| 테스트 | 내용 |
|---|---|
| `SignalEngineTest` | 같은 seed 같은 값 열(S1-04), 모델 8종, 수식, 값 지정·모델 변경, 20×250 규모, 기본 설정·시나리오 7종 읽기 |
| `CommandProcessorTest` | 수락 흐름과 타이밍(S1-05), 사유 3·4·5·9, 무응답·cmdReject·재읽기 불일치(S1-06), 같은 SEQ(S1-07), Modbus 오프셋, 태그 장애 |
| `ModbusServerTest` | REAL 2워드 코덱, j2mod 클라이언트로 읽기·쓰기·명령 핸드셰이크·예외 응답(S1-09) |
| `ProtocolServerSpiTest` | ServiceLoader 발견, 설정 `protocol` 선택·포트 배정·오류, 기존 `sim.yaml` 기본값 유지, demo 서버로 태그 읽기·쓰기와 명령 영역 핸드셰이크(ACK·DONE, 인터록 NAK 3, R 필드 쓰기 거부), disconnect·slow·noResponse가 demo·Modbus에 전달, `SimRuntime`이 설정만으로 demo를 열고 `/api/faults` 경로로 닫았다 여는지 (S1-11) |
| `OpcUaServerTest` | Milo 클라이언트로 접속·탐색·구독(S1-01), 네임스페이스·노드 ID·타입·품질·단위(S1-02), 명령 노드, Modbus와 값 일치(S1-09), 서버 내렸다 올린 뒤 재접속 |

## 9. 수용 기준

확인 일자 2026-11-30, 개발 PC(WSL2, Docker 28.5). "단위"는 `--target test`(37건 모두 통과. 2026-11-30 확인 때는 30건이었고 B16-9 프로토콜 서버 SPI 시험 7건이 2026-12-31에 더해졌다), "스택"은 `deploy/smoke-test.sh`와 부하 설정 기동 확인이다.

| # | 시험 | 구현 | 확인 | 확인한 내용 |
|---|---|---|---|---|
| S1-01 | 표준 OPC UA 클라이언트로 접속, 탐색, 구독 | 함 | 단위 | Milo 클라이언트로 접속·탐색(Tags 12, Cmd 11)·구독 값 수신. 스택에서는 HEL→ACK만 봄. UaExpert 같은 다른 제품 클라이언트로는 보지 않음 |
| S1-02 | 스펙 00 IF-1 주소·타입 검사 | 함 | 단위 | `ns=3;s="DB10"."Weld"."Current"` 읽기, Float·Int32·Boolean·Double·String·UInt16 타입, StatusCode 상위 2비트 → `Quality`, SourceTimestamp, EngineeringUnits. Int16(INT)은 Int32로 낸다 |
| S1-03 | 20대 × 250개, 1초 주기, 지터 p95 100ms, 1시간 | 함 | 일부 | 부하 설정으로 기동(5,000개, 기동 5.7초), 약 80초 동안 틱 지터 p95 0.28ms·최대 0.75ms, 전 태그 burst 20초 통과, 메모리 376MiB/768MiB. **1시간 유지는 하지 않음.** 구독 클라이언트를 붙인 상태의 지터도 재지 않음 |
| S1-04 | 같은 seed로 두 번 실행 | 함 | 단위 | 70개 태그 × 600틱 값 열이 같고, seed가 다르면 다름 |
| S1-05 | 명령 수락 흐름 1초 이내 | 함 | 단위·스택 | 스택에서 Modbus로 ACK +152ms, DONE +610ms, RESULT 일치, REQ=0 뒤 ACK·DONE 0. 단위에서 OPC UA 노드로도 같은 흐름 |
| S1-06 | 거부·무응답·재읽기 불일치 | 함 | 단위·스택 | NAK 사유 3·4·5·9, cmdTimeout 무응답, readbackDrift RESULT 205(목표 200). 시나리오 `command-reject`, `command-no-response` 통과 |
| S1-07 | 같은 `CMD_SEQ` 재전송 | 함 | 단위·스택 | 다시 실행하지 않고 직전 RESULT 반환. 시나리오 `command-accept` 통과 |
| S1-08 | `disconnect` 10분 후 복귀 | 함 | 일부 | 시나리오를 60배속(끊김 10초)으로 통과. 끊긴 동안 호스트에서 접속이 끊기고 복귀 뒤 Modbus 읽기·OPC UA HEL 성공. 단위에서 Milo 클라이언트 재접속과 값 갱신 재개. **실시간 10분과 엣지 수집기의 자동 재연결(DDEATH/DBIRTH)은 보지 않음** |
| S1-09 | Modbus REAL 읽기 = OPC UA 값 | 함 | 단위·스택 | 단위: j2mod로 읽은 REAL = Milo로 읽은 값. 스택: HR100–101 `0x4369 0x826F` = REST 233.5095 |
| S1-10 | 시나리오 7종 | 함 | 스택 | 7종 모두 PASSED (54단계 전부 성공). `plc-outage-10min`은 60배속 |
| S1-11 | `demo` 프로토콜 서버 플러그인 추가 (B16-9) | 함 | 단위·스택 | 2026-12-31. 단위 37건 통과. 이미지(`:b16` 태그)로 기본 설정에서 시나리오 7종 PASSED, `protocol: [opcua, modbus, demo]` 설정에서 demo TCP로 GET·명령 수락(DONE 624ms)·noResponse·disconnect 복귀. 이미지 밖에서 컴파일한 플러그인 jar(`ext-demo`)를 `/opt/sim/plugins`에 넣어 이미지 재빌드 없이 기동·읽기 확인 |

## 10. 스펙과 다르거나 하지 않은 것

- (B16-9) `ProtocolServer`에 스펙의 `start`·`close` 말고 기본 구현 메서드 `isRunning`·`clients`·`endpoint`를 더했다 (화면·지표·시나리오 `minClients`용). 구현하지 않아도 된다.
- (B16-9) `noResponse` 장애 종류를 새로 더했다. 스펙의 "무응답"을 프로토콜 계층에서 낸다 (명령 무응답 `cmdTimeout`과는 다르다). OPC UA 구독 알림은 막지 않는다.
- (B16-9) `/api/plcs`의 `opcua`·`modbus` 키는 그 프로토콜을 끈 PLC에도 화면 호환을 위해 남기고 `enabled: false`로 표시한다. 전체 목록은 새 키 `protocols[]`.

- **Modbus 서버를 직접 구현했다.** 스펙은 오픈소스 서버 라이브러리를 쓰라고 했지만, 접속 수 집계·접속 끊기·응답 지연·명령 영역 쓰기 처리를 한곳에서 다루려고 MBAP 처리(FC 03·04·06·16)를 `ModbusTcpServer`에 작게 구현했다. 검증은 j2mod 클라이언트로 한다. coil·discrete input은 없다.
- **LNS "내장 브로커"가 없다.** LNS 모듈은 발행만 하고, 브로커는 compose의 `lns` 프로파일(mosquitto)이 대신한다. 두 MQTT 모듈은 코드와 설정만 있고 **실제 브로커에 붙여 실행해 보지 않았다.**
- **화면은 빌드되고 `/`가 200으로 내려오는 것까지만 확인했다.** 브라우저에서 화면 5종을 눌러 보지 않았다.
- OPC UA 보안은 None·익명뿐이다 (Basic256Sha256 + 사용자 인증은 통합 시험 단계 몫).
- OPC UA의 `slow` 장애는 Read·Write 서비스에만 걸린다. 구독 알림은 늦추지 않는다.
- `disconnect`는 서버를 내렸다가 새로 만든다. 복귀 뒤 세션·구독은 클라이언트가 다시 만들어야 한다.
- 같은 `CMD_SEQ`는 직전 명령이 NAK였어도 직전 결과를 돌려준다 (스펙 문구 그대로). 엣지가 같은 commandId로 재시도하면 계속 NAK가 된다.
- EngineeringUnits는 단위 문자열만 담는다 (UNECE 코드 없음, EURange 없음).
- REST로 바꾼 모델·값은 저장하지 않는다. 재시작하면 설정 파일 상태로 돌아간다.
- 가상 PLC를 컨테이너로 나눠 IP를 따로 주는 구성(스펙 §3 선택 사항)은 만들지 않았다.
- compose의 healthcheck는 스펙 예시의 wget 대신 규약대로 curl이다. Modbus 호스트 포트는 규약대로 1502–1521이다.

계약 라이브러리에 올릴 후보

- 명령 영역 항목의 이름·타입·방향 목록 (`command/CmdField`). 지금 `CommandArea`에는 오프셋만 있다.
- Modbus 워드 코덱과 타입별 워드 수 (`modbus/WordCodec`).
- OPC UA 품질의 반대 방향 대응 (`Quality` → StatusCode `0x00000000`/`0x40000000`/`0x80000000`).
- 인터록·NAK 사유 설명 문구, 시험용 가상 엣지 핸드셰이크 (`command/CommandDriver`).

## 11. 새 프로토콜 서버 넣기 (B16-9)

시뮬레이터는 가상 PLC를 프로토콜 서버 SPI(`com.myiot.sim.protocol`)로 노출한다. OPC UA·Modbus도 이 SPI 구현이다. `SimRuntime`은 프로토콜 이름을 모르므로 새 프로토콜을 넣을 때 고치지 않는다.

### 인터페이스

```java
public interface ProtocolServerFactory {
    String name();                              // 설정의 protocol 이름 (소문자 영숫자, '-')
    ProtocolServer create(ProtocolContext ctx); // PLC 1대마다 한 번. 아직 열지 않는다
    default int defaultPort() { return 0; }     // params.<name>.port 가 없을 때 시작 번호 (0 = 임의)
}

public interface ProtocolServer extends AutoCloseable {
    void start() throws Exception;              // 리스너 열기
    void close();                               // 리스너와 접속 모두 닫기. 닫은 객체는 다시 쓰지 않는다
    default boolean isRunning() { return true; }
    default int clients() { return 0; }         // 지표 sim_clients{plc,protocol}, 화면
    default String endpoint() { return null; }  // 화면·로그
}
```

`ProtocolContext`가 주는 것

| 메서드 | 내용 |
|---|---|
| `plc()` / `plcs()` | 노출할 가상 PLC / 전체 목록. 태그는 `plc().tagNames()`, `tagDefs()`(이름·타입·단위·Modbus 주소), `read(name)`(값·품질·SourceTimestamp), `setManual(name, value, now)`(값 직접 지정, 모델 일시 정지). 워드 기반 프로토콜은 `readHolding`·`writeHolding`(명령 영역 포함 HR 이미지) |
| `commandArea()` | 명령 영역 어댑터 `CommandAreaAccess`: `fields()`, `read("CMD_DONE")`, `write("CMD_REQ", 1)`, `writable(name)`, `words()`. R 필드 쓰기는 `NotWritable` |
| `port()`, `params()`, `param(key, def)` | 배정된 포트(0이면 임의), 설정 `params.<name>` |
| `advertisedHosts()` | 엔드포인트에 넣을 호스트 이름 (`SIM_OPCUA_HOSTS`) |
| `faults()` | `ProtocolFaults`: `delayMs()`, `noResponse()`, `disconnected()`, `delayResponse()`, `dropResponse()` |

### 등록

1. `ProtocolServerFactory` 구현 클래스를 만든다 (예: `protocol/demo/DemoProtocolFactory`).
2. `META-INF/services/com.myiot.sim.protocol.ProtocolServerFactory`에 클래스 이름을 한 줄 적는다.
   - 시뮬레이터 소스 안: `simulator/src/main/resources/META-INF/services/…` 에 줄을 더하고 이미지를 다시 빌드한다.
   - 이미지 밖 플러그인: 시뮬레이터 클래스(`app.jar`의 `BOOT-INF/classes`)를 컴파일 클래스패스로 jar를 만들고 컨테이너의 `/opt/sim/plugins`에 넣는다 (`LOADER_PATH=/opt/sim/plugins`, Spring Boot `PropertiesLauncher`). 이미지를 다시 빌드하지 않는다.

```bash
docker run ... -v $PWD/plugins:/opt/sim/plugins:ro -v $PWD/sim.yaml:/etc/sim/sim.yaml:ro iiot/equipment-simulator:dev
# 기동 로그: "프로토콜 서버: [ext-demo, opcua, modbus, demo]", GET /api/info 의 protocolServers
```

### 설정

```yaml
plcs:
  - deviceId: PLC-03
    template: weld-robot
    protocol: [opcua, modbus, demo]     # 없으면 [opcua, modbus]
    opcua:  { port: 4842 }
    modbus: { port: 504 }
    params:
      demo: { port: 7000 }              # 없으면 팩토리 defaultPort()부터 빈 번호
```

이름이 없는 프로토콜, 같은 PLC의 중복 이름, 다른 서버와 겹치는 `params.*.port`는 기동 오류다. compose는 4840–4859·502–521만 내보내므로 새 포트는 compose의 `ports`에 더한다.

### 명령 영역 어댑터

프로토콜 서버는 명령 영역 필드를 **읽고 쓰기만** 한다. `CMD_REQ` 0→1 판정, ACK·NAK·DONE 타이밍, 인터록, 같은 `CMD_SEQ` 처리, `HB_PLC` 증가는 공통 `command/CommandProcessor`가 한다. 그래서 어느 프로토콜로 써도 결과가 같다 (§3 명령 영역 표). 필드는 이름(`CommandAreaAccess.write("CMD_VALUE", 250)`)이나 워드(`plc().writeHolding(base+오프셋, …)`)로 다룰 수 있다. 엣지 R 필드에 쓰려 하면 이름 방식은 `NotWritable`을, 워드 방식은 조용히 무시한다 (Modbus 블록 쓰기 호환).

### 장애

공통 `/api/faults`가 프로토콜 서버에 전달된다.

| 장애 | 서버가 할 일 |
|---|---|
| `disconnect` | 없음. `ProtocolHost`가 `close()`하고, 끝나면 팩토리 `create()` → `start()`로 새로 연다 |
| `slow` | 응답 전에 `ctx.faults().delayResponse()` |
| `noResponse` | 요청마다 `if (ctx.faults().dropResponse()) continue;` (지연을 적용한 뒤 응답을 버린다) |
| `quality`·`freeze`·`clockSkew`·`burst` | 없음. `plc().read()` 결과에 이미 들어 있다 |
| `cmdTimeout`·`cmdReject`·`readbackDrift` | 없음. 명령 영역 값에 이미 들어 있다 |

### 예제 `demo`

`protocol/demo/DemoTextServer` — 한 줄 요청, 한 줄 응답 (UTF-8).

```
PING → PONG             TAGS → OK 이름\t…        FIELDS → OK HB_EDGE\t…
GET "DB10"."Weld"."Current" → OK 233.5 GOOD 1798699050834
GET CMD_DONE                → OK true
SET "DB10"."Run"."State" 1  → OK              (태그: 값 직접 지정)
SET CMD_REQ 1               → OK              (명령 영역 W 필드)
SET CMD_ACK 1               → ERR 읽기 전용: CMD_ACK
QUIT → BYE
```

기본 포트는 **7000**이다 (`DemoProtocolFactory.defaultPort()`, PLC마다 빈 번호를 차례로. `params.demo.port`로 바꾼다). `deploy/compose.yaml`과 통합 환경은 이 포트를 호스트에 게시하지 않으므로 `edge-ot` 네트워크 안(`plc-sim:7000`)에서 붙는다. 호스트에서 보려면 compose에 `ports: ["7000:7000"]`을 더한다.

```bash
# edge-ot 네트워크의 다른 컨테이너에서 (또는 포트를 게시했다면 localhost:7000)
printf 'GET "DB10"."Weld"."Current"\n' | nc -q1 plc-sim 7000
```

### 시험

- 단위: `ProtocolServerSpiTest`를 본떠 `ProtocolRegistry.discover()`에 이름이 있는지, `ProtocolHost`로 열어 실제 소켓으로 읽기·명령 영역·장애를 확인한다. 포트는 `params.<name>.port: 0`(임의)으로 둔다.
- 스택: 기존 시나리오 7종이 그대로 통과해야 한다 (§6, `deploy/smoke-test.sh`). 시나리오의 `connected`·`minClients`는 모든 프로토콜 서버를 합쳐 본다.
