# 배포 · 마일스톤 · 인수 시나리오

## 1. 실행 환경

- 개발 PC 1대 (WSL2 Linux 포함), Docker Engine 24+ / Docker Compose v2, JDK 21, Node 20 + pnpm 9
- 메모리 권장 16GB (Kafka 1.5GB, EMQX 0.5GB, Java 서비스 각 256~512MB)

## 2. compose 구성 (`deploy/compose`)

### 2.1 네트워크 = 망 구간

| 네트워크 | 구간 | 붙는 서비스 |
|---|---|---|
| `it` | L4 | kafka, postgres, hub-service, hub-console, **bridge** |
| `dmz` | L3.5 | site-broker, **bridge**, site-admin |
| `edge-uplink` | L2 → L3.5 (F1) | **site-broker**, uplink |
| `edge-internal` (`internal: true`) | L2 내부 | local-bus, collector, uplink, cmd-stub |
| `edge-ot` (`internal: true`) | L2 ↔ L1 | collector, plc-sim, opc-plc |

경계를 넘는 서비스는 bridge(dmz+it)와 site-broker(dmz+edge-uplink), uplink(edge-internal+edge-uplink)뿐이다. 이로써 F1·F4 외의 경로가 존재하지 않음을 재현한다.
(compose 네트워크는 방향성 방화벽이 아니다. "브로커가 엣지로 먼저 연결하지 않음"은 구현 규칙과 코드 리뷰로 지킨다.)

### 2.2 서비스와 포트

| 서비스 | 이미지/모듈 | 컨테이너 포트 | 호스트 게시 (개발용) |
|---|---|---|---|
| kafka | `apache/kafka:3.9.x` | 9092 | — |
| postgres | `postgres:16` | 5432 | — |
| hub-service | `hub/hub-service` | 8080 | — |
| hub-console | nginx + 빌드 산출물 | 80 | **3000** |
| site-broker | `emqx/emqx:5.8.x` | 8883, 18083 | 18083 (개발 중에만, 선택) |
| bridge | `site/bridge` | 8081 | — |
| site-admin | `site/site-admin` (+ site-console 정적 파일) | 8090 | **3001** |
| local-bus | `eclipse-mosquitto:2.0.x` | 1883 | — |
| collector | `edge/collector` | — | — |
| uplink | `edge/uplink` | 8082 | — |
| cmd-stub | `edge/cmd-stub` | — | — |
| plc-sim | `sim/plc-sim` | 5020, 8083 | 8083 (장애 주입용) |
| opc-plc | `mcr.microsoft.com/iotedge/opc-plc` | 50000 | — |

### 2.3 compose 파일 분할

```
deploy/compose/
├─ compose.it.yml        # kafka, postgres, hub-service, hub-console
├─ compose.site.yml      # site-broker, bridge, site-admin    (SITE 변수)
├─ compose.edge.yml      # local-bus, collector, uplink, cmd-stub, plc-sim, opc-plc  (EDGE 변수)
├─ .env.example
└─ Makefile              # make up / make edge E=WELD-EDGE-012 / make down / make pki
```

엣지 N대: `docker compose -p edge-weld-edge-012 -f compose.edge.yml --env-file edges/WELD-EDGE-012.env up -d` 형태로 프로젝트 이름만 바꿔 반복한다. `edge-uplink` 네트워크는 외부(external) 네트워크로 공유한다.

### 2.4 PKI 부트스트랩 (`deploy/pki`)

1. `make pki` → `dev-ca.sh`가 openssl로 dev CA(`out/ca.crt`, `out/ca.key`) 생성
2. 같은 스크립트가 최초 기동용으로 브로커 서버 인증서, `bridge-{G}`, `site-admin-{G}` 인증서를 발급 (허브가 아직 없으므로)
3. 이후 엣지 인증서는 허브 콘솔(H5)에서 발급 → 번들 ZIP을 `deploy/compose/edges/{E}/`에 풀어 사용
4. `out/`은 `.gitignore`

### 2.5 기동 순서

`make up` = it → site → edge 순. 각 서비스는 healthcheck 통과 후 다음 단계 기동(`depends_on: condition: service_healthy`). 브리지는 Kafka의 사이트 토픽이 있어야 기동되므로, 최초 1회 허브 콘솔에서 사이트를 등록하거나 `make seed`(허브 API로 기본 사이트·엣지·자산·바인딩 생성)를 실행한다.

### 2.6 시드 데이터 (`make seed`)

- 사이트 `HHI-D01-P03`, broker `mqtts://mqtt.p03.local:8883`
- 엣지 `WELD-EDGE-012`, 장치 `PLC-03`(Modbus), `OPC-01`(OPC UA)
- 자산 `AST-000731`(robot-07), 메트릭 `WELD_CURRENT`, `WELD_VOLTAGE`, `RUN_STATE`
- 바인딩: `WELD-EDGE-012 / PLC-03 / weld/current → AST-000731 / WELD_CURRENT` 등
- write_policy: `AST-000731 / WELD_CURRENT` 200~300
- 사용자: `admin`/`operator`/`viewer`

## 3. 마일스톤

| 단계 | 내용 | 산출물 | 완료 기준 |
|---|---|---|---|
| **M0** 기반 | Gradle 멀티 모듈, pnpm 워크스페이스, contracts 라이브러리(토픽·ID·페이로드·Sparkplug 코덱·JWS) + TCK, compose 인프라(kafka, postgres, emqx, mosquitto), dev CA 스크립트, CI(빌드·단위 테스트) | 빈 서비스 골격, `make up`으로 인프라 기동 | contracts TCK 통과, 인프라 healthy |
| **M1** 상향 경로 | plc-sim, C01(Modbus), C02 설정, C03(연결·STATE 대기·BIRTH·DDATA, 버퍼 제외), C06 설정·ACL, C07(상향 라우팅·헤더·seq 추적) | PLC 값이 `iiot.raw.{site}`에 도착 | 시나리오 A1 통과 |
| **M2** 허브 코어 + 허브 콘솔 1차 | hub-service: C11(사이트·엣지·장치, 토픽 프로비저닝, dev CA 발급), C13-lite, C09, C12. 허브 콘솔 H1·H2·H3·H5·H6·H7·H10 | `iiot.std`, `iiot.device.state` 생성, 콘솔로 등록·확인 | 시나리오 A2, A3 통과 |
| **M3** 사이트 콘솔 | 브리지 Admin API, site-admin, 사이트 콘솔 S1~S6 | 사이트 운영 화면 | 시나리오 B1, B2 통과 |
| **M4** 신뢰성 | C03 디스크 버퍼·재전송·bdSeq 영속, 브리지 Rebirth·내부 큐·STATE 연동, OPC UA 드라이버, plc-sim 장애 주입 | 장애 시나리오 | 시나리오 C1~C4 통과 |
| **M5** 명령 하향 | C10(게이트·서명·결과·감사·킬 스위치), 브리지 하향, C03 하향 중계, cmd-stub, 허브 콘솔 H8·H9, H4 | 명령 E2E | 시나리오 D1~D3 통과 |
| **M6** 마무리 | 부하 시험, 지표 정리, 운영 문서(README, 런북) | v0.1 태그 | §5 비기능 목표 충족 |

M2와 M3는 M1 이후 병행 가능하다.

## 4. 인수 시나리오

컨셉 시퀀스의 단계 번호(①~⑦)를 괄호에 표기.

| ID | 시나리오 | 절차 | 기대 결과 |
|---|---|---|---|
| A1 | 연결 수립·상향 (①②) | `make up` 후 대기 | STATE online retain → C03 NBIRTH·DBIRTH → DDATA가 `iiot.raw.HHI-D01-P03`에 헤더와 함께 기록 |
| A2 | 자산 ID 주입 | H3에서 `iiot.std.HHI-D01-P03` 조회 | key=`AST-000731`, `metric_id=WELD_CURRENT`, 단위 A |
| A3 | 미매핑 처리 | C01에 새 태그 추가 후 재기동 | DLQ `E_UNMAPPED` → H6 미매핑 목록 → 바인딩 생성 → 재처리 후 std 발행 |
| B1 | ACL | 엣지 인증서로 다른 `{E}` 토픽·DCMD 발행 시도 (테스트 클라이언트) | 거부, S6 거부 목록 표시 |
| B2 | 사이트 가시성 | 사이트 콘솔 S1·S2·S5 확인 | 엣지 접속·seq·메시지 추적이 실시간 표시 |
| C1 | seq 누락 → Rebirth (③) | `UPLINK_TEST_SEQ_SKIP_EVERY=100` | 브리지 gap 감지 → NCMD → C03 BIRTH 재발행, S4 로그 |
| C2 | 브리지 장애 → 버퍼링 (④) | `docker kill bridge`, 10분 후 재기동 | STATE offline → C03 BUFFERING → online 후 `is_historical=true` 재전송, counter 신호 결손 0 |
| C3 | Kafka 장애 | `docker stop kafka` 5분 | 브리지 내부 큐 → STATE offline → 엣지 버퍼링 → 복구 후 결손 0 |
| C4 | PLC 장애 | plc-sim `/faults` 연결 끊기 | conn offline → DDEATH → H7 장치 OFFLINE → 복구 시 DBIRTH·ONLINE |
| D1 | 명령 정상 (⑤⑥) | H9에서 `AST-000731 / WELD_CURRENT = 240` | SENT → RECEIVED → EXECUTED → VERIFIED, 감사 기록 |
| D2 | 명령 거부 | 위조 서명(테스트 도구로 Kafka에 직접 넣기), TTL 1초 + 브리지 지연, 같은 commandId 재전송 | REJECTED `E_SIG` / `E_EXPIRED` / `E_DUP` |
| D3 | 허브 게이트 | 범위 밖 값(350), 킬 스위치 on, 엣지 OFFLINE 상태 | `REJECTED_HUB` (`E_POLICY` / `E_KILL_SWITCH` / `E_TARGET_OFFLINE`), Kafka 발행 없음 |
| E1 | 헬스·상태 (⑦) | C03 정지(`docker stop`) / `docker kill` + 3분 | NDEATH 또는 180초 무수신으로 OFFLINE |

통합 테스트는 Testcontainers(Kafka, EMQX, Mosquitto)로 A1·C1·C2·D1을 자동화하고, 나머지는 `docs/runbook/acceptance.md` 수동 절차로 확인한다.

## 5. 비기능 목표 (MVP)

| 항목 | 목표 | 측정 조건 |
|---|---|---|
| 처리량 | 엣지 3대 × 장치 5대 × 태그 200개 × 1초 = 3,000 메트릭/s 지속 | 1시간 |
| 지연 | PLC 읽기 → `iiot.std` 기록 p95 < 2초 | 같은 조건 |
| 손실 | 브리지·Kafka 장애 10분 시 결손 0 | C2·C3 |
| 버퍼 | 엣지당 72시간분 보관 가능(설정값 기준) | 용량 계산 + 1시간 실측 외삽 |
| 명령 | 발행 → VERIFIED p95 < 1초 (cmd-stub 기준) | 100회 |
| 재기동 | 모든 서비스 단독 재기동 후 60초 내 정상 흐름 복귀 | 서비스별 |

## 6. 2차 범위 (참고 — 상세는 [06-phase2.md](06-phase2.md))

C04 실제 구현(PLC 핸드셰이크), C05 헬스·섀도, C16 UNS 퍼블리셔·UNS 브로커, 브리지 active-standby, Kafka 3+3 클러스터·TLS·ACL, Keycloak, OPA·승인(G2·G3), CRL/OCSP, TPM·KMS, S7·MC 드라이버, 시계열 DB 연동, Grafana 대시보드.
