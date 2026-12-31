# 스펙 01. 설비 영역 시뮬레이터 v1.0

> **이력 문서 (현재 기준 아님).** 스펙 01 v1.0 (1차 개발 기준). 내용은 현재 문서에 흡수됐고 어긋나면 현재 문서가 맞다. 현재 기준은 [아키텍처 v2.5](../specs-v2.3/iiot-platform-architecture.md)와 [구현 사양서 v2.4](../specs-v2.3/iiot-implementation-spec.md)(계약 2.0)이다.

| 항목 | 내용 |
|---|---|
| 버전 | 1.0 |
| 일자 | 2026-11-30 |
| 파트 | P1 |
| 상위 문서 | `iiot-architecture-v1.0.md`, `iiot-spec-00-interface-contract-v1.0.md` (IF-1) |
| 맞물리는 파트 | P3 엣지 런타임 (C01 수집, C04 명령) |

## 1. 목적과 범위

- 실제 PLC와 센서 없이 엣지 런타임을 개발하고 시험할 수 있게, 설비 영역(L0–L1)을 소프트웨어로 대신한다.
- 장애 시험과 성능 시험에서 설비 쪽 조건(끊김, 품질 저하, 대량 태그)을 재현한다.

| 포함 | 제외 |
|---|---|
| 가상 PLC (OPC UA 서버, Modbus TCP 서버) | 실제 PLC 로직의 정밀 모사 |
| 신호 생성 모델과 CSV 재생 | S7·MC 전용 프로토콜 (2차 검토) |
| 명령 영역 핸드셰이크와 인터록 흉내 | 안전 PLC, E-stop 회로 |
| 장애 주입, 시나리오 실행 | 엣지·사이트·허브 기능 |
| 일반 MQTT 장치와 LoRa LNS 흉내 (선택 모듈) | |
| 조작 화면과 REST API | |

## 2. 구성

```mermaid
%%{init: {"theme": "neutral"}}%%
flowchart LR
  UI["조작 화면 (Vue)"] --> API["제어 API (Spring Boot)"]
  API --> ENG["신호 엔진"]
  API --> SCN["시나리오 실행기"]
  ENG --> OPC["OPC UA 서버 (가상 PLC별 포트)"]
  ENG --> MOD["Modbus TCP 서버 (가상 PLC별 포트)"]
  ENG --> CMD["명령 영역 · 인터록"]
  ENG --> MQ["MQTT 장치 · LNS 흉내 (선택)"]
  C01["엣지 C01 수집"] --> OPC
  C01 --> MOD
  C04["엣지 C04 명령"] --> CMD
```

| 모듈 | 하는 일 |
|---|---|
| 신호 엔진 | 태그별 모델로 값을 만들고 100ms 단위로 갱신 |
| OPC UA 서버 | 가상 PLC마다 엔드포인트 1개. 구독·읽기·쓰기 지원 |
| Modbus TCP 서버 | 같은 태그를 holding register로 노출 |
| 명령 영역 | 스펙 00의 3.3 맵을 그대로 구현. 인터록 규칙으로 ACK 또는 NAK |
| 시나리오 실행기 | 시간표에 따라 모델 변경과 장애 주입을 실행 |
| MQTT 장치 흉내 | 일반 MQTT JSON 발행기, LoRa LNS 형식 uplink 발행기 |
| 제어 API와 화면 | 상태 조회, 수동 조작, 시나리오 실행, 명령 로그 |

## 3. 기술 기준

| 항목 | 선택 | 비고 |
|---|---|---|
| 언어·프레임워크 | Java 21, Spring Boot 3 | 사내 표준 스택 |
| OPC UA | Eclipse Milo (서버 SDK) | 오픈소스 |
| Modbus | 오픈소스 Modbus TCP 서버 라이브러리 | 선정은 구현 시 |
| 화면 | Vue 3 | |
| 설정 | YAML 파일 + REST로 실행 중 변경 | |
| 배포 | 컨테이너 이미지 1개, Docker Compose | 개발 PC(WSL2)와 시험실 서버 |
| 시각 | 호스트 시계. 장애 주입으로 오차를 줄 수 있음 | |

- 가상 PLC는 한 프로세스 안에서 포트로 구분한다 (OPC UA 4840부터, Modbus 502부터 +1).
- 실제 망 구성을 흉내 내야 하는 시험은 가상 PLC를 컨테이너로 나눠 IP를 따로 준다 (선택).

## 4. 설비 모델

### 4.1 설정 파일

```yaml
apiVersion: sim/v1
seed: 20261130                # 같은 seed면 같은 값이 나온다
plcs:
  - deviceId: PLC-03
    template: weld-robot
    opcua:  { port: 4842, namespaceIndex: 3 }
    modbus: { port: 504 }
    command: { base: '"DB20"."Cmd"', modbusBase: 2000 }
templates:
  weld-robot:
    tags:
      - { name: '"DB10"."Weld"."Current"',   type: Float, unit: A, modbus: 100,
          model: { kind: sine, min: 180, max: 260, periodSec: 30, noise: 1.5 } }
      - { name: '"DB10"."Weld"."Voltage"',   type: Float, unit: V, modbus: 102,
          model: { kind: randomWalk, start: 24, step: 0.2, min: 18, max: 30 } }
      - { name: '"DB10"."Weld"."CurrentSp"', type: Float, unit: A, modbus: 104,
          model: { kind: constant, value: 240 }, writableByCommand: 1201 }
      - { name: '"DB10"."Run"."State"',      type: Int32, modbus: 110,
          model: { kind: step, values: [0, 1, 2], dwellSec: [5, 120, 10] } }
```

### 4.2 신호 모델

| kind | 매개변수 | 용도 |
|---|---|---|
| `constant` | value | 설정값, 고정값 |
| `sine` | min, max, periodSec, noise | 주기 변동 |
| `ramp` | from, to, durationSec, repeat | 승온, 가압 |
| `randomWalk` | start, step, min, max | 완만한 변동 |
| `step` | values, dwellSec | 운전 상태 |
| `counter` | start, incPerSec, rollover | 생산 수량 |
| `csvReplay` | file, column, speed | 실측 데이터 재생 |
| `formula` | expr (다른 태그 참조) | 파생값 (예: 전력 = 전류 × 전압) |

- 기본 템플릿 3종을 제공한다: 용접 로봇(태그 12개), 펌프(태그 8개), 범용(태그 수 지정).
- 범용 템플릿으로 가상 PLC 20대 × 태그 250개 = 5,000개를 1초 주기로 만들 수 있어야 한다 (MUST).

### 4.3 명령 영역과 인터록

- 스펙 00의 3.3 맵을 OPC UA 노드와 Modbus 레지스터 양쪽으로 노출한다 (MUST).
- `HB_PLC`는 1초마다 증가시킨다. `HB_EDGE`가 5초 멈추면 명령을 NAK(사유 9)로 거부한다.
- 같은 `CMD_SEQ`가 다시 오면 실행하지 않고 직전 결과를 돌려준다.

인터록 규칙 예

```yaml
interlocks:
  - when: 'tag("\"DB10\".\"Run\".\"State\"") != 1'   # 운전 중이 아니면
    nak: 3
  - when: 'cmd.value < 80 || cmd.value > 320'        # 범위 밖
    nak: 4
timing: { ackDelayMs: 150, doneDelayMs: 600 }
```

| 사유 코드 | 뜻 |
|---|---|
| 3 | 운전 상태가 맞지 않음 |
| 4 | 값이 허용 범위를 벗어남 |
| 5 | 알 수 없는 명령 코드 |
| 9 | 엣지 하트비트 없음 |

## 5. 장애 주입

| 종류 | 대상 | 효과 | 관련 시험 |
|---|---|---|---|
| `disconnect` | 가상 PLC | 지정 시간 동안 접속 거부·끊기 | DDEATH, 재연결 후 DBIRTH |
| `quality` | 태그 | StatusCode를 Bad 또는 Uncertain으로 | 품질 전달 |
| `freeze` | 태그 | 값을 멈춤 | stale 판정 |
| `clockSkew` | 가상 PLC | SourceTimestamp에 오차 | 시각 처리 |
| `slow` | 가상 PLC | 응답을 지연 | 수집 지연 |
| `burst` | 태그 묶음 | 지정 시간 동안 100ms마다 전부 변경 | 버스트, 저널 부하 |
| `cmdTimeout` | 명령 영역 | ACK·NAK를 보내지 않음 | `E_PLC_TIMEOUT` |
| `cmdReject` | 명령 영역 | 지정 사유로 NAK | `E_PLC_REJECT` |
| `readbackDrift` | 명령 영역 | `CMD_RESULT`를 목표값과 다르게 | `E_READBACK` |

## 6. 시나리오

```yaml
name: plc-outage-10min
steps:
  - at: 0s
    do: { model: { plc: PLC-03, tag: '"DB10"."Weld"."Current"', kind: sine, min: 200, max: 250, periodSec: 20 } }
  - at: 60s
    do: { fault: { kind: disconnect, plc: PLC-03, durationSec: 600 } }
  - at: 700s
    expect: { plc: PLC-03, connected: true }
```

- 기본 제공 시나리오: 정상 운전, PLC 끊김 10분, 품질 저하, 명령 수락, 명령 거부, 명령 무응답, 대량 태그 부하.
- 실행 결과(각 단계의 시각과 성공 여부)를 JSON으로 내보낸다.

## 7. 일반 MQTT 장치와 LoRa LNS 흉내 (선택 모듈)

| 모드 | 동작 | 용도 |
|---|---|---|
| 일반 MQTT 장치 | 지정 브로커에 JSON을 주기 발행 | 사이트의 `ext` 리스너와 C08 시험 |
| LoRa LNS | 내장 브로커에 `application/{appId}/device/{devEUI}/event/up` 형식으로 발행 | 엣지의 LoRa 구독형 커넥터 시험 |

- LNS 모드의 페이로드는 디코딩된 값(`object`), 수신 시각, RSSI, SNR을 담는다. 센서 수와 전송 주기(분 단위)를 지정한다.
- 토픽과 페이로드 형식은 ChirpStack 계열을 따른다. 실제 LNS 제품이 정해지면 맞춘다 (아키텍처 O26).

## 8. 제어 API

| 메서드 | 경로 | 내용 |
|---|---|---|
| GET | `/api/plcs` | 가상 PLC 목록과 접속 클라이언트 수 |
| GET | `/api/plcs/{deviceId}/tags` | 태그의 현재값, 품질, 모델 |
| PUT | `/api/plcs/{deviceId}/tags/{name}/model` | 모델 변경 |
| PUT | `/api/plcs/{deviceId}/tags/{name}/value` | 값을 직접 지정 (모델 일시 정지) |
| POST | `/api/faults` | 장애 주입 시작 |
| DELETE | `/api/faults/{id}` | 장애 해제 |
| GET | `/api/commands` | 명령 영역 처리 이력 (SEQ, CODE, VALUE, 결과, 사유) |
| POST | `/api/scenarios/{name}/run` | 시나리오 실행 |
| GET | `/api/scenarios/runs/{id}` | 실행 결과 |
| GET | `/actuator/health`, `/actuator/prometheus` | 헬스, 지표 |

## 9. 조작 화면

| 화면 | 내용 |
|---|---|
| 설비 목록 | 가상 PLC별 상태, 엔드포인트, 접속 중인 클라이언트, 태그 수 |
| 태그 | 현재값과 60초 추세, 품질, 모델 편집, 값 직접 지정 |
| 장애 주입 | 종류·대상·시간을 골라 시작, 진행 중인 장애 목록과 해제 |
| 명령 로그 | 받은 명령, 인터록 판정, ACK·NAK·DONE 시각 |
| 시나리오 | 목록, 실행, 단계별 진행과 결과 |

- 개발·시험 환경 전용이다. 운영 망에 두지 않는다 (MUST).

## 10. 설치와 실행

```yaml
# compose.yaml
services:
  simulator:
    image: ${REGISTRY}/iiot/equipment-simulator:1.0.0
    volumes: ["./config:/etc/sim:ro", "./csv:/var/sim/csv:ro"]
    ports: ["8090:8090", "4840-4859:4840-4859", "502-521:502-521"]
    healthcheck: { test: ["CMD", "wget", "-qO-", "http://localhost:8090/actuator/health"], interval: 15s }
```

- 엣지와 같은 호스트에서 돌릴 때는 엣지의 `edge-ot` 네트워크에 붙인다.
- 포트 게시는 시뮬레이터에만 허용한다. 엣지 번들의 포트 금지 규칙과 무관하다.

## 11. 수용 기준

| # | 시험 | 기준 |
|---|---|---|
| S1-01 | 표준 OPC UA 클라이언트로 접속, 탐색, 구독 | 오류 없음 |
| S1-02 | 스펙 00 IF-1 주소·타입 검사 | 전 항목 통과 |
| S1-03 | 가상 PLC 20대 × 태그 250개, 1초 주기 | 갱신 지터 p95 100ms 이내, 1시간 유지 |
| S1-04 | 같은 seed로 두 번 실행 | 값 열이 같음 |
| S1-05 | 명령 수락 흐름 | REQ부터 DONE까지 1초 이내 (기본 타이밍) |
| S1-06 | 명령 거부·무응답·재읽기 불일치 | 각각 NAK 사유, 무응답, 다른 RESULT |
| S1-07 | 같은 `CMD_SEQ` 재전송 | 다시 실행하지 않음 |
| S1-08 | `disconnect` 10분 후 복귀 | 클라이언트 재연결, 값 갱신 재개 |
| S1-09 | Modbus REAL 읽기 | OPC UA 값과 일치 |
| S1-10 | 시나리오 7종 실행 | 결과 JSON의 모든 단계 성공 |

## 12. 개발 순서

| 순서 | 내용 |
|---|---|
| 1 | 신호 엔진, OPC UA 서버, 설정 파일 (S1-01–04) |
| 2 | 명령 영역과 인터록 (S1-05–07) |
| 3 | 장애 주입, 제어 API (S1-08) |
| 4 | Modbus 서버, 조작 화면 (S1-09) |
| 5 | 시나리오 실행기, MQTT·LNS 모듈 (S1-10) |

## 부록. 변경 이력

| 버전 | 일자 | 내용 |
|---|---|---|
| 1.0 | 2026-11-30 | 최초 작성 |
