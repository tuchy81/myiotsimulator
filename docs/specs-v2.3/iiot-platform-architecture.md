# IIoT 표준 플랫폼 아키텍처 (가칭 IREX)

| 항목 | 내용 |
|---|---|
| 문서 버전 | v2.5 (점검 반영) |
| 작성일 | 2026-12-31 |
| 작성 조직 | 시스템아키텍처팀 |
| 기준 코드 | `github.com/tuchy81/myiotsimulator` `main` `ba12698` (v1.0 1차 개발 → v2.2 1.5차·B09 허브 → B16 계약 2.0) |
| 대체 문서 | 아키텍처 v1.0 (2026-11-30), 개발 스펙 v0.2 / v0.2-C, 아키텍처 v2.0–v2.3 |
| 흡수한 추가 명세 | 업링크 전송 신뢰성 v0.1, 실행 유형 D 가상 엣지(RabbitMQ·InfluxDB) v0.1, 제어 평면 보완 스펙 v0.1 |
| 짝 문서 | `iiot-implementation-spec.md` (구현 사양서 v2.4, 같은 폴더), 점검 보고서 `AUDIT-2026-12-31.md`, 용어집 `../glossary.md`, 이력: `../specs-v2.2/B16-collector-generalization.md` (B16 사양·구현 결과), `../specs-v2.2/INTERFACES-v2.2.md`·`INTERFACES-v2.3.md` |
| v2.3 변경 | 계약 2.0: 수집 드라이버 읽기 전용·설정 정규형·팩 스키마 필수, PLC 쓰기는 명령 링크로 분리 |
| v2.4 변경 | 상태 표기를 최종 코드에 맞춤 (§2.1, §3, §5.3, §6.2–§6.9, §7.4, §9.2–§9.4, §12, §13), 1.5차 완료분과 남은 일 정리(§14), 코드↔문서 차이표 갱신(§15), 미결 정리(§16) |
| v2.5 변경 | 문서–구현 점검(`AUDIT-2026-12-31.md`) 반영: 로컬 버스 엣지별 계정(§11.5, 번들 3.1.0·에이전트 2.1.0), 접속 금지 규칙(§11.6), 운영 설치 거부 규칙(§11.7), 문서 간 불일치 정정(§4.2, §6.2, §7.1, §7.6, §7.7, §8.2), 용어 통일(§6.5.1, §12.2), §15 X31–X40 |
| 상태 | 검토용. 수치는 기본값 제안이며 파일럿 실측 후 확정 |

---

## 0. 문서 읽는 법

### 0.1 상태 표기

| 표기 | 뜻 |
|---|---|
| **[구현]** | 저장소에 코드가 있고 파트 README의 수용 기준에서 확인된 것 |
| **[부분]** | 코드는 있으나 일부만 확인됐거나 개발용 대체물로 동작하는 것 |
| **[설계]** | v1.0 문서·추가 명세로 정했으나 코드가 없는 것 |
| **[제안]** | 프로젝트 대화에서 검토안으로 나왔고 채택 결정이 없는 것 |

### 0.2 요구 수준

- **MUST** 필수 / **SHOULD** 권장(미충족 시 예외 승인) / **MAY** 선택

### 0.3 근거 자료와 한계

- 코드 근거 (v2.4): 로컬 저장소 `main`(`ba12698`)의 루트·파트별 `README.md`와 수용 기준 표, `integration/` 스크립트, 계약 라이브러리 `shared/spec00-contract`(계약 2.0), `docs/guides/*.md`, 커밋 이력(1차 v1.0 → `4c34ae3` v2.2 1.5차 + B09 허브 → `ce5ed08` B16 계약 2.0). 상태 표기는 코드 또는 README 수용 기준 표에서 확인한 것만 [구현]으로 적었다.
- v2.3까지의 한계(GitHub 커넥터 미연결로 소스 본문을 못 봄, 2026-12-07 저장본 기준)는 v2.4에서 해소했다. 다만 성능·장시간·TCK 시험(B01)은 여전히 돌리지 않았으므로 해당 목표치는 미검증이다.
- 통합 실기 확인 (2026-12-31, 계약 2.0 전환 뒤): `integration/check.sh --cmd` 통과 9 / 실패 0 (명령은 C04 `opcua` 명령 링크 경유), C15 수용 시험 PASS 177 / FAIL 0, 엣지 쌍 `WELD-EDGE-013`(등록 꾸러미 — 꾸러미 방식은 2027-01-02에 없앰, 번들 3.0.0, 수집 `opcua`, 명령 링크 `opcua`, `demo` 드라이버 무재시작 추가), 브리지 이중화 스모크 19/19, 사이트 콘솔 격리 e2e 46/46, 허브 서비스 단위 시험 + DB 스모크 30/30.
- 점검 (v2.5): 2026-12-31 문서–구현 점검(`AUDIT-2026-12-31.md`)에서 찾은 보안·기능 결함과 문서 불일치를 같은 브랜치(`docs/final-specs-and-manuals`)에서 고쳤다. 항목별 결과는 그 보고서 §6, 요약은 §15 X31–X40이다. 점검 뒤 자동 시험: C15 수용 시험 PASS 202 / FAIL 0, 사이트 격리 e2e 52/52, 단위 시험(P3·P4·P5·허브) 통과. 통합 스택(`check.sh`)·엣지 쌍·연기 스크립트는 점검 뒤 다시 돌리지 않았으므로 위 통합 실기 수치는 점검 전 값이다 (보고서 §6.1).
- 대화 근거: 프로젝트 내 대화 약 20건(부록 A). 대화에서 Claude가 낸 안은 사용자가 채택을 밝힌 경우만 [설계]로, 나머지는 [제안]으로 적었다.

---

## 1. 목표·범위·원칙

### 1.1 목표

- 엣지(현장 수집·제어)와 데이터 허브를 **연계 계약**만으로 연결한다. 한쪽의 제품·배포·장애·조직 변경이 다른 쪽에 전파되지 않게 한다.
- 엣지 솔루션 교체 이력(ThingWorx → IoTGate → Edgewise)의 반복 비용을 "엣지 + 계약 검수" 범위로 한정한다.
- 플랫폼의 자산은 제품이 아니라 **산업 데이터 표준과 데이터 흐름 표준**이다. 엣지는 상용 SW를 쓸 수 있다.

### 1.2 범위

| 구분 | 구현됨 (1차 + 1.5차 + 2차 일부, v2.5 기준) | 남은 범위 |
|---|---|---|
| 데이터 평면 | 설비 → 엣지(드라이버 팩) → 사이트 브로커 → 브리지 → 사업부 Kafka `iiot.raw`. 업링크 jid·데이터 ack(단위·스모크). 허브 C09 → `iiot.std`(Protobuf) → C14 시계열 테이블 [부분] | 허브 전 구간 실측, UNS 브로커, AAS 서버 |
| 제어 평면 | 엣지 G4 검증, C04 명령 링크(프로토콜 중립 핸드셰이크), ACK 왕복 (명령 발행은 시험 도구) | 명령 서비스 C10(G1–G3), 승인, 감사 |
| 관리 평면 | 헬스 `_sys/*`, 섀도, 간이 레지스트리(사이트 콘솔, 1차 원본), C11 레지스트리·섀도, C12 장치 상태 [부분], 인증서 등록·재발급·폐기(개발 대체) | C11로 원본 이관, 알람, CRL·OCSP |
| 설치·운영 | Docker Compose 설치, 사이트 콘솔 D1–D11, Kafka 콘솔 K1–K10, 엣지 CLI(`preflight`·`ui`·`sync`·`renew` 등), Compose 브리지 이중화(선택), DinD 엣지 쌍 | Helm·Strimzi, K8s 리더 선출, 골든 이미지 빌드, TPM |

### 1.3 원칙

| # | 원칙 | 수준 |
|---|---|---|
| 1 | OT로 들어오는 연결은 0개다. 모든 연결은 하위 → 상위로 열고, 하향 데이터는 이미 열린 연결의 응답 방향으로 간다 | MUST |
| 2 | 사이트 브로커 구간은 스펙 00 형식만 쓴다. 수집은 Sparkplug B, 명령·섀도·데이터 ack는 `iiot/v1` 확장 | MUST |
| 3 | 엣지에서 상위망으로 나가는 컨테이너는 C03 하나, 호스트에서는 C15 하나다 | MUST |
| 4 | 중간 구간은 신뢰하지 않는다. 명령 서명은 C10이 만들고 C04만 검증한다 (종단 간 서명) | MUST |
| 5 | 식별자는 원본 한 곳에서만 정한다. 엣지 ID는 등록값, 자산 키·UNS·AAS는 C13 | MUST |
| 6 | 멈춘 구간의 바로 앞 단계가 데이터를 보관한다. 엣지 저널 72시간, `iiot.raw` 7일, `iiot.std` 30일 | MUST |
| 7 | 엣지에는 C15만 사람이 설치한다. 나머지는 C15가 서명된 번들과 서명된 팩(수집 드라이버 팩, 명령 링크 팩)으로 설치·갱신한다 | MUST |
| 8 | 파트는 스펙 00 계약으로만 맞물리고, 스텁으로 독립 개발·시험한다 | MUST |
| 9 | 허브는 DB에 직접 적재하지 않는다. Kafka 발행까지가 허브 책임이고 저장·활용은 컨슈머가 맡는다 | MUST |
| 10 | 중복은 허용하고 유실은 허용하지 않는다. 중복 제거는 싱크의 멱등 적재로 한다 | MUST |
| 11 | 타 시스템과 연계할 때는 타 시스템 보호가 수집 완전성보다 우선한다 | MUST |

- 원칙 9–11은 v0.2 스펙과 추가 명세 2건에서 가져왔다.

---

## 2. 전체 구조

### 2.1 계층

```mermaid
%%{init: {"theme": "neutral"}}%%
flowchart BT
  subgraph L01["L0-L1 설비"]
    PLC["PLC · 센서 · 로봇 제어기"]
  end
  subgraph L2["L2 엣지 호스트 (Compose 프로젝트 iiot-edge)"]
    C01["C01 수집 호스트 + 드라이버 팩"] --> C02["C02 로컬 버스"]
    C02 <--> C03["C03 업링크 + 저널"]
    C05["C05 헬스·섀도"] --> C02
    C02 --> C04["C04 명령 에이전트 + 명령 링크"]
    C15["C15 배포 에이전트 (호스트)"]
  end
  subgraph L35["L3.5 DMZ (Compose 프로젝트 iiot-site)"]
    C06["C06 사이트 브로커 EMQX"]
    C07["C07 사이트 브리지 (선택: 2개)"]
    C20["C20 인증서 등록 프록시"]
    C08["C08 예외 어댑터"]
    REG["레지스트리 미러"]
    SC["사이트 콘솔 D1-D11"]
  end
  subgraph L4["L4 사업부 IT (Compose 프로젝트 iiot-kafka, iiot-hub)"]
    K[("사업부 Kafka KRaft")]
    KC["Kafka 콘솔 K1-K10"]
    HUB["허브 서비스 C09, C11-C14 + stub C16, C18"]
  end
  PKI["L4+ 사내 PKI"]
  PLC --> C01
  C04 --> PLC
  C03 -->|"F1 8883 mTLS"| C06
  C15 -->|"F3 번들 pull"| REG
  C15 -->|"F11 EST 8443"| C20
  C06 <--> C07
  C08 <--> C06
  C07 -->|"F4 9093 mTLS"| K
  K --> HUB
  C20 -->|"F12"| PKI
```

| 계층 | 구성 | 구현 상태 (v2.5) |
|---|---|---|
| L0–L1 설비 | PLC, 센서. 개발에서는 설비 시뮬레이터 (프로토콜 서버 SPI: opcua·modbus·demo) | [구현] 시뮬레이터 |
| L2 엣지 | C01(수집 호스트 3.0.0 + 드라이버 팩), C02, C03(jid 저널), C04(3.0.0 + 명령 링크 팩), C05, C15 2.1.0, 공통 배포 번들 3.1.0 | [구현] (TPM 제외. 업링크 혼잡 대응 B02는 [부분]: 단위 시험만) |
| L3.5 DMZ | C06, C07, C08, C20, 레지스트리, 사이트 콘솔 | [구현] (NTP·로그 수집기 제외. 브리지 이중화는 Compose 방식만, 통합 기본값 1개) |
| L4 사업부 IT | Kafka, 토픽·ACL 카탈로그, Kafka 콘솔 | [구현] 단일·3노드 Compose |
| L4 허브 서비스 | C09, C11, C12, C13, C14 (`l4-it/hub-services`) | [부분] 단위 시험 43건·DB 스모크 30/30(점검 전). Kafka 위 전 구간 수용(적재·p95·재처리)은 미측정 |
| L4 허브 stub | C16(UNS)·C18(AAS) 자리 (`l4-it/hub-stubs`) | [부분] stub |
| L4 미착수 | C10, C17, C19 | [설계] |
| L4+ 그룹 | 사내 PKI, Keycloak, 그룹 Harbor, 표준 레지스트리 원본 | [설계] 개발은 대체물 |

### 2.2 3개 평면

| 평면 | 사이트 MQTT | Kafka | 담당 |
|---|---|---|---|
| 데이터 | Sparkplug `DBIRTH`·`DDATA` | `iiot.raw.{site}`, `iiot.device.birth.{site}`, `iiot.std.{site}` | C01, C03, C07, C09 |
| 제어 | `iiot/v1/{G}/{E}/cmd/req`·`cmd/ack` | `iiot.cmd.request.{site}`, `iiot.cmd.result`, `iiot.cmd.audit` | C10, C07, C04 |
| 관리 | `NBIRTH`·`NDEATH`·`DDEATH`, `NDATA _sys/*`, `shadow/*` | `iiot.device.lifecycle`·`health`·`state`·`shadow.*` | C05, C07, C11, C12 |

- 평면 간 직접 호출은 금지한다. 다른 평면 정보는 Kafka 이벤트로만 참조한다. (MUST)

### 2.3 배포 단위

| 단위 | 배치 | 기준 |
|---|---|---|
| 그룹 | PKI, Keycloak, 그룹 Harbor, 계약·스키마·자산 모델 원본 | 전사 1식 |
| 사업부 | Kafka 클러스터, 허브 서비스, Kafka 콘솔 | 사업부 1식 (`division: D01`) |
| 사이트 | 브로커, 브리지, C20, 레지스트리 미러, 사이트 콘솔 | 물리 위치·네트워크 경계 1식 (`site: HHI-D01-P03`) |
| 부서 | 별도 인프라 없음. `edge_node_id` 접두어 + ACL로 분리 | 보안 요건이 다를 때만 별도 브로커 |
| 엣지 | 엣지 호스트 | 라인·셀 단위, PLC 20대·태그 5,000개 이내 |

- 여러 사업부가 한 위치·한 네트워크 경계를 쓰면 브로커 1개를 공유하고, `group_id`·브리지·Kafka는 사업부별로 둔다. [제안]
- EMQX는 그룹 통합 클러스터가 아니라 사이트 분산 배치로 한다. 라이선스는 그룹 단위 계약, 설정은 `site.yaml` 원본으로 통일한다. [제안]

---

## 3. 컴포넌트 카탈로그

| ID | 컴포넌트 | 위치 | 기술 (코드 기준) | 상태 | 저장소 경로 |
|---|---|---|---|---|---|
| — | 설비 시뮬레이터 | L0–L1 | Java 21, Spring Boot 3.3.5, Milo 0.6.14, 자체 Modbus 서버, 프로토콜 서버 SPI(opcua·modbus·demo, 외부 jar 적재), Vue 3 | [구현] (화면 브라우저 조작 미확인) | `l1-equipment/spec01-equipment-simulator/` |
| C01 | 수집 호스트 + 수집 드라이버 팩 | L2 | Java. 이미지 `iiot/collector-host` 3.0.0(프로토콜 코드 없음, 격리 클래스 로더, 수집 SPI `"2"` 읽기 전용) + 공식 팩 2.0.0 `opcua`·`modbus`·`lora`·`demo`. 드라이버 1개 = 컨테이너 `collector-{이름}` 1개 (§6.5.1) | [구현] | `…/spec03-edge-runtime/collector-host/`, `drivers/`, `driver-sdk/` |
| C02 | 로컬 버스 | L2 | Mosquitto, 서비스 계정 `c03`·`c04`·`c05`와 드라이버 계정 `c01-{이름}` — 모두 C15가 엣지마다 만든 비밀번호 (§11.5), ACL, SIGHUP 재적재 | [구현] | `…/localbus/` |
| C03 | 업링크 에이전트 | L2 | Java, 계약 `SparkplugCodec`, SQLite 세그먼트 저널(jid·행 상태), 로컬 버스 PUBACK은 커밋 뒤, `data/ack`·샘플링·백필 | [구현] 단절 대응 / [부분] 혼잡 대응(단위 시험만) | `…/uplink/` |
| C04 | 명령 에이전트 | L2 | Java 3.0.0, `G4Verifier`, 명령 링크 팩 적재(`cmdlink-host`), 프로토콜 중립 핸드셰이크. 공식 링크 팩 2.0.0 `opcua`·`modbus`·`demo` | [구현] (통합 확인은 `opcua` 링크) | `…/cmd-agent/`, `cmdlinks/`, `cmdlink-sdk/` |
| C05 | 헬스·섀도 에이전트 | L2 | Java, `SysBuilder`, `ShadowPolicy`, 상태 파일 `edge-status.json`(5초) | [구현] | `…/health-agent/` |
| C15 | 배포 에이전트 `iiot-agent` | L2 호스트 | Go 2.1.0, systemd, OCI 클라이언트·서명 검증 자체 구현, 팩 2종 검증·렌더링·롤백, 대시보드 `ui`, `enroll`(등록 코드)·`reenroll`·`unenroll`·`preflight` | [구현] (TPM 미구현, 운영 빌드로는 등록 불가) | `l2-edge/host/spec02-deploy-agent/` |
| C06 | 사이트 브로커 | L3.5 | 운영 EMQX Enterprise 가정, 개발 `emqx/emqx:5.8.3` | [부분] | `l35-dmz/spec04-site-stack/install/` |
| C07 | 사이트 브리지 | L3.5 | Java, Spring Boot, Spring Kafka. `data/ack`·백필 허가, Compose 이중화(Kafka 컨슈머 그룹 리더 선출) | [구현] 단일 / [구현] Compose 이중화(스모크) / [설계] K8s Lease | `…/spec04-site-stack/bridge/` |
| C08 | 예외 어댑터 | L3.5 | Java, `ext/v1/#` → 가상 엣지 `EXT-{이름}-01` | [구현] | `…/ext-adapter/` |
| C20 | 인증서 등록 프록시 | L3.5 | Java, EST(RFC 7030) 중계, 갱신 1시간 3회 제한, 토큰 사용 기록 | [부분] `ra.mode: dev`만 검증 | `…/est-proxy/` |
| — | 사이트 콘솔 + 간이 레지스트리 | L3.5 | Spring Boot + PostgreSQL 16 + Flyway, Vue 3. 등록 코드·재발급·폐기, D11 팩 카탈로그, 팩 스키마 검증, v1→v2 변환, `iiot-site edge`·`cmdlink` CLI | [구현] (화면은 빌드·타입 검사까지, 브라우저 조작 미확인) | `…/console/`, `install/lib/edge_cli.py` |
| — | 사업부 Kafka | L4 | `apache/kafka:3.9.0` KRaft, mTLS, StandardAuthorizer | [구현] | `l4-it/spec05-kafka-area/` |
| — | Kafka 콘솔 | L4 | Spring Boot 3 + PostgreSQL 16, Vue 3 | [구현] | `…/spec05-kafka-area/console/` |
| C09 | 수집 서비스 | L4 | Spring Boot + Kafka 클라이언트. alias 복원, ts 시점 바인딩, `iiot.std` Protobuf, unmapped 자동 재처리 | [부분] 단위 시험 | `l4-it/hub-services/c09-ingest/` |
| C10 | 명령 서비스 | L4 | Spring Boot, OPA, KMS/HSM | [설계] | — |
| C11 | 디바이스 레지스트리·섀도 | L4 | Spring Boot, PostgreSQL. 섀도 desired·reported, C20 `Registry` 모양 REST | [부분] 사이트 콘솔이 여전히 1차 원본 (O-09) | `l4-it/hub-services/c11-registry/` |
| C12 | 상태 서비스 | L4 | Spring Boot, Kafka compact 토픽. `ONLINE`·`DEGRADED`·`OFFLINE`·`MAINTENANCE` | [부분] 단위 시험 | `l4-it/hub-services/c12-state/` |
| C13 | 자산·태그 레지스트리 | 그룹 원본 + 사업부 복제 | Spring Boot, PostgreSQL(Flyway), 아웃박스 → `iiot.registry.change` | [부분] 사업부 DB만 (그룹 원본 → 복제 없음) | `l4-it/hub-services/c13-registry/` |
| C14 | 싱크 | L4 | Spring Boot, PostgreSQL upsert(TimescaleDB 선택), `TimeSeriesSink` 인터페이스 | [부분] 시계열 DB 제품 미정(O-10) | `l4-it/hub-services/c14-sink/` |
| C16 | UNS 퍼블리셔 | L4 | `iiot.std` → UNS 경로 | [부분] REST 노출 stub (C13에서 경로 읽음) | `l4-it/hub-stubs/` |
| C17 | UNS 브로커 | L4 | 읽기 전용 MQTT | [설계] | — |
| C18 | AAS 동기화 | L4 | `iiot.std` → Submodel | [부분] stub | `l4-it/hub-stubs/` |
| C19 | AAS 서버 | L4 | 제품 미정 | [설계] | — |
| C21 | 엣지 분석 앱 | L2 | 로컬 버스의 가상 장치로 취급 | [제안] | — |

- C08 정의가 바뀌었다. v0.2는 "OPC UA·REST 폴링 → Kafka 직접 발행"이었고, 코드는 "`ext` 리스너로 들어온 일반 MQTT를 가상 엣지 노드의 Sparkplug로 재발행"이다. 허브가 보는 형식은 같다.
- 엣지 분석 앱은 이전 대화에서 "C16"으로 불렀으나, v1.0에서 C16이 UNS 퍼블리셔로 확정돼 C21로 다시 매겼다.
- 타 시스템 연계 커넥터(이전 표기 C01')는 C01의 드라이버 팩 하나(`amqp`)로 본다 (§6.6). 아직 없다.
- 허브 stub(`l4-it/hub-stubs`)의 C09·C14 자리는 허브 서비스와 같이 띄울 때 끈다(`STUB_HUB_SERVICES=true`). 통합 기동 `integration/up.sh`는 기본으로 허브 서비스와 stub(UNS·AAS 자리)을 함께 띄운다.

---

## 4. 식별자와 주입

### 4.1 식별자 4종

| 식별자 | 예 | 원본 | 붙이는 곳 | 바뀌는 때 | 소유 |
|---|---|---|---|---|---|
| 장비 키 | `HHI-D01-P03` / `WELD-EDGE-012` / `PLC-03` / `weld/current` | 엣지 등록값 | C03 (인증서 + 로컬 토픽) | 엣지 교체, 태그 변경 | 플랫폼 개발·운영 조직, 과제 조직 |
| 자산 키 | `AST-000731` + `WELD_CURRENT` | C13 `metric_binding` | C09 | 바뀌지 않음 | 데이터표준 담당 조직 |
| UNS 경로 | `hhi/ulsan-p03/hull-assembly/weld-line-2/robot-07/current` | C13 `asset_node` + `std_metric` | C16 | 자산 이동 | 데이터표준 담당 조직 |
| AAS 참조 | Shell `urn:hhi:aas:AST-000731` · Submodel `OperationalData` · `WeldingCurrent` | C13 `aas_binding` | C18 | 바뀌지 않음 | 데이터표준 담당 조직 |

### 4.2 형식 규칙

| 대상 | 규칙 | 예 |
|---|---|---|
| `group_id` (사이트 코드) | `{법인}-{사업부코드}-{위치코드}`, 정규식 `^[A-Z][A-Z0-9]{1,7}-[A-Z][0-9]{2}-[A-Z][0-9]{2,3}$`. 이 정규식은 Kafka 영역(`SiteCode`, 사이트 온보딩)만 강제한다 | `HHI-D01-P03` |
| `edge_node_id` | `{부서코드}-EDGE-{3자리}` (명명 규칙). 사이트 콘솔 등록(`^[A-Z0-9]+(-[A-Z0-9]+)*-EDGE-[0-9]{3}$`)만 이 모양을 강제한다 | `WELD-EDGE-012` |
| `device_id` | `^[A-Z0-9-]{1,32}$`. 등록 때 사람이 정함 | `PLC-03` |
| 자산 ID | `AST-` + 6자리 일련번호. 위치·조직 코드 금지 | `AST-000731` |
| 브리지 호스트 ID | `bridge-{group_id}` | `bridge-HHI-D01-P03` |
| 가상 엣지(ext) | `EXT-{소스이름}-01` | `EXT-LORA01-01` |
| 명령 서명 키 ID | `cmd-sign-{연도}q{분기}` | `cmd-sign-2026q4` |

- 계약 라이브러리(`IdRules`)·C15·C20·브리지가 강제하는 것은 `group_id`·`edge_node_id`·`device_id` 공통의 `^[A-Z0-9-]{1,32}$`뿐이다. 위 표의 `{법인}-{사업부}-{위치}`·`-EDGE-{3자리}` 모양은 등록 지점(Kafka 콘솔 사이트 온보딩, 사이트 콘솔 엣지 등록)에서만 검사한다. 가상 엣지 `EXT-*`와 시험용 ID가 그래서 통과한다.

### 4.3 주입 경로

| 경로 | 흐름 | 상태 |
|---|---|---|
| 엣지 ID | 등록 → 등록 코드 → C15가 코드를 내고 C20에서 등록 정보(1회용 토큰 24시간 포함)를 받음 → C15가 CSR(`CN={edge}`) 제출 → C20이 등록값으로 OU·SAN 채움 → 인증서 `CN=WELD-EDGE-012, OU=HHI-D01-P03`, `SAN URI:urn:iiot:HHI-D01-P03:WELD-EDGE-012` → C03이 인증서에서 `{G}`·`{E}` 읽음 | [구현] 개발 CA |
| 브로커 ACL | EMQX가 DN의 CN·OU를 `client_attrs.edge`·`grp`로 뽑아 ACL 자리표시자에 씀. SAN은 쓰지 못해 OU로 대신함 | [구현] |
| 접속 주소 | 엣지 설정 번들의 `brokerUrl` → C15가 `.env`의 `IIOT_BROKER_URL`로 렌더링. IP가 아닌 사이트 DNS 이름(`mqtts://mqtt.p03.local:8883`). 사이트 DNS가 없으면 등록 정보의 `hosts`를 C15가 `/etc/hosts` 관리 구역에 씀 | [구현] |
| 자산 키·UNS·AAS | C13(DB) → C09 바인딩 캐시(`/api/bindings/export`), `iiot.registry.change`로 갱신. UNS·AAS stub은 C13 export를 30초마다 읽음 | [부분] 단위 시험·DB 스모크 |

- 엣지에 사람이 넣는 값은 사이트 주소와 **등록 코드**(8자 임시 번호)다. C15가 그 코드로 사이트에서 등록 정보(`EnrollPack` JSON: 엣지 ID, 사이트, 레지스트리 주소, 등록 프록시 주소, `raCaSha256`, 선택 `hosts`, 토큰)를 받는다 (§5.3). 등록 방법은 이것 하나다. 사람이 등록 꾸러미 JSON을 옮기는 방식과 예전 방식(4개 값을 따로 입력)은 2027-01-02에 없앴다. [구현] 개발 경로 (골든 이미지·TPM 실기 미확인)
- 엣지는 자산 ID를 모른다. 데이터 표준이 바뀌어도 엣지 설정은 바뀌지 않는다.
- 센서 고유번호는 기본적으로 엣지까지 올라오지 않는다. PLC는 I/O 주소로 센서를 구분하므로 센서 식별은 태그 매핑 설정으로 정한다. 주소 맵 변경은 변경 관리 대상이다.

---

## 5. 데이터 흐름

### 5.1 상향: 값 1건의 변환

| 단계 | 주체 | 형식 | 이름 | 시각 | 품질·단위 |
|---|---|---|---|---|---|
| T0 | PLC | OPC UA Float | NodeId `ns=3;s="DB10"."Weld"."Current"` | SourceTimestamp | StatusCode, EngineeringUnits |
| T1 | C01 | 로컬 JSON `local/v1/raw/PLC-03` | `tag: weld/current` | `ts` (엣지 수집, UTC ms) | `quality: GOOD`, 단위는 birth에서 1회 |
| T2 | C03 | Sparkplug B `DDATA` | alias (이름은 DBIRTH) | metric timestamp | property `quality`, DBIRTH `engUnit` |
| T3 | C07 | Kafka `iiot.raw.HHI-D01-P03` | key `WELD-EDGE-012/PLC-03` | + 헤더 `brokerRecvTs` | 바이트 원본 유지 |
| T4 | C09 + C13 | Protobuf `StdRecord` on `iiot.std.{site}` | `AST-000731` / `WELD_CURRENT` | `ts_ms` | `quality`, 표준 단위 |
| T5a | C14 | 시계열 DB 행 | 자산·메트릭 키 | `ts_ms` | upsert |
| T5b | C16 | UNS MQTT | `…/robot-07/current` | `ts` | `q` + stale |
| T5c | C18 | AAS Property | `WeldingCurrent` + semanticId | Time Series 참조 | semanticId가 정의 |

- 값은 끝까지 바뀌지 않는다. 바뀌는 것은 이름·형식·부가 정보다.
- 식별자가 바뀌는 곳은 세 군데다: C01(PLC 심볼 → 엣지 태그), C09(장비 키 → 자산 키), C16·C18(자산 키 → UNS 경로·AAS 참조).
- 브리지는 Sparkplug 값을 해석하지 않는다. 디코딩은 C09 몫이다. 브리지는 `_sys/*`만 alias 표로 풀어 health JSON을 만든다.
- T5a·T5b·T5c는 모두 `iiot.std`에서 갈라지고 서로 의존하지 않는다.

### 5.2 하향: 명령

```mermaid
%%{init: {"theme": "neutral"}}%%
sequenceDiagram
  participant R as 요청 시스템
  participant C10 as C10 명령 서비스
  participant K as Kafka
  participant C07 as C07 브리지
  participant C06 as C06 브로커
  participant C03 as C03
  participant C04 as C04
  participant P as PLC
  R->>C10: 자산 키로 요청 (G1 인증, G2 정책)
  C10->>K: JWS 서명 후 iiot.cmd.request.{site} (G3)
  K->>C07: 소비
  C07->>C06: iiot/v1/{G}/{E}/cmd/req (QoS 1)
  C06->>C03: 전달
  C03->>C04: local/v1/cmd/req
  C04->>C04: G4 검증 1-7
  C04->>P: 명령 영역 핸드셰이크 (G5 인터록)
  P-->>C04: ACK, DONE, RESULT
  C04-->>C03: local/v1/cmd/ack
  C03-->>C07: cmd/ack
  C07-->>K: iiot.cmd.result
```

- 1차에는 C10이 없다. 명령은 시험 도구(`iiot-kafka testkit cmd-pub --dev`, 사이트 스텁 `POST /cmd`)가 개발 키로 서명해 넣는다.
- 명령·ACK·섀도는 저널을 거치지 않는다. 늦게 도착한 명령은 TTL로 폐기한다.

### 5.3 설치·인증서

1. 사이트 콘솔(또는 `iiot-site edge add`·`config put`·`publish`)에서 엣지를 등록하고 엣지 설정(`edge-config.yaml`, `iiot/v2`)을 작성·검증·게시한다. 콘솔은 미러에 있는 팩의 스키마로 설정을 검사한다.
2. **등록 코드**를 발급한다 (콘솔 D4 `등록 코드`, `POST /api/edges/{edge}/code`, `iiot-site edge code`). 8자 임시 번호이고 24시간 유효, SHA-256 해시만 저장한다. 현장에는 코드와 사이트 주소만 전한다.
3. 엣지 PC에서 `iiot-agent enroll --site {주소}` 를 실행하고 코드를 넣는다. C15가 C20의 `POST /.well-known/iiot/enroll-pack`에 코드를 내고 등록 정보(`EnrollPack`: 엣지 ID, 주소, `raCaSha256`, `hosts`, 그때 만든 1회용 토큰)를 받아 메모리에서만 쓴다. 코드는 인증서가 발급되면 닫힌다 (그 전에는 5번까지 다시 사용). [구현] (2027-01-01, DinD 엣지 쌍에서 확인)
   - 등록 코드가 유일한 길이다. 등록 꾸러미를 직접 넘기는 길(`POST /api/edges/{edge}/pack`, `iiot-site edge pack`, `enroll --pack`·`preflight --pack`)과 토큰 직접 입력(`enroll --edge … --token`, `POST /api/edges/{edge}/tokens`)은 2027-01-02에 없앴다.
4. C15가 `raCaSha256`을 신뢰 앵커와 대조(토큰을 쓰기 전)하고, 사전 점검을 스스로 한 뒤(FAIL이면 30으로 멈춤. 등록 전에 `preflight`를 따로 실행하지 않는다), 키를 만들고 C20에 CSR을 낸다. 인증서의 CN·OU·SAN을 검증한다.
5. C15가 엣지 설정 번들과 공통 배포 번들(3.1.0)을 받고, 서명·정책(R1–R13)·`minAgentVer`·`contractVer 2.0`을 검사한다. 설정의 `drivers`·`commandLinks`가 가리키는 팩을 받아 드라이버 서명 키로 검증하고, 팩을 푼 뒤 설정을 팩 스키마로 검사한다.
6. `.env`·커넥터 파일·`compose.drivers.yaml`·`compose.cmd.yaml`·로컬 버스 계정을 렌더링하고 `docker compose up -d --wait`로 기동한다.
7. 헬스 게이트(기본 120초)를 통과하면 완료다. 이후 5분마다 동기화, 만료 30일 전 인증서 갱신.

운영 골든 이미지에서의 빈 구간 (v2.1에서 정리, v2.4 현황)

| 빈 곳 | v2.1 때 | 현재 (v2.5) |
|---|---|---|
| 키 보관 | 운영 빌드는 TPM 키 공급자가 없어 등록이 멈춤 | 그대로. TPM 공급자는 자리만 있음 [설계] (B04) |
| 골든 이미지 | 레시피만 있고 빌드한 적 없음 | 그대로. `packaging/golden-image/` 스크립트만, 빌드·실기 없음 [설계] (B07) |
| 현장 입력값 | 4개를 따로 입력 | 사이트 주소 + 등록 코드 8자 (등록 정보는 C15가 사이트에서 받는다). 등록 꾸러미 파일·토큰 직접 입력은 2027-01-02에 없앰 [구현] (DinD에서 확인) |
| 사전 점검 | 없음 | `enroll`이 인증서를 받기 직전에 스스로 점검 [구현] (TPM·시각·DNS·RA·레지스트리·NIC·인바운드·디스크. `--dev`에서 일부 WARN). `iiot-agent preflight [--json]`은 단독 진단용 |
| 재등록·해제 | 명령 없음, 409에서 막힘 | `reenroll`, `unenroll [--purge]`, 콘솔 `reissue`(폐기 + 새 등록 코드 → 엣지 `reenroll --site`), 삭제 시 인증서 폐기 [구현] |
| 사이트 쪽 조작 | 콘솔 화면·REST만 | `iiot-site edge add·config·validate·publish·code·list·show·revoke·reissue·remove` [구현] (`--qr`, OIDC 장치 코드 흐름은 없음) |
| 폐기 | 브로커가 폐기 인증서를 만료 전까지 받음 | 개발 대체: 세션 강제 종료 + EMQX `banned`(엣지 ID 단위) [부분]. CRL·OCSP는 [설계] (§11.3) |

- 사람이 들고 이동하는 비밀은 등록 코드뿐이다. 1회용 토큰은 엣지가 코드를 낼 때 C20이 만들어 엣지에만 준다. 개인키는 엣지 TPM에서 만들고 밖으로 나가지 않는다. (MUST)
- 동기화(5분)와 인증서 갱신(만료 30일 전)은 자동 주기와 별개로 엣지 CLI에서 즉시 실행할 수 있다 (§6.9). 사이트 콘솔에서 원격으로 실행하는 경로는 두지 않는다. 계약 채널을 늘리지 않기 위해서다.
- 용어: 엣지 정보를 바꾸는 곳은 사이트 브로커가 아니라 **사이트 콘솔**(간이 레지스트리 = 엣지 등록 원장)이다. **레지스트리 미러**는 번들·팩·이미지를 두는 OCI 저장소로, 간이 레지스트리와 다른 것이다 (표준 표기는 `../glossary.md`). 콘솔이 엣지 설정을 서명해 레지스트리 미러에 게시하고, 엣지의 C15가 그것을 가져간다. 브로커는 이 경로에 관여하지 않는다.

---

## 6. 엣지

### 6.1 구조

| 구분 | 내용 |
|---|---|
| 호스트 | Linux LTS, 디스크 암호화, TPM 2.0, Docker Engine + Compose v2, C15(systemd), chrony, Fluent Bit, nftables |
| 컨테이너 | Compose 프로젝트 `iiot-edge`. 정적 서비스 `localbus`, `uplink`, `health`, `cmd` + 수집 드라이버마다 `collector-{이름}` (C15가 번들 템플릿으로 생성) |
| Docker 소켓 | C15만 접근 (MUST) |
| 포트 게시 | 없음. 모든 서비스가 클라이언트로만 동작 (MUST, R2) |

### 6.2 프로파일과 자원 한도 (`bundle/compose.yaml`)

| 서비스 | 프로파일 | 네트워크 | cpus / mem | `oom_score_adj` |
|---|---|---|---|---|
| `localbus` | `core` | `edge-internal` | 0.5 / 256m | −300 |
| `uplink` | `core` | `edge-internal`, `edge-uplink` | 1.0 / 2g | −300 |
| `health` | `core` | `edge-internal` | 0.5 / 512m | 0 |
| `cmd` | `cmd` | `edge-internal`, `edge-ot` | 1.0 / 1g | −500 |
| `collector-{이름}` | (번들 밖, 엣지 설정 `drivers`) | `edge-internal`, `edge-ot-{이름}` | 팩 `driver.yaml` 값 (상한 1.0 / 1g). 공식 팩: opcua 1g, modbus·lora 512m | 0 |

- 공통 배포 번들의 프로파일은 `core`·`cmd`다 (`BundleSpec.PROFILES`). 엣지 설정 검증기는 여기에 상용 SW용 `vendor-*` 접두어도 받는다 (실행 유형 B의 자리, 번들에 `vendor-*` 서비스는 아직 없다). `conn-*` 프로파일은 계약 2.0에서 거부한다. 수집 서비스는 엣지 설정의 `drivers` 목록으로 정해지고 드라이버마다 `collector-{이름}` 컨테이너가 하나씩 생긴다 (§6.5.1). 공통 배포 번들은 모든 사이트에서 같다. [구현]
- 명령 링크는 별도 컨테이너가 아니다. `commandLinks`의 링크 디렉터리를 `cmd`에 읽기 전용으로 붙이는 덧씌움(`render/compose.cmd.yaml`)으로 들어간다 (R13).
- `edge-internal`은 `internal: true`다. 상위망으로는 `uplink`만, 설비망으로는 `cmd`와 `collector-*`만 나간다. 수집 드라이버는 드라이버별 네트워크 `edge-ot-{이름}`으로 나뉘어 있으나, 목적지 포트 제한(DOCKER-USER egress)은 아직 없다 [설계].
- 개발 모드(`dev/compose.dev.yaml`, C15 없이 실행)는 수집 서비스를 `conn-opcua`·`conn-modbus`·`conn-lora`·`conn-demo` 개발 프로파일로 띄운다. 운영 번들의 프로파일과는 무관한 개발 전용 이름이다.
- 메모리가 부족하면 명령 검증 경로(`cmd`)가 가장 늦게 종료된다.

### 6.3 디스크 배치 (256GB 예)

| 경로 | 용량 | 용도 |
|---|---|---|
| `/` | 30GB | OS |
| `/var/lib/docker` | 40GB | 이미지·컨테이너 |
| `/var/lib/iiot/buffer` | 100GB (전용 파티션) | 업링크 저널 |
| `/opt/iiot` | 10GB | 릴리스 (`releases/{digest}/`, `current`) |
| `/etc/iiot` | 1GB | `agent.yaml`, `certs/`, `trust/`, `local/cmd-switch` |

### 6.4 실행 유형

| 유형 | 구성 | 명령 | 상태 |
|---|---|---|---|
| A 표준형 | 산업용 PC + 표준 수집 드라이버 팩 + 표준 에이전트 | 가능 (명령 링크) | [구현] |
| B 상용 혼합형 | 상용 SW + 표준 에이전트. 컨테이너 설치 SW는 로컬 버스 MQTT, 네이티브·VM 설치 SW는 OPC UA로만 출력 | C04 명령 링크 경유 시 가능 | [설계] `vendor-*` 어댑터·`local/vendor/#` 변환 없음. 계약은 `connector: vendor` 장치와 그 장치의 `command.link`를 허용한다 (§6.5.2) |
| C 설비 직결형 | 장비 내장 MQTT가 사이트 브로커에 직접 연결 (Sparkplug 충족 시) | 불가 | [설계] |
| D 시스템 연계형 | VM + 연계 커넥터 + C02·C03·C05. C04 없음 | 불가 | [설계] §6.6 |
| ext 수용 | 일반 MQTT 장치 → `ext` 리스너 8885 → C08이 가상 엣지로 변환 | 불가 | [구현] |

### 6.5 수집 드라이버

| 드라이버 | 방식 | 상태 | 비고 |
|---|---|---|---|
| OPC UA | 구독 (공식 팩 `opcua` 2.0.1, 명령 링크 `opcua` 2.0.1) | [구현] | 보안 정책 None만 지원 (`params.security: none`). 통합·엣지 쌍에서 확인 |
| Modbus TCP | 연속 주소 묶음 폴링 (공식 팩 `modbus` 2.0.1, 명령 링크 `modbus` 2.0.1) | [구현] | REAL은 2워드 big-endian. 팩은 단위·TCK, 개발 모드 연기는 B16 전 코드 기준 |
| LoRa | LNS(ChirpStack 계열) MQTT 구독, `devEUI` → `device_id`, `ts`는 LNS 수신 시각 (공식 팩 `lora` 2.0.1 · 이전 2.0.0) | [부분] | 무수신 판정 = 기대 주기 × `params.missFactor`(3). 명령 없음. 단위·TCK만, 실제 LNS 브로커·100대 규모 미확인 |
| demo | SDK 예제 (sine·counter·toggle, 설비 불필요) 수집 팩·명령 링크 팩 | [구현] | 새 드라이버의 출발점. 엣지 쌍에서 무재시작 추가 확인(S6-07) |
| S7, MC | — | [설계] | v0.2 스펙의 C01 범위였으나 코드 없음 |
| LS XGT | FEnet(TCP 2004 / UDP 2005), Cnet, Modbus 중 선택. XGK/XGI/XGB 주소 체계 구분 | [제안] | |
| CIMON | PLC/SCADA 구분, CPU·통신 모듈 확인 후 확정 | [제안] | |
| UR RTDE | 30004/TCP, 읽기 전용. 쓰기는 C04만 | [제안] | 고주기 처리 §9.5 |
| VDA 5050 | 제어 루프는 OT에 두고 C01이 읽기 전용 구독 (드라이버 팩 `vda5050`) | [제안] | 2.x / 3.0 버전 미확인 |
| RTSP | C01 대상에서 제외. 영상은 별도 경로(오브젝트 저장) | [제안] | |
| Serial RF | 데이터 형식 확인 전까지 보류. LoRa 경로와 중복 여부 점검 | [제안] | |

- 프로토콜 → MQTT 변환은 2단계다. ① C01 드라이버 → 계약 JSON(`local/v1/raw/{deviceId}`, 프로토콜과 무관하게 한 형식), ② C03 → Sparkplug B. 장치별 차이는 코드가 아니라 매핑(`connectors/{deviceId}.yaml`)에 둔다.
- 프로토콜이 늘어도 엣지의 리슨 포트는 늘지 않는다. 늘어나는 것은 `edge-ot`에서 PLC로 나가는 목적지 포트다 (OPC UA 4840, Modbus 502, S7 102 등).
- 구조 보완: ① 드라이버 SPI 정의 [구현] (수집 SPI 2, 명령 링크 SPI 1), ② 수집 드라이버를 jar(수집 드라이버 팩)로 따로 배포 [구현] (§6.5.1), ③ `edge-ot`를 드라이버별 네트워크로 나눠 최소 권한 적용 — 네트워크 분리는 [구현], 목적지 포트 제한은 [설계]. 이전에 검토한 "드라이버별 이미지 분리"안은 ②로 대체했다.
- 시뮬레이터도 같은 방식으로 프로토콜 서버를 SPI로 꽂는다 (B16-9, `ProtocolServerFactory`, 외부 jar 적재 확인). 새 드라이버·명령 링크는 시뮬레이터에 해당 프로토콜 서버를 넣어 시험한다. [구현]

#### 6.5.1 수집 드라이버 팩 배포 [구현]

- 결정: 수집 드라이버는 이미지에 굽지 않고 **jar(수집 드라이버 팩)로 따로 배포**한다. 새 프로토콜을 넣을 때 이미지와 공통 번들을 다시 만들지 않는다.
- v2.3 (계약 2.0, B16): 수집 드라이버는 **읽기 전용**이다 (수집 SPI 2에는 쓰기 API가 없다). 엣지 설정에서 계약이 아는 필드는 모든 프로토콜에 공통인 것(`endpoint`, `scanIntervalMs`, 태그 `tag`·`type`·`engUnit`·`addr`)뿐이고, 프로토콜 고유 값은 `params`에만 둔다. 그 키와 표기는 팩이 반드시 내는 `schema/connector.schema.json`(커넥터 스키마 프로파일 v1)이 정하고, 콘솔 게시·C15 적용·검수 도구가 같은 스키마로 검사한다. 내장 3종(opcua·modbus·lora)을 이름으로 특별 취급하는 코드는 없다.

| 구성 | 내용 |
|---|---|
| 수집 호스트 이미지 `iiot/collector-host` | JVM + 공통 코드(로컬 버스 발행, 주기·백오프, 커넥터 설정 읽기, 헬스). 프로토콜 코드 없음. 공통 배포 번들이 다이제스트로 고정 |
| 드라이버 팩 | OCI 아티팩트 `iiot/edge-driver/{이름}:{버전}`. `driver.yaml` + 드라이버 jar + 의존 jar + SBOM |
| 드라이버 SPI | 드라이버가 구현하는 Java 인터페이스. 로컬 버스 토픽·JSON은 호스트가 만들고 드라이버는 프로토콜만 다룸 |
| 서비스 | 드라이버 1개 = 컨테이너 1개(`collector-{이름}`). 같은 호스트 이미지에 드라이버 디렉터리만 읽기 전용으로 붙임 |

배포 흐름

| # | 단계 | 주체 | 내용 |
|---|---|---|---|
| 1 | 제작 | 플랫폼 개발·운영 조직, 과제 조직, 벤더 | SPI와 개발 도구(SDK)로 jar 작성 |
| 2 | 제출 | 제작 조직 | 소스 또는 jar, `driver.yaml`, SBOM, 자체 시험 결과 |
| 3 | 검수 | 플랫폼 개발·운영 조직 | 자동: 적합성 시험, 금지 API 검사, 취약점·라이선스. 수동: 쓰기 권한 드라이버는 2인 코드 리뷰 |
| 4 | 서명 | 플랫폼 개발·운영 조직 (CI) | 검수 통과분만 드라이버 서명 키 1개로 서명 |
| 5 | 게시 | CI | 그룹 Harbor → 사이트 미러. 링 태그 `ring-5` → `ring-25` → `ring-100` |
| 6 | 선택 | 사이트 운영자 | 사이트 콘솔에서 엣지 설정의 `drivers`에 추가 후 게시 |
| 7 | 반영 | C15 | 다음 동기화(자동 5분 또는 수동)에서 서명·`driver.yaml` 검증 → 해당 `collector-{이름}`만 생성·재생성 |

| 규칙 | 수준 |
|---|---|
| 드라이버 서명 키로 검증되지 않는 jar는 디스크에 풀지 않는다 | MUST |
| 제작 조직은 서명 키를 갖지 않는다. 서명은 검수 뒤 플랫폼 조직만 한다 | MUST |
| 드라이버 서명 키는 번들 서명 키와 따로 둔다. 공개키는 공통 배포 번들의 `trust/`로 배포한다 | MUST |
| 드라이버 서비스는 공통 번들의 템플릿으로만 만든다. 드라이버가 마운트·장치·네트워크·권한을 추가할 수 없다 (R12) | MUST |
| 드라이버가 정할 수 있는 것은 자원 한도(상한 cpus 1.0, 메모리 1g 이내)와 나가는 목적지 포트뿐이다 | MUST |
| 드라이버 컨테이너는 루트 파일시스템 읽기 전용, 비-root, 상위망 연결 없음. 로컬 버스에는 자기 장치의 토픽만 발행한다 | MUST |
| 드라이버 jar만 바뀌면 그 드라이버 컨테이너만 재생성한다. 다른 수집과 업링크는 끊기지 않는다 | MUST |
| 드라이버 갱신이 헬스 게이트를 통과하지 못하면 그 드라이버만 직전 버전으로 되돌린다 | MUST |
| 네이티브 라이브러리(JNI)를 넣지 않는다. 필요하면 예외 승인 | SHOULD |
| 무서명 로컬 설치는 개발 빌드(`--dev`)에만 둔다 | MUST |

- 적용 단위는 (공통 번들, 엣지 설정, 드라이버 다이제스트 목록, 명령 링크 다이제스트 목록) 조합이다. [구현]
- 기존 3종(opcua·modbus·lora)은 공식 드라이버 팩 2.0.0으로 옮겼다 (v2.2, O-22 종결). 공통 번들 3.0.0에는 정적 수집 서비스가 없고, 계약 2.0은 `conn-*` 프로파일을 거부한다 (변환은 `bundlectl migrate-config`, 콘솔 "2.0으로 변환").
- 구현 현황: 무서명·번들 키 서명 팩 거부(S3-20), `spiVersion`·`minHostVer` 거부(S3-21), 드라이버만 직전 다이제스트로 롤백(S3-22), 거부 목록(S3-30), 드라이버 추가 시 다른 컨테이너 재시작 0(로컬 버스는 SIGHUP, S3-19·S6-07)을 C15 수용 시험과 엣지 쌍에서 확인했다. 검수 단계 중 금지 API 검사·스키마 검사는 `driver-tck`가 자동으로 하고, 취약점·라이선스 검사와 2인 리뷰 절차는 도구 밖(운영 절차)이다.
- 한계: Java 21에서는 Security Manager가 폐지 예정이라 jar 단위로 권한을 가둘 수단이 없다. 격리는 컨테이너 경계(드라이버당 1개), 격리 클래스 로더, 검수에 의존한다.
- 한계: `driver.yaml`의 목적지(egress) 선언을 방화벽으로 강제하지 않는다 (운영 SHOULD, §15 X19).
- 영향: 드라이버 컨테이너가 재생성되는 수 초 동안 그 드라이버의 장치만 수집이 끊긴다. 재기동하면 `birth` → DBIRTH부터 다시 보낸다.

#### 6.5.2 PLC 쓰기: 명령 링크 [구현] (v2.3에서 "jar 드라이버의 쓰기 대행"을 대체)

- 구현 현황 (v2.4): C04 3.0.0에 프로토콜 코드가 없고 `CMD_LINKS`의 링크 팩만 올린다. 공식 링크 팩 `opcua`·`modbus`·`demo` 2.0.0은 `cmdlink-tck` 핸드셰이크 5종을 통과했다. 통합 스택의 `check.sh --cmd`와 엣지 쌍에서 `opcua` 링크로 `RECEIVED → EXECUTED → VERIFIED`(S3-35)를 확인했다. 번들 키 서명·종류 불일치·1인 검수 링크 거부(S3-38), 링크만 직전 다이제스트로 롤백(S3-39)은 C15 수용 시험에서 확인했다. C04 강제 종료 뒤 3초 안의 HB_EDGE 정지(S3-40)는 실기 미확인이다.

- 결정 (B16 D-2, D-6): 수집 드라이버는 PLC에 쓰지 않는다. PLC 명령 영역에 쓰는 코드는 **명령 링크**라는 별도 플러그인으로 만들고, **C04만** 자기 프로세스 안에 올린다. v2.2의 "C04가 검증하고 수집 드라이버가 쓰기를 대행" 구조(`local/v1/cmd/write`·`cmd/result`·`cmd/alive`, `allowWrite`)는 없앤다.
- 이유: 수집(대량·읽기)과 제어(안전·쓰기)는 책임, 검수 수준, 장애 영향이 다르다. 쓰기 코드를 수집 드라이버에서 떼어 내면 읽기만 하는 벤더 드라이버는 쓰기 가능한 인터페이스를 받지 않고, 쓰기 검수 대상은 명령 링크 팩으로 좁혀진다.

| 구성 | 역할 |
|---|---|
| C04 | G4 검증, 장치별 직렬 실행, **프로토콜 중립 핸드셰이크**(`CMD_SEQ`·`CMD_CODE`·`CMD_VALUE` → `CMD_REQ` → `ACK`/`NAK` → `DONE` → `RESULT`, 시간 초과), 재읽기 판정(`VERIFIED`·`E_READBACK`), HB_EDGE 주기, ACK 발행. 프로토콜 코드 없음 |
| 명령 링크 | 프로토콜 하나의 **명령 영역 필드 읽기·쓰기와 태그 재읽기만**. 판정·재시도·순서 없음. 필드 주소(`command.base` + 오프셋 → 프로토콜 주소)는 링크가 계산 |
| 수집 드라이버 | 읽기 전용 |

| 규칙 | 수준 |
|---|---|
| 명령 링크 팩은 `iiot/edge-cmdlink/{이름}`에 `kind: EdgeCommandLink`로 게시한다. 서명은 드라이버 서명 키(D-7)이고, 수집 드라이버 팩과의 경계는 저장소·`kind`·layer 미디어 타입으로 C15가 확인한다 | MUST |
| 명령 링크는 소스 제출, 2인 코드 리뷰(`review.reviewers ≥ 2`), 시뮬레이터 핸드셰이크 5종(수락·거부·무응답·재읽기 불일치·SEQ 재전송)을 통과해야 서명한다 | MUST |
| 명령 링크 디렉터리는 cmd 서비스에만 읽기 전용으로 붙는다 (R13) | MUST |
| 엣지 설정은 `commandLinks`로 링크를 켜고 장치마다 `command.link`로 고른다. 기본값은 없다 | MUST |
| HB_EDGE는 C04만 올린다. C04가 멈추면 3초 안에 멈춘다 | MUST |
| 사전조건 현재값은 로컬 버스의 최근 수집값을 먼저 쓰고, 없거나 수집 주기 × 2보다 오래됐으면 C04가 명령 링크로 PLC에서 다시 읽는다 (수집은 변경분만 보내기 때문, B16 D-9) | MUST |
| 위험 등급 L3 명령은 플랫폼 조직의 공식 링크로만 | SHOULD |

- 남는 위험: 검수를 통과한 링크가 명령 영역 밖 주소에 쓰는 것을 실행 시점에 막을 기술 수단은 여전히 없다. 방어는 ① 2인 검수(`review.reviewers ≥ 2`는 C15·콘솔·`bundlectl`이 강제, 실제 리뷰 여부는 절차), ② PLC 인터록(G5), ③ 링크별 목적지 제한 — **아직 강제하지 않음** [설계], ④ 링크가 필드 I/O만 하도록 줄인 인터페이스 [구현]다. 수용 여부는 현장 안전 담당이 정한다 (O-21, 미결).
- 링크가 여럿 바뀐 갱신에서 `cmd` 헬스 게이트가 실패하면 C15는 어느 링크가 깨졌는지 가를 수 없어 이번에 바뀐 링크 전부를 직전 다이제스트로 되돌린다.
- 이 경로는 실행 유형 B(상용 SW가 PLC 쓰기를 대신하는 경우)에도 그대로 쓴다: 상용 SW의 OPC UA 쪽에 쓰는 명령 링크를 둔다.

### 6.6 실행 유형 D: 타 시스템 연계 가상 엣지 [설계]

- 대상: RabbitMQ로 받아 InfluxDB에 적재하는 사내 타 IoT 시스템. 기존 수집 경로는 바꾸지 않는다.
- 구조: 타 시스템 교환기 → **IREX 전용 연계 큐** `irex.{site}.{source_system}` → 연계 커넥터 → C02 → C03 → 사이트 브로커. 허브(C07 이후)는 변경 0.

| 항목 | 규칙 |
|---|---|
| 연계 큐 | classic·durable, `x-single-active-consumer`, 한도(바이트·건수) + `overflow=drop-head`. `reject-publish`·DLX 금지 |
| 권한 | configure `^$`, write `^$`, read `^irex\.{site}\.` → 기존 큐 소비 불가 |
| ack 시점 | 로컬 버스 PUBACK(= C03 저널 커밋) 이후 |
| 결손 보정 | 큐 한도 초과분만 InfluxDB에서 조회(야간, 장치 1대 × 1시간 창, 동시 1건) |
| 배치 | RabbitMQ가 L4에 있으면 가상 엣지는 L3.5. L2 → L4 직접 연결 금지 |
| 사이징 | 가상 엣지 1대당 장치 500대, 태그 5,000개, 2,000건/s. VM 4 vCPU / 8GB / 128GB |
| 운영 전환 조건 | D01(전후 24시간 비교), D02(큐 한도 동작), D12(정책 검수) 통과 |

- 보호 우선 이유: 연계 큐 적체로 RabbitMQ 메모리·디스크 알람이 나면 클러스터 전체 발행이 막혀 타 시스템의 기존 적재가 멈춘다.
- 대안인 Kafka 직행은 타 시스템이 IT망 서버이고 대량일 때만 검토한다.
- LoRa는 LMS가 MQTT로 전송하는 구조다. LMS 브로커를 직접 구독하면 `lora` 드라이버 팩, RabbitMQ 경유면 D형으로 본다. 어느 쪽인지는 미결(O-13).

### 6.7 엣지 연산 [제안]

| 방식 | 구성 | 적용 |
|---|---|---|
| 엣지 분석 앱 (C21) | 로컬 버스의 가상 장치로 결과를 `local/v1/raw`에 발행. C03 변경 0 | 경량 추론 |
| 분석 전용 엣지 | GPU 호스트를 표준 엣지와 병렬로 둠 | 모델 갱신이 잦고 부하가 큰 경우 |
| 전단 엣지 | 벤더 장비를 표준 엣지의 "장치"로 취급. 표준 엣지 C01이 클라이언트로 pull | 벤더 폐쇄 장비, 모델 갱신이 드문 경우 |

- AI 출력은 PLC 쓰기 경로를 갖지 않는다. 제어가 필요하면 허브 C10에 `iiot:ai:propose`로 제안하고, 명령은 항상 승인 대기로 만든다. (MUST)

### 6.8 이동 설비 [제안, 미결 O-14]

- 검토 중인 구도: 엣지 노드는 고정, 용접로봇이 이동하며 작업.

| 안 | PLC 위치 | `device_id` 의미 | 장점 | 단점 |
|---|---|---|---|---|
| 1 | 고정 (작업 위치) | 작업 스테이션 | 엣지 설정·네트워크 고정 | 로봇이 바뀌면 같은 `device_id`의 자산 바인딩이 시간대별로 달라짐 |
| 2 | 로봇에 탑재 | 로봇 | 자산과 1:1, 이력 연속 | 이동 때마다 접속 엣지가 바뀜. 무선·재등록·`edge_node_id` 변경 처리 필요 |

- 플랫폼 관점 권고: 장비 키와 자산 키는 이미 분리돼 있다. 안 1이면 `metric_binding`의 유효기간(`valid_from`·`valid_to`)으로 "이 시간대에 이 스테이션에 있던 로봇"을 표현하고, 안 2면 장치가 여러 엣지에 순차 접속하는 것을 허용하는 규칙이 추가로 필요하다. 계약 변경 폭은 안 1이 작다.

### 6.9 엣지 CLI 대시보드와 수동 조작 [구현]

- 구현 현황 (v2.4): `iiot-agent ui [--once]`, `sync [--check] [--retry-failed]`, `renew [--if-due] [--rekey]`, 잠금 `/run/iiot/agent.lock`(CLI 30초 대기 → 종료 23), 감사 기록 `/var/log/iiot-agent-audit.log` → `_sys/last_local_op`, C20 갱신 1시간 3회 제한(종료 24), 상태 파일 `edge-status.json`(C05, 5초)을 C15 수용 시험(S2-25–S2-34)과 엣지 쌍에서 확인했다. 실제 터미널 키 조작은 단위 시험(`TestNavigation`)으로만 봤다. 컨테이너 재시작 키(2027-01-01 화면 개편 뒤 `r`, 그전 `x`)는 root에서만, 이름 입력으로 확인한다. 개편에서 화면에 들어온 롤백(`b`)과 로컬 명령 스위치 전환(`t`)도 root에서만 되고 CLI와 같은 규칙(스위치는 원격 세션 거부)을 따른다 (O-24 구현으로 정함). `localbus` 지표(접속 수·큐·폐기)는 상태 파일에 없어 "정보 없음"으로 둔다.

- 엣지 PC에 들어가 `iiot-agent ui`를 실행하면 전체 화면 관리 화면(대시보드)이 뜬다. C15 바이너리에 들어 있고 별도 설치물이 없다. 2027-01-01에 화면을 새로 짰다: 영역 전환(Tab)을 없애고 홈을 에이전트·호스트·컨테이너·이벤트 구역으로 나눴으며, 롤백·명령 스위치·저널 화면·한국어/English 전환을 넣었다.

| 구역 | 보여 주는 것 | 출처 |
|---|---|---|
| 머리줄 | 화면 이름, 엣지 ID @ 사이트, 에이전트 버전, 시각 | `agent.yaml`, 인증서 |
| 에이전트 | 상태(`RUNNING`·`DEGRADED` 등), 데몬 실행 여부(`systemd`·`process`), 릴리스·설정 다이제스트·링, 인증서 잔여일, 동기화(마지막 결과·다음 자동·주기), 마지막 적용, 저널(상태·브로커·미전송·버림), 레지스트리·RA | `state.json`, `/proc`, 인증서 파일, `edge-status.json`, `agent.yaml` |
| 호스트 | CPU·메모리·디스크·저널 파티션 사용률, 시각 차이, Docker 버전, 지표 나이 | `host-metrics.json` |
| 컨테이너 | 서비스별 상태·헬스·재시작 횟수, 수집 서비스가 맡은 설비(끊김 표시) | Docker, `edge-status.json`, 엣지 설정 |
| 이벤트 | 화면이 떠 있는 동안의 변화: 화면에서 한 조작과 그 에이전트 로그, 상태·컨테이너·동기화·적용·인증서·저널·브로커·설비 연결·명령 스위치 변화 | 2초마다 직전 값과 비교 |

| 키 | 동작 |
|---|---|
| ↑ ↓ / Enter / Esc | 컨테이너 선택 / 선택한 컨테이너 상세 / 뒤로 |
| `s` | 동기화 화면(현재 조합, 직전 릴리스, 실패·거부, 최근 10회). 그 안의 `s`가 지금 동기화(확인 후 실행, 단계별 진행 표시) |
| `b` | 직전 릴리스로 롤백 (root만, 확인 후 실행) |
| `n` | 인증서 화면. 그 안의 `r`이 지금 갱신 (root만, 확인 후 실행) |
| `r` | 선택한 컨테이너 재시작 (root만, 컨테이너 이름 입력. `cmd`는 경고 한 번 더) |
| `u` / `c` | 저널·업링크 화면 / 명령 화면(로컬 스위치, 처리 현황, 명령 링크. `t`로 스위치 전환: root만, 원격 세션 거부) |
| `l` / `a` / `d` | 선택한 컨테이너 로그 / 에이전트 로그 / 진단 파일 만들기 |
| `L` | 한국어 ↔ English (`--lang en`, `IIOT_UI_LANG`) |
| `?` / `q` | 도움말 / 끝내기 |

- 상세 화면: 컨테이너(이미지, 헬스 이력, 자원 사용, 서비스별 지표, 수집 컨테이너는 설비별 연결·태그 품질·엔드포인트·최근 사유, 최근 로그, 재시작), 동기화, 인증서, 저널·업링크, 명령.

| 원칙 | 수준 |
|---|---|
| C15는 컨테이너 내부망에 붙지 않는다. 수집·저널 상태는 C05가 `/run/iiot/status/edge-status.json`에 5초마다 써 주는 것을 읽는다 | MUST |
| 상태 파일이 15초 넘게 갱신되지 않으면 값 대신 "상태 정보 지연"을 표시한다. 오래된 값을 정상처럼 보여 주지 않는다 | MUST |
| 조회가 기본이다. 변경 조작(동기화, 롤백, 갱신, 컨테이너 재시작, 로컬 명령 스위치)은 root에서만 되고 확인을 받고 로컬 감사 기록에 남긴다 | MUST |
| 수동 실행과 자동 주기는 잠금 하나를 같이 쓴다. 겹치면 수동 쪽이 기다렸다가 실행하거나 "진행 중"으로 끝낸다 | MUST |
| 수동 동기화가 끝나면 자동 주기는 그 시점부터 다시 5분을 센다 | SHOULD |
| 수동 갱신은 잔여일과 무관하게 즉시 한다. C20은 엣지당 갱신을 1시간 3회로 제한한다 | MUST |
| 터미널이 아닌 곳에서는 `--once`로 같은 내용을 글자로 한 번 출력한다 | SHOULD |

- 수동 동기화·갱신은 **엣지 CLI에서만** 한다. 사이트 콘솔 원격 실행은 넣지 않는다. 콘솔에서 바꾼 내용은 엣지에서 `s`를 누르거나 최대 5분을 기다리면 반영된다.
- 자동 주기의 기준: 다음 자동 동기화 = 마지막 동기화(수동 포함) 종료 시각 + 동기화 간격. 데몬은 `state.json`의 `lastSyncEndTs`로 수동 동기화를 알아챈다. `renew`는 잔여일과 무관하게 즉시, 데몬은 `--if-due`(잔여 30일 이하) 방식이다 (X13 해소).

---

## 7. 사이트 (DMZ)

### 7.1 브로커 리스너 (`emqx.conf.tmpl`)

| 리스너 | 포트 | 인증 | zone 설정 | 용도 |
|---|---|---|---|---|
| `ssl.edge` | 8883 | mTLS, CN = 사용자명 | `max_connections` 10000, `max_conn_rate` 10/s, `messages_rate` 2000/s | 엣지 C03 |
| `ssl.bridge` | 8884 | mTLS | `max_mqueue_len` 200000, `max_inflight` 1024, `force_shutdown` 힙 512MB·mailbox 300000 | 사이트 안 서비스: 브리지(`bridge-{site}`), 사이트 콘솔(`site-console-{site}`, 읽기 전용 구독·설정 어긋남 검사), 예외 어댑터(`ext-adapter-{site}`) |
| `ssl.ext` | 8885 | TLS + 내장 DB 계정(`ext-` 접두어) | mountpoint `ext/v1/${username}/`, 패킷 64KB, 100/s | 일반 MQTT 장치 (예외) |

- 기본 리스너(tcp·ws·wss·ssl default)는 모두 끈다.
- 8884는 사이트 스택 안에서만 쓴다. 운영 설치(`--dev` 없음)는 8884와 EMQX 대시보드 18083을 호스트에 게시하지 않는다 (§11.7). 개발 설치는 시험용으로 게시한다.
- 전역: `max_packet_size` 256KB, `session_expiry_interval` 2h, 권한 `no_match = deny`, `deny_action = ignore`.
- 브로커는 분기점이지 저장소가 아니다. 브리지 zone의 큐 200,000건은 복구 버스트 흡수용이다. 데이터 보관은 엣지 저널과 Kafka가 한다.

### 7.2 ACL (`acl.conf.tmpl`, 위에서부터 첫 일치 적용)

| 순서 | 주체 | 규칙 |
|---|---|---|
| 1 | 전원 | `spBv1.0/+/DCMD/#` 전부 거부 |
| 2 | `bridge-{site}` | 발행: `spBv1.0/STATE/bridge-{site}`, `spBv1.0/{site}/NCMD/+`, `iiot/v1/{site}/+/cmd/req`, `…/shadow/desired`, `…/data/ack`(v2.2). 구독: `spBv1.0/{site}/#`, `…/cmd/ack`, `…/shadow/reported` |
| 3 | `site-console-{site}` | 구독만: `spBv1.0/{site}/#`, `spBv1.0/STATE/#`, `site-console/authz/deny` |
| 4 | `ext-adapter-{site}` | 구독: `ext/v1/#`, 브리지 STATE. 발행: 등록된 가상 엣지별 규칙(콘솔이 생성) |
| 5 | `ext-*` 계정 | 발행만 허용, 구독 불가 |
| 6 | 엣지 (8883) | 자기 `${grp}`·`${edge}` 범위만. 발행: NBIRTH·NDATA·NDEATH, DBIRTH·DDATA·DDEATH, `cmd/ack`, `shadow/reported`. 구독: 브리지 STATE, NCMD, `cmd/req`, `shadow/desired`, `data/ack`(v2.2) |
| 7 | 그 외 | 거부 |

- DCMD를 막는 이유: Sparkplug를 지원하는 상용 엣지 SW가 DCMD를 받아 PLC에 직접 쓰면 서명 검증(G4)을 우회한다.
- NDEATH는 Will이어도 엣지 자신의 발행 권한으로 검사되므로 발행 규칙에 넣는다.

### 7.3 브리지 (C07)

| 방향 | 입력 | 출력 | 비고 |
|---|---|---|---|
| 상향 | `DBIRTH`, `DDATA` | `iiot.raw.{site}` | 바이트 원본. DDATA의 MQTT 5 User Property `jid`·`tier`를 Kafka 헤더로 옮김 |
| 하향 (B02) | Kafka 적재 확인(`acks=all`)된 DDATA의 `jid` | `iiot/v1/{G}/{E}/data/ack` (QoS 1) | 1초 또는 1,000건마다 병합, 백필 허가(`backfill.allowed`, `maxKBps`) 포함 |
| 상향 | `NBIRTH`, `DBIRTH` | `iiot.device.birth.{site}` (compact) | C09의 alias 복원용 |
| 상향 | `NBIRTH`·`NDEATH`·`DBIRTH`·`DDEATH` | `iiot.device.lifecycle` | JSON |
| 상향 | `NDATA _sys/*` | `iiot.device.health` | alias를 이름으로 복원한 JSON |
| 상향 | `cmd/ack`, `shadow/reported` | `iiot.cmd.result`, `iiot.device.shadow.reported` | 원본 |
| 하향 | `iiot.cmd.request.{site}` | `…/cmd/req` | PUBACK 뒤 오프셋 커밋 |
| 하향 | `iiot.device.shadow.desired.{site}` | `…/shadow/desired` | retain |

- Primary Host 역할: `spBv1.0/STATE/bridge-{G}`, QoS 1, retain, `{"online":…,"timestamp":…}`. 접속 시 Will(offline) 설정.
- Kafka 장애: produce 성공이 `kafkaOfflineAfterMs`(5000) 넘게 없으면 STATE offline, 10초 연속 성공하면 online. 엣지는 offline을 보고 저널에만 쓴다.
- seq 누락 → NCMD Rebirth, 엣지별 60초에 1회로 제한.
- 하향 대상 판별 순서: Kafka 헤더 → JWS `target` → 레코드 key. 다른 사이트 대상은 버리고 이벤트로 남긴다.
- B02 (v2.2) [부분]: BIRTH 없이 온 `jid` 있는 DDATA는 Kafka로 보내지도 ack하지도 않고 재정렬 대기 5초 뒤 Rebirth를 요청한다. 백필 허가는 사이트 동시 10대, 엣지당 256KB/s(발행 지연 p95 200ms 미만이면 1MB/s), 실시간 지연 p95 1초 이상이면 신규 허가 중단. "백필이 필요한 엣지"의 판정(헬스 `journal_unsent`, 최근 `tier=backfill` 트래픽)은 구현이 정했다 (O-26). `jid` 없는 DDATA(N-1 엣지)는 예전처럼 처리한다. 브리지 단위 시험과 HA 스모크(`data/ack` 수신)까지 확인, netem 혼잡 시험(F12)은 미실행.

### 7.4 브리지 이중화

| 환경 | 방식 | 상태 |
|---|---|---|
| Kubernetes | active-standby, Lease 리더 선출. 액티브만 구독·STATE 발행 | [설계] `LeaderElector`는 인터페이스와 "항상 리더" 구현뿐이고 Lease 구현은 없다. `bridge.ha.mode=k8s`는 기동 때 거부한다 |
| Docker Compose | Kafka 컨슈머 그룹 리더 선출. 토픽 `iiot.bridge.leader.{site}`(파티션 1), 그룹 `bridge-{site}-leader`, `session.timeout.ms=10000`, `heartbeat.interval.ms=3000`, `max.poll.interval.ms=15000`, `CooperativeStickyAssignor` | [구현] `site.yaml` `bridge.instances: 2`(`bridge` + `bridge-b`). HA 스모크 19/19: 액티브 강제 종료 뒤 14.4초에 전환, `POST /admin/failover` 202 → 7.7초. **개발·통합 기본값은 1개** (`IIOT_BRIDGE_INSTANCES=2`로 켬) |
| 처리량 초과 시 | `group_id`를 나눠 브리지를 여러 쌍으로 분할 + 교차 standby | [제안] |

- active-active 공유 구독은 쓰지 않는다. Sparkplug `seq` 검증은 엣지 노드별 메시지가 한 인스턴스에 순서대로 들어와야 한다.
- 이중 액티브 방지 [구현]: 리더를 잃으면(배정 회수, 하트비트 7초 초과 단절, failover) 즉시 MQTT를 끊고, 두 인스턴스가 같은 Client ID `bridge-{site}`를 써서 브로커가 한쪽을 밀어낸다. 정상 DISCONNECT라 Will은 나가지 않고 새 액티브가 더 새로운 timestamp로 online을 발행한다.
- 스탠바이는 `iiot.device.birth.{site}`를 그룹 없이 읽어 BIRTH 캐시를 미리 채운다 [구현]. 확인 집합(`data/ack`)과 백필 허가는 넘기지 않는다 (엣지가 시간 초과 뒤 재전송).
- 남은 것: 사이트 콘솔 API가 `http://bridge:8081` 하나만 보므로 2개 구성에서 `bridge`가 스탠바이면 D6 화면이 스탠바이 상태를 보여 준다 (§15 X21). 이중화 상태로 전체 `smoke.sh`는 돌리지 않았다.

### 7.5 사이징 [제안, 실측 전]

| 항목 | 산정 |
|---|---|
| 연결 수 | 엣지 수 + C형 설비 수 + 브리지 1. 예: 46 → 단일 노드 기준 약 50 |
| 처리량 | 최악 약 1,100 msg/s (수신·전달 각각, 약 100Mbps). 설계 상한 약 10,000 msg/s |
| 병목 | 브로커가 아니라 회선 대역과 브리지 단일 인스턴스 |
| 노드 수 | 엣지 50대 미만 단일 노드, 이상이면 3노드 |
| 라이선스 산정치 | 사이트당 세션 약 50, TPS 약 2,200 (수신 + 발신 합산) |

- EMQX는 5.9.0부터 BSL 1.1이다. 2노드 이상 클러스터는 라이선스가 필요하다. 개발 코드는 5.8.3 오픈소스에 맞춰져 있어 Enterprise 기능은 설정 주석으로만 남아 있다.
- RabbitMQ MQTT 플러그인 대체는 권하지 않는다: 공유 구독 미지원, retained가 노드 로컬, 메모리 알람 시 사이트 전체 발행 차단.
- 그룹사 간 라이선스 이용 범위는 법무 확인이 필요하다 (O-06).

### 7.6 C20 인증서 등록 프록시

| 경로 | 인증 | 동작 |
|---|---|---|
| `GET /.well-known/est/cacerts` | — | CA 인증서 |
| `POST …/simpleenroll` | Bearer 1회용 토큰 | 신규 발급 |
| `POST …/simplereenroll` | 기존 인증서 mTLS | 갱신. 접속 금지(`edge_ban`) 중인 엣지는 403 (§11.6) |

- 검사 순서 (`simpleenroll`): 토큰(401) → CSR CN = 토큰의 엣지(403) → 기존 유효 인증서(409) → 발급. `simplereenroll`: 제시한 인증서의 폐기 여부(403) → 엣지 접속 금지 여부(403, `cert_event`에 `BANNED`) → 횟수 제한(429) → 발급. PKI 장애는 503 + `Retry-After: 300`, 토큰 미소모.
- 키는 ECDSA P-256만 받는다. 유효기간 365일.
- 갱신 횟수 제한 (v2.2) [구현]: 엣지당 `simplereenroll` 성공이 최근 1시간(구르는 창)에 3회면 4번째는 429 + `Retry-After`. 토큰 사용 기록(`token_id`, CSR 공개키 지문, 출발지 IP)을 `cert_event`에 남긴다. 다중 인스턴스 경합은 고려하지 않았다.
- C20은 발급 권한이 없는 중계자다. `ra.mode: pki`의 PKI API는 가정한 REST 계약이며 미검증이다. 등록값·토큰은 사이트 콘솔 DB를 직접 읽는다 (`Registry` 인터페이스 뒤, C11 REST로 바꿀 자리 있음).

### 7.7 사이트 콘솔

- 화면 D1–D11: 설치 점검(마법사 6단계), 엣지 목록·상세(메시지 흐름 추적, 등록 대기·등록 코드·재발급·폐기), 브로커(설정 어긋남·retained·세션 큐·한도), 브리지, 인증서, 배포, 레지스트리 미러, 예외 소스, 경보·감사, D11 팩 카탈로그(수집 드라이버·명령 링크 탭, 서명·종류·스키마 표). 화면은 빌드·타입 검사까지만 했고 브라우저 조작은 미확인이다.
- 엣지 설정은 `iiot/v2`만 게시한다. 검증은 `EdgeConfigValidator.check(yaml, edge, catalog)`이고 catalog는 미러에 있는 팩의 `schema/connector.schema.json`이다 (S4-26). 계약 1.x 때 저장한 설정은 읽히지만 게시를 거부하고 "2.0으로 변환"을 안내한다 (S4-27). [구현]
- 같은 기능을 `iiot-site edge …`·`iiot-site cmdlink list|show` 명령으로도 한다 (콘솔 REST를 감쌈). [구현]
- `site.yaml`이 설정 원본이다. 브로커를 제품 대시보드에서 직접 바꾸면 "설정 어긋남" 경보로 잡고 되돌린다.
- 역할 `viewer` < `operator` < `admin`. `/api/**`의 GET이 아닌 요청을 감사 기록한다 (역할 부족으로 거부된 시도도 실패로 남는다). 로그인·로그아웃은 `LOGIN`·`LOGOUT`으로 남긴다. 예외는 둘이다: 상태를 바꾸지 않는 `…/config/validate`, 서비스 간 호출 `/api/internal/**`.
- 이미 있는 엣지 ID를 다시 등록하면 409다. 예외 소스(ext)를 `중지`하면 그 계정을 EMQX `banned`(username)로 막고 붙어 있는 세션을 끊는다. `다시 사용`하면 금지를 푼다. D1·D2의 구성요소 버전은 빌드 정보에서 읽는다 (P4 2.0.0, 옛 이미지는 `-`).
- 간이 레지스트리가 C11 역할(엣지 등록, 토큰, 엣지 설정 게시)을 계속 한다. 허브 C11(`l4-it/hub-services/c11-registry`)에 같은 열의 테이블과 C20 `Registry` 모양의 REST가 생겼지만, 원본 이관은 하지 않았다 (O-09).

---

## 8. 사업부 IT

### 8.1 Kafka 클러스터

| 항목 | 단일 노드 (개발 기본) | 3노드 |
|---|---|---|
| 구성 | KRaft 겸용 노드 1 | KRaft 겸용 노드 3 |
| RF / min.insync | 1 / 1 | 3 / 2 |
| 리스너 | CLIENT 9093, INTERNAL 9092, CONTROLLER 9094. 모두 SSL + mTLS | 같음 |
| 인가 | StandardAuthorizer, 기본 거부, 토픽 자동 생성 끔 | 같음 |
| 주체 | 인증서 CN (예: `User:bridge-HHI-D01-P03`) | 같음 |

- 운영 목표는 컨트롤러 3 + 브로커 3 이상 분리 구성이다. 코드의 3노드는 겸용 노드다.
- 프로듀서 공통: `acks=all`, idempotence, lz4.

### 8.2 토픽 카탈로그 (`catalog/topics.yaml`이 원본)

| 구분 | 토픽 | 키 | 파티션 | 보존 | 정리 | 생산 → 소비 |
|---|---|---|---|---|---|---|
| 사이트별 | `iiot.raw.{site}` | `edgeNodeId/deviceId` | 12 | 7일 | delete | C07, C08 → C09 |
| 사이트별 | `iiot.device.birth.{site}` | `edgeNodeId[/deviceId]` | 6 | — | compact | C07 → C09 |
| 사이트별 | `iiot.std.{site}` | `assetId` | 12 | 30일 | delete | C09 → C14, C16, C18 |
| 사이트별 | `iiot.unmapped.{site}` | 원본 키 | 6 | 30일 | delete | C09 → C09 재처리 |
| 사이트별 | `iiot.dlq.{site}` | 원본 키 | 3 | 14일 | delete | C09 → 운영 |
| 사이트별 | `iiot.cmd.request.{site}` | `deviceId` | 3 | 1일 | delete | C10 → C07 |
| 사이트별 | `iiot.device.shadow.desired.{site}` | `edgeNodeId` | 3 | — | compact | C11 → C07 |
| 사이트별 | `iiot.bridge.leader.{site}` (v2.2) | — | 1 | 1시간 | delete | C07 ↔ C07 (리더 선출) |
| 공용 | `iiot.device.lifecycle` | `edgeNodeId[/deviceId]` | 6 | 7일 | delete | C07 → C12 |
| 공용 | `iiot.device.health` | `edgeNodeId` | 6 | 7일 | delete | C07 → C12 |
| 공용 | `iiot.device.state` | `{site}/{edgeNodeId}[/{deviceId}]` (공용 토픽이라 사이트를 키에 넣는다) | 6 | — | compact | C12 → C10, C16 |
| 공용 | `iiot.device.shadow.reported` | `edgeNodeId` | 6 | — | compact | C07 → C11 |
| 공용 | `iiot.cmd.result` | `commandId` | 6 | 30일 | delete | C07 → C10 |
| 공용 | `iiot.cmd.audit` | `commandId` | 6 | 365일 | delete | C10 → 감사 싱크 |
| 공용 | `iiot.uns.state` | UNS 경로 | 12 | — | compact | C16 → C16 복구 |
| 공용 | `iiot.registry.change` | 테이블 + PK | 3 | 7일 | delete | C13 → C09, C16, C18 |

- 공용 8개는 설치 때, 사이트별 8개(v2.2부터 리더 토픽 포함)는 사이트 온보딩 때 만든다. MQTT 토픽은 만들 필요가 없다.
- `iiot.std.{site}` 값은 Protobuf `hd.iiot.std.v1.StdRecord`, 헤더 `contentType=application/x-protobuf;type=hd.iiot.std.v1.StdRecord`다 (허브 C09). 헤더가 없으면 1차 JSON(stub C09)으로 읽는다. `iiot.raw.{site}`에는 B02 헤더 `jid`·`tier`가 붙는다.
- 토픽은 손으로 만들지 않는다. 카탈로그 밖 토픽은 "차이"로 경보하고 승인 후에만 지운다.

### 8.3 ACL 카탈로그 (`catalog/acls.yaml`)

| 주체 | 권한 |
|---|---|
| `bridge-{site}` | 쓰기: `iiot.raw.{site}`, `iiot.device.birth.{site}`, lifecycle, health, `iiot.cmd.result`, `shadow.reported`, `iiot.bridge.leader.{site}`. 읽기: `iiot.cmd.request.{site}`, `shadow.desired.{site}`, `iiot.bridge.leader.{site}`. 그룹 `bridge-{site}`, `bridge-{site}-leader` |
| `c09-ingest` | 읽기: `iiot.raw.*`, `iiot.device.birth.*`, `iiot.registry.change`, `iiot.unmapped.*`(재처리). 쓰기: `iiot.std.*`, `iiot.unmapped.*`, `iiot.dlq.*`. 그룹 `c09-*` |
| `c11-registry` (v2.2) | 쓰기: `iiot.device.shadow.desired.*`. 읽기: `iiot.device.shadow.reported`. 그룹 `c11-*` |
| `c12-state` (v2.2) | 쓰기: `iiot.device.state`. 읽기: lifecycle, health, `iiot.device.state`(재기동 복원). 그룹 `c12-*` |
| `c13-registry` (v2.2) | 쓰기: `iiot.registry.change` (유일한 생산자) |
| `c14-sink` (v2.2) | 읽기: `iiot.std.*`. 그룹 `c14-*` |
| `c10-command` | 쓰기: `iiot.cmd.request.*`(이 주체만), `iiot.cmd.audit`. 읽기: `iiot.cmd.result`, `iiot.device.state` |
| `kafka-console` | `iiot.*` 읽기 전용 |
| `kafka-console-maint` | `iiot.device.birth.*` 쓰기(폐기 엣지 키 정리), `iiot.dlq.*`·`iiot.unmapped.*` 삭제. 둘 다 콘솔 admin만 실행 |

- 운영 카탈로그에는 사람이 쓰는 쓰기 계정을 두지 않는다. 개발 계정(`dev-test`)은 덧씌움 파일에만 둔다.

### 8.4 사이트 온보딩

1. `iiot-kafka onboard {site} -o kafka-connection-{site}.json` 또는 `POST /api/sites`: 사이트별 토픽 8개 + `bridge-{site}` ACL 생성 (멱등). 접속 패키지의 `contractVer`는 `2.0`.
2. 접속 패키지(`site`, `bootstrapServers`, `principal`, `auth`, `topics`, `caCert`, `contractVer`)를 사이트 콘솔 D1 3단계에 올린다.
3. 사이트 스택 설치 → 마법사 6단계 통과.

- 사이트를 추가해도 사업부 허브의 코드·설정 변경은 0이다. 브로커·브리지 1세트만 배포한다.

### 8.5 소비 계층 (2차 이후)

| 구성 | 역할 | 현재 구현 (v2.5) | 상태 | 남은 것 |
|---|---|---|---|---|
| C09 | birth 토픽으로 alias 복원 → 계약 검증 → 자산 매핑 → `iiot.std` | `hub-services/c09-ingest`: alias 복원, 계약 위반만 DLQ(사유 코드), ts 시점 바인딩, 미매핑 → `iiot.unmapped`, 자동 재처리(바인딩 변경 `iiot.registry.change` → 그 원천의 `NO_BINDING`, 늦게 온 DBIRTH → 이 인스턴스가 표시해 둔 그 장치의 `NO_BIRTH` — 표시는 메모리에만, 장치 10,000개·1시간 한도), `is_historical`은 현재값 캐시 제외, at-least-once 커밋. 계약 위반은 레코드당 DLQ 1건(`sourceMetric`은 쉼표 목록, `dlqMetricCount`, `dlqReason`은 첫 위반). 값 없는 DBIRTH 메트릭은 std·unmapped 레코드를 만들지 않는다. 헤더 `contractVer`가 없는 레코드는 통과시킨다. birth·registry 토픽은 컨슈머 그룹 없이 전 파티션을 읽어(birth는 처음부터, registry는 끝에서 + 기동·재접속 때 C13 REST 적재) 인스턴스마다 alias 표를 온전히 갖는다 | [부분] 단위 15건 | Kafka 위 전 구간 실측, `raw → std` p95 500ms 측정, 다중 인스턴스의 재처리 중복 |
| C13 | `asset_node`(5단), `std_metric`, `uns_policy`, `aas_binding`, `metric_binding`(유효기간) | `hub-services/c13-registry`: PostgreSQL + Flyway, 유효기간 겹침 거부, 아웃박스 → `iiot.registry.change`, stub `bindings.yaml`을 초기 데이터로, `C13_READ_ONLY` 복제 모드 | [부분] 단위·DB 스모크 | 그룹 원본 → 사업부 복제 |
| C14 | 시계열 DB upsert, 키 `asset_id + metric_id + ts_ms` | `hub-services/c14-sink`: PostgreSQL `ON CONFLICT` upsert(TimescaleDB 선택), Protobuf·JSON 둘 다 읽음 | [부분] 단위(H2)·DB 스모크 | 시계열 DB 제품 결정 (O-10), 적재 실측 |
| C11 | 엣지 레지스트리·섀도 | `hub-services/c11-registry`: 콘솔과 같은 열의 테이블, 섀도 desired(아웃박스) → `iiot.device.shadow.desired.{site}`, reported 저장·`inSync` | [부분] 단위·DB 스모크 | 사이트 콘솔·C20에서 원본 이관 (O-09) |
| C12 | 장치 상태 | `hub-services/c12-state`: NDEATH(현재 bdSeq) 또는 180초 무수신 → OFFLINE, 헬스 기반 DEGRADED, 수동 MAINTENANCE, compact 토픽으로 재기동 복원. 상태 변경은 Kafka 발행이 확인된 뒤에 확정하고, 헬스가 다시 오면 엣지 사유와 무관하게 장치의 `HEALTH_TIMEOUT`을 푼다 | [부분] 단위 9건 | 계약 `DeviceState`(ONLINE·OFFLINE·STALE)와 형식 정합 (O-27) |
| C16 → C17 | UNS 경로 `{기업}/{사이트}/{구역}/{라인}/{자산}/{메트릭}`. 상태형은 retain, 10분 재발행, 30분 만료 | stub REST 노출 (경로는 C13 export) | [부분] stub | 읽기 전용 MQTT 브로커, `iiot.uns.state` |
| C18 → C19 | 현재값은 Submodel Property, 이력은 Time Series의 LinkedSegment로 시계열 DB 참조 | stub Shell·Submodel `OperationalData`·Property | [부분] stub | AAS 표준 API, 서버 제품 (O-11) |

- 허브 서비스는 개발용 HTTP Basic(설정 파일 사용자)과 조회 개방(`HUB_OPEN_READ=true`)으로 돈다. 화면은 없고 REST만 있다. 운영은 Keycloak OIDC.
- 통합 기동(`up.sh`)은 허브 서비스를 기본으로 띄우고 stub의 C09·C14를 끈다. `check.sh`의 UNS·AAS 확인은 `iiot.std`를 거치지만, 허브 서비스 자체의 수용 기준(B09)을 Kafka 위에서 측정하지는 않았다.

- UNS는 Sparkplug 토픽으로 표현하지 않는다. 허브가 `iiot.std`에서 만든다. 발행 주체는 C16뿐이고 소비자는 읽기만 한다.
- 메트릭별 보안 등급은 ACL로 강제할 수 없다. 등급은 토픽 루트로 나눈다 [제안].
- UNS와 AAS로는 명령을 받지 않는다.
- 그룹 복제(MirrorMaker 2): `iiot.std.*`, `iiot.device.state`만. `iiot.cmd.*`는 사업부 밖으로 내보내지 않는다. (MUST) [설계]

---

## 9. 흐름 보장

### 9.1 구간별 보관

| 멈춘 곳 | 보관하는 곳 | 한도 | 복구 |
|---|---|---|---|
| PLC ↔ C01 | — | — | 재연결 후 DBIRTH |
| C03 (재기동) | 로컬 버스 큐 | 10,000건, 약 120초분 | C15가 헬스 감시 후 재시작 |
| F1 단절, 브로커 장애 | 업링크 저널 | 72시간 | 10초 되감기 + REPLAY |
| 브리지 장애 | 업링크 저널 | 72시간 | STATE offline(Will) → standby 승격 30초 목표 (Compose 이중화 실측 14.4초, 이중화를 켰을 때만) |
| Kafka 장애 | 업링크 저널 | 72시간 | 브리지가 5초 뒤 STATE offline |
| C09 중단 | `iiot.raw` | 7일 | 오프셋 재개 |
| 바인딩 없음 | `iiot.unmapped` | 30일 | 등록 이벤트로 자동 재처리 |
| C14·C16·C18 중단 | `iiot.std` | 30일 | 오프셋 재개 |
| C17 장애 | `iiot.uns.state` | 무기한 | retained 재적재 |

### 9.2 업링크 저널 [구현]

| 항목 | 값 |
|---|---|
| 저장 | `/var/lib/iiot/buffer/seg-YYYYMMDDHH.db` (UTC 1시간당 1개), `cursor.db`(meta: jid 예약, bdSeq, 장치 정의, 누적 유실 수) |
| 행 번호 `jid` (v2.2) | 세그먼트를 넘어 단조 증가하는 64비트. `cursor.db`에 10,000 단위로 먼저 예약(이 쓰기만 `synchronous=FULL`), 재기동하면 남은 번호를 버림 (재사용 금지) |
| 행 상태 (v2.2) | 0 미송신, 1 송신·미확인, 2 확인, 3 송신 완료·확인 불필요(커서 방식, sys, birth·conn) |
| 설정 | SQLite WAL, `synchronous=NORMAL`, 1초 또는 500건마다 커밋. 로컬 버스 PUBACK은 커밋 뒤 (대기 50건 또는 100ms마다 추가 커밋) |
| 보존 | `retainHours` 72. 지난 세그먼트는 파일째 삭제. ack 방식이면 모든 행이 확인된 세그먼트도 삭제 |
| 가득 참 | 90%에서 `_sys/buffer_full_warn`, 95%(또는 개발용 한도) 초과 시 오래된 세그먼트부터 삭제, 지운 미송신·미확인 행을 `_sys/buffer_dropped_total`에 셈 |
| 원칙 | raw·birth·conn·sys를 항상 저널에 먼저 쓰고 송신기가 읽어 보낸다 |

| 상태 | 조건 | 동작 |
|---|---|---|
| `LIVE` | STATE online, 밀린 분량 없음 | 기록 후 즉시 전송 |
| `HOLD` | F1 단절, 브로커 장애, STATE offline | 기록만 |
| `REPLAY` | 복귀 후 밀린 분량 있음 | 커서 방식: 끊긴 시각 − 10초로 되감아 `is_historical=true`로 실시간 유입률 × 5 이하 전송. ack 방식: 미송신·미확인 행을 백필(`tier=backfill`), 브리지 허가 속도 우선 |
| `CONGESTED` (v2.2) | ack 방식에서 혼잡 단계 S1 이상 또는 송신 윈도우 포화 | 실시간은 1/N 샘플만, 나머지는 저널에 남아 백필 |

- 단절 경로(S3-04·S3-06·S3-08·S3-11)는 개발 모드 연기 시험으로 확인했다. 단, 그 연기 결과는 B02 변경 전 코드 기준이고 B02 뒤에는 단위 시험(`uplink` 48건)만 다시 돌렸다. 전원 차단(S3-09)과 72시간(S3-03)은 미실행.

### 9.3 혼잡 대응 (업링크 신뢰성 추가 명세) [부분] — 코드 있음, 단위 시험만

- v2.2(B02)에서 아래 요소를 C03·C07·Kafka 영역에 넣었다. 확인은 단위 시험(`JournalTest`·`AckFlowTest`·`FlowTest`, 브리지 `DataAckAggregator`·`BackfillGovernor`)과 HA 스모크의 `data/ack` 수신까지다. 혼잡 시나리오 F12–F20(`tc netem`, 브리지 정지, `kill -9`, 50대 백필)과 TCK 재통과는 돌리지 않았다. 따라서 "혼잡 시 유실 0"은 **미검증**이다.
- 엣지가 `data/ack`를 한 번도 받지 못하면 커서 방식(지금까지의 단절 대응)으로 동작하고, 받은 적이 있으면 ack 방식으로 바뀐다. ack 대상 송신 뒤 10분 무응답이면 커서 방식으로 돌아간다.

| 추가 요소 | 내용 | 상태 |
|---|---|---|
| `jid` | 저널 행 번호(엣지별 64비트 단조 증가). DDATA의 MQTT 5 User Property `jid`·`tier`로 실어 보냄. Kafka 헤더 `jid`·`tier` | [구현] (엣지 쌍에서 `iiot.raw` 헤더 확인) |
| 데이터 ack | 브리지가 Kafka 적재(`acks=all`) 완료한 `jid` 범위를 `iiot/v1/{G}/{E}/data/ack`(QoS 1)로 알림. 1초 또는 1,000건 주기. 분할 DDATA는 모든 조각 확인 뒤에만 ack | [부분] 단위·HA 스모크 |
| 삭제 기준 | 시간 경과 또는 "확인받은 행". 미확인 행은 `ackTimeout = min(300초, max(30초, p95 × 3))` 뒤 재전송 | [부분] 단위 |
| 샘플링 실시간 전송 | 모두 저널에 쓰고, 실시간으로는 1/N만 보냄. 나머지는 백필. S0 1/1 → S1 1/5 → S2 1/10 → S3 1/60. 송신 윈도우 미확인 2,000건 또는 8MB, 백필은 80%까지 | [부분] 단위 |
| 전송 등급 | 태그 그룹별 `realtime` / `deferred`, `alwaysLive`. Boolean·String·`quality` 변화와 DBIRTH 직후 첫 행은 즉시. 엣지 설정 `uplink` 블록 → C15가 `render/uplink.yaml` | [부분] 단위. 섀도 `config.uplink` 적용 경로는 없음 |
| 백필 허가 | 브리지가 사이트 단위로 조정. 동시 10대, 엣지당 256KB/s(여유 시 1MB/s) | [부분] 단위 |
| 확정 시각 | `_sys/journal_complete_until_ts`. 분석·학습 추출은 이 시각 이전만 | [부분] 지표만 |
| 유실 판정 도구 | `journal-inspect` jid 목록 내보내기 + `iiot-kafka testkit jid-check`(Kafka `jid` 헤더 대조) | [구현] 도구 (대규모 판정 미실행) |

- DDATA는 QoS 0을 유지한다. QoS 1로 올리면 ① Sparkplug 규정 위반으로 TCK 불합격, ② PUBACK은 브로커 수신까지만 보장, ③ 응답 대기 상한 때문에 처리량이 급감한다.
- 샘플링은 총량을 줄이지 않고 순서만 바꾼다. 평균 생성량이 평균 가용 대역보다 크면 RBE·데드밴드, `deferred` 재분류, 회선 증설로 푼다.

### 9.4 구현과 추가 명세의 정합 (v2.2에서 결정·반영)

v2.3까지 "결정 필요"였던 권고를 B02 구현에서 그대로 채택했다 (O-02 종결).

| 항목 | 추가 명세 v0.1 | 채택·구현 (v2.4) |
|---|---|---|
| 저널 구조 | 단일 테이블 + 행 상태 | 시간 세그먼트 유지 + 행 id = `jid` + 행 상태 열. 세그먼트 삭제 = "보존 시간 경과 **또는** 전 행 확인" [구현] |
| 커밋 | FULL, 100ms / 500건 | NORMAL, 1초 / 500건 유지. 로컬 버스 PUBACK을 커밋 뒤로 미뤄 재전달로 보완. jid 블록 예약만 FULL [구현] (정전 시험 미실행) |
| 재전송 속도 | 브리지 허가 속도 | 허가가 있으면 허가 우선(`maxKBps`), 없으면(N-1 브리지) 실시간 × 5, 하한 1건/초 [구현] |
| 브리지 큐 | 100,000 / 50,000 | 코드 값 200,000 / mailbox 300,000 유지 |
| 가득 참 | 90% 경보, 100% 삭제 | 90% `buffer_full_warn` + 95% 삭제 [구현] |
| 헬스 이름 | `journal_*`, `uplink_mode` 등 10종 | 기존 4종 유지 + `uplink_mode`, `sampling_divisor`, `journal_unacked`, `journal_unsent`, `journal_complete_until_ts`, `journal_resent`, `ack_rtt_p95_ms`, `localbus_dropped`, `buffer_full_warn` 추가 [구현] |

### 9.5 고주기 데이터 [제안]

- 예: UR RTDE 변수 50개 × 500Hz. 다운샘플링 없이 저널에 넣으면 저널 부하·SSD 수명·백필 상한·Kafka 보존 용량 모두 현재 사양을 넘는다.

| 안 | 내용 |
|---|---|
| A | 1초분을 한 행으로 묶어 저장 |
| B | 이벤트 구간만 원본 보존, 평시는 다운샘플 |
| C | 저널 밖 파일 경로(오브젝트 저장)로 분리 |
| D | 전용 엣지로 전량 저널 |

- 선택 전에 500Hz 원본의 실제 사용처(용접 품질 AI, 충돌 분석 등)를 먼저 확인한다.

### 9.6 시각

- NTP로 충분하다. 수집 주기 1초, 명령 TTL 10초 기준이다. 엣지 시각 오차 100ms 초과는 경보.
- PTP는 kHz급 샘플링이나 1ms 미만 이벤트 순서 분석이 생길 때만 검토한다. 그 경우 그랜드마스터는 DMZ가 아니라 라인 네트워크에 둔다. [제안]

---

## 10. 제어 평면

### 10.1 안전 게이트

| 게이트 | 위치 | 검증 | 상태 |
|---|---|---|---|
| G1 인증·인가 | C10 | Keycloak 토큰, 사이트별 scope, 사람·시스템·AI 구분 | [설계] |
| G2 정책 | C10 + OPA | 화이트리스트, 범위, 변화율(±10%), 빈도(5초 1회), 설비 상태, 킬 스위치, 승인 수 | [설계] |
| G3 서명·발행 | C10 + KMS/HSM | Ed25519 JWS, TTL 10초 | [부분] 개발 키 서명 도구 (`iiot-kafka testkit cmd-pub --dev`, 사이트 스텁) |
| G4 엣지 검증 | C04 | 서명·`kid`, 대상 ID, 만료, 중복, 로컬 스위치, 로컬 화이트리스트, 사전조건 (사전조건 현재값은 로컬 버스 최근값 → 없거나 수집 주기 × 2보다 오래되면 명령 링크로 PLC 재읽기, B16 D-9) | [구현] |
| G5 PLC 인터록 | PLC | 명령 전용 영역, 사전 정의 명령 코드 | [구현] 시뮬레이터 (opcua·modbus·demo 프로토콜 서버 공통) |

- 엣지는 설정값 레지스터에 직접 쓰지 않는다. 명령 전용 영역(오프셋 +0–+12)에 사전 정의 명령 코드로 요청한다. (MUST)
- 위험 등급: L1 자동, L2 1인 승인 + 사전조건, L3 2인 승인. E-stop·안전 PLC 기능은 원격 금지.
- 엣지 로컬 스위치(`/etc/iiot/local/cmd-switch`가 `enabled`일 때만 켜짐)는 현장 조작으로만 바꾼다.
- 명령 서명 신뢰 키는 공통 배포 번들로만 바꾼다. 섀도로 바꿀 수 없다.
- PLC 쓰기는 C04 안의 명령 링크만 한다. 프로토콜이 늘어도 판정 주체(C04)와 핸드셰이크 규칙은 바뀌지 않고, 링크는 필드 I/O만 한다 (§6.5.2, v2.3).

### 10.2 결과 결정성 보완 [제안] (제어 평면 보완 스펙 v0.1)

- 전달 시간은 비결정으로 둔다. 보장 대상은 **결과**다.

| 속성 | 기준 |
|---|---|
| 종결 상한 | 모든 명령은 `issuedAt` + 20초 안에 최종 상태 또는 `INDETERMINATE`로 확정 |
| 최대 1회 실행 | 명령 1건은 PLC에 최대 1회 적용 |
| 기록 = 실제 | 허브 기록과 PLC 반영 여부가 일치 |
| 장치별 순서 | PLC당 직렬 실행 (코드에 이미 있음) |

- 보완 주제: 기한 분리(`deliverBy`·`expiresAt`·`doneTimeout`), 시계 오차 사유 코드, G2 입력의 신선도 상한(`is_historical` 값 제외), 킬 스위치 효력 상한, 발송 후 취소(`cmd/cancel`, 엣지 단독 판정).
- 발송 후 취소는 TTL 10초에서는 효용이 낮아 넣지 않는 쪽을 권한다. 실행 후에는 보상 명령(이전 값으로 되돌리는 새 명령)을 쓴다.
- 계약 변경이 따르는 항목은 C10 착수 전에 스펙 00에 반영한다.

---

## 11. 네트워크·보안

### 11.1 플로우

| # | 출발 | 목적지 | 포트 | 용도 | 상태 |
|---|---|---|---|---|---|
| F1 | 엣지 C03 | 사이트 브로커 | 8883/TCP mTLS | 데이터·명령·관리 | [구현] |
| F2 | 엣지 호스트 | 사이트 NTP | 123/UDP | 시각 동기 | [설계] |
| F3 | 엣지 C15 | 레지스트리 미러 | 443/TCP (개발 5000 평문) | 번들·이미지 pull | [구현] |
| F4 | 브리지 | 사업부 Kafka | 9093/TCP mTLS | 상향 produce, 하향 poll | [구현] |
| F5 | 브리지 | 스키마 레지스트리 | 443/TCP | 스키마 조회 | [설계] |
| F6 | 레지스트리 미러 | 그룹 Harbor | 443/TCP | 복제(pull) | [설계] |
| F8 | 예외 어댑터 | 예외 설비 | 설비별 | 엣지를 둘 수 없는 설비. 기간 한정 예외 | [설계] |
| F10 | 엣지 호스트 | 사이트 로그 수집기 | 제품별 | 로그 | [설계] |
| F11 | 엣지 C15 | C20 | 8443/TCP | 인증서 발급·갱신 (EST) | [구현] |
| F12 | C20 | 사내 PKI | 443/TCP | CSR 중계 | [부분] 가정한 REST 계약, 미검증 |
| F13 | 일반 MQTT 장치 | 브로커 `ext` 리스너 | 8885/TCP TLS | 비-Sparkplug 수용 (예외) | [구현] |
| F14 | 엣지 호스트 | 사이트 패키지 미러 | 443/TCP | C15 자체·OS 패키지 갱신 | [제안] |
| F-D1–D3 | 가상 엣지 | 타 시스템 RabbitMQ 5671·15671, InfluxDB 8086 | TLS | 연계 큐 소비, 큐 깊이 조회, 결손 보정 | [설계] |

- IT → OT 인바운드 포트는 0개다. F8과 F-D 계열은 예외 승인 절차를 거친 건만 연다.
- 엣지 호스트 INPUT은 기본 거부이고, 컨테이너 egress는 DOCKER-USER 체인에서 네트워크별 목적지로 제한한다. [설계] 골든 이미지 레시피에 `nftables.conf`만 있고, 드라이버·명령 링크의 egress 선언(장치 주소 ∩ 팩 `egress`)을 규칙으로 만드는 코드는 없다 (X19). `preflight`는 INPUT 정책·LISTEN 포트를 최선 노력으로 점검만 한다.

### 11.2 인증 주체

| 주체 | 수단 | 운영 | 개발 대체 |
|---|---|---|---|
| C03 → 브로커 | X.509 mTLS, CN = `edge_node_id` | 키는 TPM | PEM 파일 (`--dev`) |
| C15 → C20 | 최초 등록 코드 → 1회용 토큰 + TLS, 갱신은 mTLS | 사내 PKI | 개발 CA |
| C15 → 레지스트리 | 엣지 인증서 mTLS 또는 로봇 계정 | Harbor | `registry:2` 익명·Basic |
| C07 → 브로커·Kafka | mTLS, CN `bridge-{site}` | 사내 PKI | 개발 CA |
| 콘솔 사용자 | OIDC, 역할 `viewer`·`operator`·`admin` | Keycloak | 설정 파일 사용자 |
| 명령 서명 | Ed25519, KMS/HSM | 그룹 키 관리 | `cmd-sign-2026q4.key` 파일 |
| 번들 서명 | cosign 호환 ECDSA P-256 정적 키 | — | `cosign.key` 파일 |
| 드라이버·명령 링크 팩 서명 | 같은 방식, 번들 키와 별도 키 (`driver-sign-{연도}`). 수집 드라이버와 명령 링크가 같은 키를 쓰고(D-7) 종류는 저장소·`kind`·layer 미디어 타입으로 구분 | 검수 뒤 CI만 사용 | `shared/dev-pki/out/driver-sign/driver-sign-2027.{key,pub}`, 공개키는 번들 `trust/driver-sign-*.pub`(최대 2개) [구현] |
| 허브 서비스 → Kafka | mTLS, CN `c09-ingest`·`c11-registry`·`c12-state`·`c13-registry`·`c14-sink` | 사내 PKI | 개발 CA [구현] |

### 11.3 장비 인증서 PKI [제안, 별도 과제]

- 사설 루트 CA 기반으로 장비별 인증서를 발급·자동 갱신한다. 루트 공개키는 장비마다 설치한다.
- 구성안: OpenBao PKI(발급 CA `pki-e1` ECC, `pki-r1` RSA) + 자체 RA/EST 게이트웨이(Spring Boot) + 에이전트. 서버는 ACME, 엣지 장비는 EST(엣지는 OT망의 클라이언트 전용이라 DNS 소유 증명이 맞지 않음).
- 본 플랫폼과의 접점: C20의 `ra.mode: pki`가 이 RA/EST 게이트웨이를 상위로 호출한다. C15의 EST 클라이언트는 그대로 쓴다.
- 도메인은 미결이다. 전용 도메인(예: `iiot.internal`) + 장비 hosts 등록안이 검토 중이며, NameConstraints는 발급 CA 생성 전에 확정해야 한다 (O-05).
- 폐기: 콘솔 DB에 기록해 C20 갱신을 거부하고, v2.2부터 개발 대체로 EMQX 세션 강제 종료 + `banned`(clientid `edge-{E}`, username `{E}`)로 재접속을 막는다 [부분]. ban은 인증서가 아니라 엣지 ID 단위라 같은 엣지의 다른 유효 인증서도 막힌다. 금지 중에는 갱신(`simplereenroll`)을 거부하고, 토큰 등록으로 새 인증서가 발급될 때만 콘솔이 3초 주기 점검에서 푼다 (§11.6). 브로커의 CRL·OCSP 확인과 PKI로의 폐기 전달은 없다. 운영 전 보완 필수 (B04).

### 11.4 Compose 정책 R1–R13

| # | 규칙 |
|---|---|
| R1 | 이미지는 `${IIOT_REGISTRY}/…@sha256:` 다이제스트 고정 |
| R2 | `ports:` 금지 |
| R3 | `privileged`, 호스트 네트워크, 호스트 PID 금지 |
| R4 | Docker 소켓 마운트 금지 |
| R5 | 모든 서비스에 `healthcheck` |
| R6 | `restart: unless-stopped` |
| R7 | CPU·메모리 한도 |
| R8 | `oom_score_adj`: cmd −500, localbus·uplink −300, 상용 SW +300 |
| R9 | `read_only: true` + 필요한 경로만 볼륨 (SHOULD) |
| R10 | 장치 접근은 C03의 TPM과 예외 승인 건만 |
| R11 | 키·인증서는 파일 마운트. 환경변수 금지 |
| R12 | 드라이버 서비스(`collector-{이름}`)는 공통 번들의 템플릿으로만 생성. 드라이버 디렉터리는 읽기 전용 마운트. 템플릿 밖 마운트·장치·네트워크·권한 금지 [구현] |
| R13 | 명령 링크 디렉터리는 cmd 서비스에만 `/opt/iiot/cmdlinks/{이름}/{다이제스트}:/opt/iiot/cmdlinks/{이름}:ro` 형태로 붙인다. 다른 서비스에는 붙일 수 없다 (v2.3) [구현] |

- 위반 번들은 서명하지 않고(`bundlectl policy`, CI `policy-check --final`), C15도 적용 전에 같은 검사를 한다 (Java `BundlePolicy`와 Go `internal/policy`가 같은 규칙·문구). [구현]
- R8·R9는 정책 검사기가 강제하지 않는다. R8 기대값은 계약 상수(`BundlePolicy.OOM_SCORE_ADJ`)로만 있고, R9(`read_only`)는 번들의 `localbus`·`health`·`cmd`와 드라이버 템플릿(R12가 요구)에는 적용됐지만 `uplink`에는 없다 (§15 X7).

### 11.5 로컬 버스 계정 [구현] (번들 3.1.0, 에이전트 2.1.0 — 점검 A-02)

로컬 버스(C02)의 계정은 번들에 들어 있지 않다. C15가 엣지마다 만든다.

| 계정 | 쓰는 서비스 | 권한 (기본 ACL은 로컬 버스 이미지 안, 드라이버 ACL은 C15 렌더링) |
|---|---|---|
| `c03` | `uplink` | `raw`·`birth`·`conn`·`sys`·`cmd/ack`·`shadow/reported` 읽기, `cmd/req`·`shadow/desired` 쓰기 |
| `c04` | `cmd` | `cmd/req`·`raw/+` 읽기, `cmd/ack` 쓰기 |
| `c05` | `health` | `sys`·`shadow/reported` 쓰기, `shadow/desired`·`conn/+` 읽기, **`conn/+` 쓰기** (수집 서비스 무응답 때 `connected=false` 대리 발행) |
| `c01-{이름}` | `collector-{이름}` | 그 드라이버 장치의 `raw`·`birth`·`conn/{deviceId}` 쓰기만 |

| 규칙 | 수준 |
|---|---|
| 번들에 계정 파일을 넣지 않는다. 번들 tar에 `config/localbus/credentials/`가 없어야 한다 | MUST |
| 고정 계정 `c01`은 없다. 수집 드라이버는 `c01-{이름}`으로만 붙는다 | MUST |
| C15가 `c03`·`c04`·`c05`·`c01-{이름}`의 비밀번호를 엣지마다 무작위로 만든다. 처음 한 번 만들어 `/var/lib/iiot/agent/localbus/{계정}`(0600)에 보관하고, 적용 때마다 `render/localbus/credentials/{계정}`(0644, 컨테이너 uid 1001이 읽음)으로 쓴다 | MUST |
| 서비스는 자기 계정 파일 하나만 읽기 전용으로 붙인다 (`…/render/localbus/credentials/c03:/etc/iiot-localbus/c03:ro`). 로컬 버스만 `render/localbus` 디렉터리 전체를 본다 | MUST |
| `localbus-render`는 렌더링된 `credentials/`의 파일만 계정으로 등록하고, 이름이 `c03`·`c04`·`c05`·`c01-{이름}`이 아니면 버린다 | MUST |
| `unenroll --purge`는 계정 보관소를 지운다. 다시 등록하면 새 비밀번호가 생긴다 | MUST |

- 바뀐 이유: 3.0.0까지는 `c01`·`c03`–`c05`의 비밀번호가 번들에 고정값으로 들어 있어 모든 엣지가 같았고, `c01`이 모든 장치의 `raw`·`birth`·`conn`에 쓸 수 있어 드라이버 컨테이너가 `c01`로 붙으면 드라이버별 ACL을 우회했다.
- 기본 계정 비밀번호는 한 번 만들면 바뀌지 않는다. 드라이버 추가는 지금처럼 SIGHUP으로 반영하고 다른 컨테이너를 재시작하지 않는다. 최초 적용과 번들 교체 때는 서비스가 모두 다시 만들어진다.
- 호환: 3.0.0 번들은 에이전트 2.1.0에서도 돈다 (번들에 고정 계정 파일이 있으면 서비스가 그것을 쓰고, 에이전트는 렌더링만 더 한다). 3.1.0 번들은 `minAgentVer: 2.1.0`이라 2.0.0 에이전트가 종료 20으로 거부한다. **에이전트를 먼저 올린다.**
- 개발 모드(C15 없이 `dev/compose.dev.yaml`): `dev/render/localbus/credentials/`의 개발용 고정 파일과 `acl.drivers`를 같은 경로로 붙인다. 개발용 값은 번들에 들어가지 않는다.
- 수용 기준 S3-41: 번들 tar에 `credentials/` 없음, 두 엣지의 `c03` 비밀번호가 다름, 드라이버 컨테이너가 `c01` 또는 남의 `c01-{이름}`으로 접속하면 인증 실패.
- 수집 컨테이너가 죽을 때의 `conn` (점검 B-03): 로컬 버스 Will은 계정 하나에 하나뿐이라 장치별로 쓸 수 없다. ① 수집 호스트가 종료 훅에서 모든 장치에 `connected=false, reason="collector stopped"`를 발행하고, ② C05가 수집 서비스 `/internal/stats` 무응답 3회(15초)를 보면 그 드라이버의 장치를 `connected=false, reason="collector unreachable"`로 발행한다.

### 11.6 접속 금지 규칙 [부분] (개발 대체 — 점검 A-03)

| 조작 | 인증서 | 엣지 접속 금지 (`edge_ban` + EMQX `banned`) | 미사용 등록 토큰 |
|---|---|---|---|
| 엣지 `폐기` (D4·`iiot-site edge revoke`) | 그 엣지의 유효 인증서 전부 폐기 | 건다 | 무효 |
| 엣지 `재발급` (`reissue`) | 전부 폐기 | 건다. 새 등록 코드로 등록하면 풀린다 | 이전 것 무효. 새 토큰은 엣지가 새 코드를 낼 때 C20이 만든다 |
| 인증서 한 장 폐기 (D7) | 그 인증서만 | 건다 (엣지 ID 단위라 그 엣지 전체가 막힌다. 풀려면 `재발급`) | 그대로 |
| 엣지 삭제 | 전부 폐기 | 건다 | 무효 |

| 규칙 | 수준 |
|---|---|
| 접속 금지 중인 엣지의 `simplereenroll`은 403으로 거부하고 `cert_event`에 `BANNED`를 남긴다. 금지 중에는 기존 인증서로 새 인증서를 받을 수 없다 | MUST |
| 금지는 토큰 등록(`simpleenroll`)으로 새 인증서가 발급될 때만 풀린다. 콘솔의 주기 점검(sweep, 3초)은 `action = 'enroll'` 발급만 해제 조건으로 본다 | MUST |
| 도난·유출이 의심되면 인증서 한 장 폐기가 아니라 엣지 `폐기` 또는 `재발급`을 쓴다 | SHOULD (운영 절차) |

- 바뀐 이유: 예전에는 같은 엣지의 다른 유효 인증서로 `simplereenroll` → 새 인증서 발급 → sweep이 금지를 풀어, 인증서 한 장만 폐기한 경우 금지가 의도와 다르게 풀릴 수 있었다.
- 인증서 한 장 폐기(D7)에서도 금지를 거는 것은 의도한 동작이다. CRL·OCSP가 없는 동안에는 금지가 폐기된 인증서를 막는 유일한 수단이기 때문이다. D7 폐기 안내문이 이것과 재발급 필요를 알려 준다.
- 남는 한계: 금지는 엣지 ID 단위다. 재발급으로 풀린 뒤에는 폐기된 옛 인증서가 만료 전까지 8883에 붙을 수 있다 (같은 Client ID라 새 세션과 서로 밀어내는 것으로 드러난다). 브로커의 CRL·OCSP 확인이 들어와야 닫힌다 (B04).

### 11.7 운영 설치 거부 규칙 [구현] (점검 A-04)

`iiot-site install`·`render`를 `--dev` 없이 실행하면 아래를 검사하고, 하나라도 어긋나면 사유를 항목별로 출력하고 종료 코드 2로 끝낸다. 아무것도 렌더링·기동하지 않는다.

| 대상 | 운영 설치 (`--dev` 없음) | 개발 설치 (`--dev`) |
|---|---|---|
| 비밀값 5개 `EMQX_DASHBOARD_PASSWORD`·`EMQX_API_SECRET`·`CONSOLE_DB_PASSWORD`·`CONSOLE_INTERNAL_TOKEN`·`BRIDGE_ADMIN_TOKEN` | `site.yaml`의 `secretsFile`(권한 0600, `KEY=VALUE`) 또는 같은 이름의 환경변수로 받는다 (파일이 먼저). 없거나 개발 기본값과 같으면 거부. `secretsFile` 권한이 0600보다 넓으면 읽지 않고 거부 | 개발 기본값 |
| 콘솔 사용자 `CONSOLE_USERS` | `secretsFile`로만 받는다 (환경변수 불가). `이름:{bcrypt}해시:역할[,…]`. 평문 비밀번호, 개발 계정(`admin:admin` 등), 모르는 역할, admin이 한 명도 없음이면 거부. OIDC 전환은 B07 | `admin`·`operator`·`viewer` |
| `ra.mode: dev`, `--stubs` | 거부 (개발 CA, 평문 Kafka·엣지 스텁) | 허용 |
| `ca.key` | 마운트하지 않는다 (`ra.mode: dev` 거부와 짝) | C20 개발 모드가 쓴다 |
| EMQX 대시보드 18083, 브리지 리스너 8884 | 호스트에 게시하지 않는다 | 게시 (`compose/compose.dev.yaml`을 `--dev`에서만 덧붙인다. `ca.key` 마운트도 이 파일에 있다) |

- 콘솔도 한 번 더 본다: `IIOT_INSTALL_PROFILE`이 `dev`가 아니면 평문 비밀번호 사용자가 있거나 해시라도 비밀번호가 개발 계정 값이면 기동하지 않는다. 설치 때의 프로파일은 `.render/.env`에 남아 `status`·`down`도 같은 구성을 쓴다.
- 확인 범위: 설치 도구 규칙 시험 16건과 콘솔 단위 시험. 운영 설치로 실제 스택을 올려 본 적은 없다.
- 엣지 쪽 짝: 운영 설치물(deb `postinst`, 골든 이미지)은 로컬 명령 스위치 `/etc/iiot/local/cmd-switch`를 `disabled`로 만든다. 이미 있는 파일은 건드리지 않는다 (점검 A-01). C15 운영 빌드(`-tags prod`)는 `--dev`를 거부한다.
- Kafka 영역(`iiot-kafka`)·허브 서비스에는 같은 거부 규칙이 아직 없다. `devOverlay`·`HUB_OPEN_READ`는 운영 설정에서 끈다 (구현 사양서 2부 B07).

---

## 12. 배포·운영

### 12.1 배포 아티팩트 4종

| 아티팩트 | 저장소 | 단위 | 내용 | 상태 |
|---|---|---|---|---|
| 공통 배포 번들 | `iiot/edge-bundle:{ring}` | 모든 사이트 동일 | `bundle.yaml`(3.1.0, `contractVer: "2.0"`, `minAgentVer: 2.1.0`, `collectorHost`, `cmd.version`, 템플릿 2종), `compose.yaml`(정적 4개), `config/`(드라이버 템플릿, 명령 링크 템플릿, 거부 목록 — 비밀값 없음, §11.5), `trust/` | [구현] |
| 엣지 설정 번들 | `iiot/edge-config/{edge 소문자}:current` | 엣지 1대 | `edge-config.yaml` (`iiot/v2`: 프로파일 `core`·`cmd`(+ `vendor-*`), 브로커 주소, `drivers`, `commandLinks`, 장치·태그 정규형, 명령 화이트리스트, 저널, `uplink`, 링) | [구현] |
| 수집 드라이버 팩 | `iiot/edge-driver/{이름}:{버전}` 또는 `:{ring}` | 드라이버 1종 | `driver.yaml`(v2), 드라이버 jar, 의존 jar, `schema/connector.schema.json`(필수), SBOM | [구현] |
| 명령 링크 팩 | `iiot/edge-cmdlink/{이름}:{버전}` 또는 `:{ring}` | 링크 1종 | `cmdlink.yaml`, 링크 jar, 의존 jar, `schema/connector.schema.json`(필수), SBOM | [구현] |

- 모두 OCI 아티팩트이고 `sha256-<hex>.sig` 태그로 서명한다. 검증 실패한 것은 디스크에 풀지 않는다. (MUST)
- 서명 키는 둘이다. 번들 2종은 번들 서명 키, 수집 드라이버 팩과 명령 링크 팩은 드라이버 서명 키 (종류 구분은 저장소·`kind`).
- 적용 단위는 (공통 번들 다이제스트, 엣지 설정 다이제스트, 드라이버 다이제스트 목록, 명령 링크 다이제스트 목록) 조합이다. 실패한 조합은 자동으로 다시 시도하지 않는다. 수동 동기화에서만 재시도를 지정할 수 있다.
- 링: `ring-5` → `ring-25` → `ring-100`, 명령 대상은 `ring-cmd`(계획정지 시간에만 이동). CI는 `ring-5` 태그를 옮기는 데까지 한다. 승격은 수동. [부분]
- 롤백: 엣지 단위(헬스 게이트 미통과 시 직전 릴리스), 드라이버·명령 링크 단위(바뀐 팩만 직전 다이제스트, `lastApply.result=partial`)는 [구현], 링 단위(상태 비율 악화 시 태그 되돌림)는 [설계].
- 게시 도구: `bundlectl push-bundle`·`push-config`·`push-driver`·`push-cmdlink`·`verify*`·`migrate-config`, CI `bundle/ci/build-bundle.sh`(build → push → drivers → cmdlinks → assemble → check → publish). [구현]

### 12.2 새 수집 드라이버가 엣지에 닿는 경로

v2.1까지 (이미지 내장): 드라이버 코드가 수집 이미지에 들어 있어 Modbus만 고쳐도 `collector-*` 전체가 재생성됐다. v2.2에서 jar 배포로 바뀌었고 v2.3(계약 2.0)에서 `conn-*` 프로파일은 없어졌다.

현재 (jar 배포, §6.5.1) [구현]

1. 드라이버 jar 제작 → 검수 → 드라이버 서명 키로 서명 → `iiot/edge-driver/{이름}:{버전}` 게시 → 사이트 미러
2. 사이트 콘솔에서 해당 엣지의 `drivers`에 추가하고 장치의 `connector`를 그 이름으로 지정 후 게시
3. C15가 다음 동기화에서 드라이버 팩을 받아 검증하고 `collector-{이름}` 하나만 만든다. 급하면 엣지에서 수동 동기화
4. 공통 배포 번들과 수집 호스트 이미지는 바뀌지 않는다

| 바뀌는 것 | 다시 만들어지는 컨테이너 | 수집 중단 범위 |
|---|---|---|
| 드라이버 jar 1종 | 그 드라이버의 `collector-{이름}` 1개 | 그 드라이버의 장치만, 수 초 |
| 엣지 설정의 장치·태그 | 해당 드라이버 컨테이너 | 그 드라이버의 장치만 |
| 수집 호스트 이미지 (공통 번들) | `collector-*` 전부 | 전 장치, 수 초 |
| 업링크·로컬 버스 | 해당 서비스 | 없음 (로컬 버스 큐와 저널이 흡수) |
| 드라이버 계정·ACL (`render/localbus`) | 없음 — 로컬 버스에 SIGHUP (확인 실패 때만 재시작). 재시작으로도 안 되면 헬스 게이트 실패처럼 롤백하고 실패 기록을 남긴다 (종료 21) | 없음 |
| 명령 링크 팩 | `cmd` | 명령만, 수 초 (수집 무중단) |

- 이미 돌고 있는 엣지에 주는 영향: 바뀐 서비스만 재생성돼 수 초 끊기고, 로컬 버스 큐와 저널이 흡수한다. 엣지 쌍에서 `demo` 드라이버를 더했을 때 다른 5개 컨테이너의 ID가 그대로이고 재시작 0임을 확인했다 (S6-07, S3-19).
- 남은 위험: 로컬 버스는 `/opt/iiot/current/render/localbus`를 디렉터리로 마운트하고, bind mount는 컨테이너 시작 시점의 `current` 대상을 잡는다. 번들이 바뀌어 `current`가 새 릴리스를 가리키면 SIGHUP만으로는 옛 디렉터리를 본다. C15가 `/opt/iiot`를 마운트한 컨테이너를 재시작해 덮지만 실기로 확인하지 않았다 (X20).

### 12.3 C15 자체 갱신 [제안]

- C15는 자기 자신을 번들로 갱신하지 않는다. 실행 주체·패키지 경로·서명 검증은 정해지지 않았다. 버전 지표는 v2.2에서 생겼다: C15가 `host-metrics.json`에 `deployerVer`·`imageVer`(`/etc/iiot/image-release`)를 쓰고 C05가 `_sys/deployer_ver`·`_sys/image_ver`로 올린다 [구현]. 번들 `minAgentVer`가 에이전트보다 높으면 종료 20으로 거부한다 [구현].
- 안: 사이트 패키지 미러(F14) + systemd timer + 패키지 GPG 검증 + `minAgentVer`로 번들과 순서 맞춤. deb는 만들어지는 것까지만 확인했다 (설치·rpm 없음).

### 12.4 관측

| 대상 | 수집 | 핵심 지표 | 상태 |
|---|---|---|---|
| 엣지 | 헬스 계약 `_sys/*` (60초), 상태 파일 `edge-status.json`(5초, 엣지 안 대시보드용) | 저널 상태·잔여·미확인·확정 시각, 시각 오차, PLC 연결, 버전(`connector_ver`, `deployer_ver`, `image_ver`), 인증서 잔여, `last_local_op` | [구현] |
| 브로커 | 제품 exporter | 연결 수, 메시지율, 드롭, 인증 실패 | [부분] 콘솔이 EMQX API로 조회, exporter 없음 |
| 브리지 | `/actuator/prometheus` | `iiot_bridge_seq_gap_total`, `iiot_bridge_produce_latency_seconds`, `iiot_bridge_state_online`, `iiot_bridge_data_ack_sent_total`, `iiot_bridge_backfill_granted_edges`, `iiot_bridge_leader` | [구현] (Prometheus 서버는 없음) |
| Kafka | JMX exporter | 컨슈머 랙, ISR 축소 | [부분] JMX exporter 없음. Kafka 콘솔이 AdminClient로 계산 |
| 허브 | Micrometer | `iiot_c09_std_records_total`, `iiot_c09_dlq_records_total{reason}`, `iiot_c09_dlq_metrics_total`, `iiot_c12_publish_errors_total`, `iiot_c09_unmapped_metrics_total`, `iiot_c09_raw_to_std_latency_seconds`, `iiot_c12_edges{state}`, `iiot_c14_rows_upserted_total` 등 | [구현] 노출만 (값 실측 없음) |

- 지표 이름 규칙: `iiot_{component}_{대상}_{단위}`, 공통 라벨 `site`, `component`, `instance`.
- 경보 기준: 저널 잔여 24시간 미만, 저널 삭제 1건 이상, 브로커 드롭 1건 이상, 브리지 offline 60초 초과, 컨슈머 랙 60초 초과, 미매핑 1% 초과, 인증서 만료 7일 전, 번들 적용 1회 실패.

### 12.5 개발 환경 대체표

| 운영 기준 | 개발 환경 |
|---|---|
| Keycloak OIDC | 설정 파일 사용자 admin·operator·viewer |
| TPM, PKCS#11 | PEM 파일 키 (`--dev`에서만) |
| 사내 PKI | `shared/dev-pki/out`의 개발 CA |
| Harbor | `registry:2` (평문 HTTP) |
| EMQX Enterprise | `emqx/emqx:5.8.3` |
| CRL·OCSP 폐기 확인 | 세션 강제 종료 + EMQX `banned` (엣지 ID 단위) |
| 브리지 이중화 (Kubernetes Lease) | Compose의 Kafka 컨슈머 그룹 리더 선출 (`bridge.instances: 2`, 기본 1) |
| 시계열 DB | PostgreSQL 16 (TimescaleDB 선택) |
| 엣지 PC 여러 대 | DinD 엣지 호스트 + 설비 호스트 쌍 (`integration/edges.sh`) |
| Kubernetes(Helm, Strimzi), 골든 이미지 빌드 | 만들지 않음 (골든 이미지는 레시피만) |
| Sparkplug TCK, 성능·장시간·전원 차단·netem 시험 | 실행하지 않음. 부하·판정 도구만 있음 (`/stub/load`, `raw-gen`, `jid-check`) |

- 개발 대체물은 `--dev`로만 켠다. 사이트 스택의 운영 설치는 개발 비밀값·개발 계정·`ca.key`·18083·8884 게시를 거부한다 (§11.7).

### 12.6 시험 환경 배치안 [제안] (서버 2대 + NAS)

| 장비 | 배치 |
|---|---|
| 서버 A (64GB) | 사이트 구역: EMQX 단일 노드, 브리지 2개, C20, 사이트 콘솔 |
| 서버 B (256GB) | 사업부 구역: Kafka 3노드, Kafka 콘솔, 허브 stub, 엣지 시뮬레이터 |
| NAS | 백업. 오브젝트 저장은 싱크·감사 시험 때 추가 |

- Kafka 로그를 NAS에 두지 않는다. 서버 간 방화벽 방향은 nftables로 재현한다.
- 한계: 물리 HA 검증 불가, 1GbE로는 운영 사이징 검증 불가.

### 12.7 DinD 다중 엣지 개발 환경 [구현]

- 구현 현황 (v2.4): `integration/edges.sh`로 쌍 `WELD-EDGE-013`을 올려 등록 꾸러미 등록(꾸러미 방식은 2027-01-02에 없앰), 번들 3.0.0 + 수집 `opcua` + 명령 링크 `opcua`, `ui`·`sync`·`renew`·갱신 제한, `stop`/`start`, `down`/`up`, `demo` 드라이버 무재시작 추가(S6-07), 스키마 위반 설정 거부(S3-33)를 확인했다. 2쌍 이상(`up-many`, S6-02·S6-04)과 `stop`/`start` 뒤 유실 0 판정(S6-03)은 돌리지 않았다.

- 개발·시험 전용이다. 바깥 컨테이너를 `privileged`로 돌리므로 운영 망에 두지 않는다. 엣지 **안쪽**에서 도는 번들에는 R1–R13이 그대로 적용된다.
- 엣지 PC 1대와 설비 호스트 1대를 **한 쌍**으로 띄우고, 쌍마다 전용 설비망을 둔다. 쌍은 원하는 만큼 따로 띄우고 따로 내린다.

```mermaid
%%{init: {"theme": "neutral"}}%%
flowchart LR
  subgraph P1["쌍 1 - WELD-EDGE-013"]
    EQ1["설비 호스트 DinD (시뮬레이터)"] ---|"설비망 10.211.1.0/24"| ED1["엣지 호스트 DinD (C15 + 번들 컨테이너)"]
  end
  subgraph P2["쌍 2 - WELD-EDGE-014"]
    EQ2["설비 호스트 DinD (시뮬레이터)"] ---|"설비망 10.211.2.0/24"| ED2["엣지 호스트 DinD (C15 + 번들 컨테이너)"]
  end
  ED1 --> DMZ["상위망 iiot-edge-dmz 10.210.6.0/24 (브로커, C20, 레지스트리)"]
  ED2 --> DMZ
```

| 구성 | 이름 | 이미지 | 안쪽에서 도는 것 | 상태 |
|---|---|---|---|---|
| 엣지 호스트 | `iiot-edge-host-{edge 소문자}` | `iiot/edge-host:dev` (`docker:27-dind` + 개발 빌드 `iiot-agent`) | 내부 dockerd, `iiot-agent run`, 번들 컨테이너 | [구현] 엣지별 이름·볼륨 |
| 설비 호스트 | `iiot-equip-host-{edge 소문자}` | `docker:27-dind` | 내부 dockerd, 시뮬레이터 (OPC UA 4840–4859, Modbus 502–521, 화면은 호스트 `8190 + n`) | [구현] (`--no-sim`이면 없음) |
| 설비망 | `edge-ot-{edge 소문자}` | — | `10.211.{n}.0/24`. 설비 호스트 `.10`, 엣지 호스트 `.20` | [구현] |
| 상위망 | `iiot-edge-dmz` | — | `10.210.6.0/24`. 브로커·C20·레지스트리에 사이트 DNS 별칭 | [구현] |

- 설비 호스트를 DinD로 두면 쌍마다 "PLC가 달린 설비 한 벌"이 고정 IP 하나로 보인다. Modbus가 실제 번호(502번대)로 열리고, 장애 주입과 전원 차단을 엣지별로 따로 할 수 있다.
- 엣지 호스트의 `/etc/iiot`, `/opt/iiot`, `/var/lib/iiot`, `/var/lib/docker`는 엣지별 볼륨에 둔다. 컨테이너를 지웠다 다시 만들어도 등록이 남는다. 볼륨이 없으면 재등록 때 C20이 409를 낸다.
- 로컬 명령 스위치는 기본 꺼짐으로 띄운다. 명령 시험을 할 엣지만 옵션으로 켠다.

스크립트 `integration/edges.sh`

| 명령 | 동작 |
|---|---|
| `up {EDGE} [--ring …] [--org …] [--config FILE] [--sim-config PATH] [--cmd-enabled] [--no-sim] [--mem SIZE] [--force-enroll]` | 쌍 생성 → (번들·팩이 링에 없으면 CI로 게시) → 콘솔 등록·설정 게시 → 등록 코드 발급 → `iiot-agent enroll --site` (등록 코드로만 등록한다) |
| `up-many {부서코드} {시작} {끝}` | 예: `WELD 13 15` → `WELD-EDGE-013`–`015` 3쌍을 차례로 |
| `ls` | 쌍 목록, 컨테이너 상태, 설비망 주소, 시뮬레이터 화면 포트 |
| `sh {EDGE}` / `exec {EDGE} -- 명령…` / `ps {EDGE}` | 엣지 PC에 들어가기 / 안에서 명령 실행 / 안쪽 컨테이너 목록 |
| `ui {EDGE}` | 대시보드 (`iiot-agent ui`) |
| `sync {EDGE}` / `renew {EDGE}` / `status {EDGE}` | 수동 동기화 / 수동 인증서 갱신 / 상태 |
| `cmd-switch {EDGE} on\|off` | 로컬 명령 스위치 |
| `stop {EDGE}` / `start {EDGE}` | 전원 차단·재투입 흉내 (볼륨 유지) |
| `down {EDGE} [-v]` | 쌍 삭제. `-v`는 볼륨·설비망·콘솔 등록까지 삭제 (콘솔 삭제가 인증서를 폐기하므로 같은 ID로 다시 `up` 가능, I-22 해소) |
| `stop-direct` | `up.sh`가 직접 띄운 `WELD-EDGE-012` 런타임을 내림 |

- 자원 (한도 기준 계산값, 실측 아님): 쌍당 메모리 한도 엣지 2g + 설비 768m ≈ 2.8GB, 공용 스택 약 3.5GB. 16GB PC에서 3–4쌍, 8GB PC에서 1쌍. 엣지마다 내부 Docker가 번들 이미지를 따로 받으므로 디스크도 엣지 수만큼 든다.
- PLC 접속 주소는 이름이 아니라 IP로 적는다. 안쪽 Docker가 바깥 컨테이너 이름을 풀지 못한다.
- `up.sh`가 직접 띄운 `WELD-EDGE-012` 런타임이 떠 있는 동안 같은 ID를 쓰지 않는다. 같은 ID의 클라이언트 둘이 브로커에 붙는다. 다른 ID를 쓰거나 `edges.sh stop-direct`로 먼저 내린다.
- 허브 C13 초기 바인딩은 `WELD-EDGE-012`/`PLC-03`만 매핑한다. 다른 엣지 쌍의 값은 `iiot.unmapped`로 간다 (바인딩을 등록하면 자동 재처리).

---

## 13. 비기능 목표 (초안)

| 분류 | 항목 | 목표 |
|---|---|---|
| 성능 | 엣지 수집 → `iiot.raw` | p95 1초 |
| 성능 | `iiot.raw` → `iiot.std` | p95 500ms |
| 성능 | `iiot.std` → UNS / 시계열 DB / AAS | 500ms / 5초 / 10초 |
| 성능 | 명령 왕복 (승인 제외) | p95 3초 |
| 가용성 | 브리지 장애 전환 | 30초 이내 (Compose 이중화 실측 14.4초) |
| 내구성 | 단절 | 저널 72시간 이내 유실 0 (40초 단절로 경로만 확인) |
| 내구성 | 혼잡 | §9.3 코드 반영, 유실 0은 미검증 (F12–F20 미실행) |
| 확장성 | 사이트 추가 / 엣지 벤더 교체 | 허브 변경 0 |
| 호환성 | 계약 버전 | N, N-1 동시 지원 |
| 사이징 | 엣지 1대 | PLC 20대, 태그 5,000개 |
| 사이징 | 사이트 성능 시험 | 엣지 50대 × 태그 5,000개 × 1초 (최악 약 12.5MB/s) |

실측된 값 (개발 PC, 소규모. 성능 목표 검증이 아니다)

| 항목 | 값 | 출처 |
|---|---|---|
| 브리지 Kafka 차단 감지 / 재개 후 online | 5.9초 / 10.6초 | S4-06 (2026-12-01) |
| 브리지 액티브 강제 종료 → 다른 인스턴스 액티브·STATE online | 14.4초 (1차 실행 12.0초) | S4-05, HA 스모크 (2026-12-31) |
| `POST /admin/failover` → 전환 | 7.7초 | HA 스모크 |
| 시뮬레이터 명령 ACK / DONE | +152ms / +610ms (Modbus), demo 프로토콜 DONE 624ms | S1-05, S1-11 |
| C15 hang 컨테이너 감지 → 재시작 완료 | 74초 (기준 90초) | S2-07 |
| C15 `enroll` 1회 (hello 번들) | 8초 | S2-01 |
| 시뮬레이터 20대 × 250태그 틱 지터 p95 (약 80초) | 0.28ms | S1-03 (1시간 유지 안 함) |
| Kafka 3노드 중 1대 중단 중 생성기 ack | 424건 모두 성공 | S5-06 |

- 그 밖의 성능 목표(수집 → `iiot.raw` p95, `raw → std` p95, 명령 왕복 p95, 엣지 50대 부하, 72시간 단절)는 모두 미검증이다 (B01).

---

## 14. 이행 순서

| 단계 | 범위 | 완료 기준 | 상태 |
|---|---|---|---|
| P0 | 스펙 00, 인증서 프로파일, EMQX ACL PoC | 계약 승인 | 완료 (v1.0) |
| 1차 | P1–P5, 통합 순서 1–4 | 값 흐름·명령 왕복 | 완료 (`integration/check.sh --cmd`) |
| 1차 잔여 | 통합 순서 5: 장애 시험 F01–F11, 성능, TCK (B01) | 수용 기준 미확인 항목 해소 | **미착수 — 다음 작업 1순위** (도구만 있음) |
| 1.5차 (완료분) | B02 업링크 신뢰성 코드, B03 Compose 브리지 이중화, B05 드라이버 팩, B16 계약 2.0·명령 링크, B14 온보딩·관리 CLI·대시보드(골든 이미지·TPM 제외), B15 DinD 엣지 쌍, 시뮬레이터 프로토콜 서버 SPI, 개발 안내서 2종 | 개발 환경에서 기능 확인 | 완료 (`4c34ae3`, `ce5ed08`). B02는 단위 시험만 [부분] |
| 1.5차 (남은 것) | B01 실행, B04 TPM·사내 PKI·CRL/OCSP, B07 운영 설치(Helm·Strimzi·NTP·로그·골든 이미지 빌드·Keycloak), B08 C15 자체 갱신, egress 강제, K8s 리더 선출, 콘솔의 이중 브리지 대응, 추가 드라이버(O-07) | 파일럿 사이트 투입 가능 | [설계]·[제안] |
| 2차 | C09, C11, C12, C13, C14 (B09) | 파일럿 표준 데이터 적재 | [부분] 코드·단위 시험·DB 스모크 완료 (`4c34ae3`). Kafka 위 전 구간 수용·p95·C11 원본 이관 남음 |
| 3차 | C16·C17(UNS), C10(명령) + 제어 보완 (B10) | UNS 구독, 명령 안전 시험 | [설계] (C16은 stub) |
| 4차 | C18·C19(AAS) (B12), D형 연계 (B11), 확산 | 파일럿 자산 Shell 조회 | [설계] (C18은 stub) |

- 1.5차는 v2.0에서 새로 끼운 단계다. 기능 구현은 개발 PC 기준으로 대부분 끝났지만, 현장 투입의 선행 조건(TPM·PKI·운영 설치·장애·성능 시험)이 남아 있다.
- 권장 순서: ① B01(장애·성능·TCK, 특히 B02 혼잡 시나리오 F12–F20) → ② B04 + B07(골든 이미지·TPM은 함께) → ③ 허브 전 구간 수용과 C11 이관 → ④ 3차.

---

## 15. 코드와 문서가 어긋나는 곳

상태: **해소** = 코드나 문서를 고쳐 맞음, **열림** = 아직 어긋남. 해소된 항목은 이력으로 남긴다.

| # | 항목 | 문서 | 코드 (v2.5) | 처리 | 상태 |
|---|---|---|---|---|---|
| X1 | C15 헬스 감시 | 스펙 00 v1.0: 30초, 3회 연속 | 20초, 2회 연속 (실측 74초) | 코드 값이 맞음. 구현 사양서 v2.3에 코드 값으로 기재 | 해소 |
| X2 | `current` 링크 교체 | 스펙 02 v1.0: 성공 뒤 | `up` 직전, 실패 시 되돌림 | 코드가 맞음. 구현 사양서 v2.3에 기재 | 해소 |
| X3 | 저널 가득 참 | 90% 경보, 한도에서 삭제 | 90% `buffer_full_warn` + 95% 삭제 (B02) | — | 해소 |
| X4 | Sparkplug 라이브러리 | Eclipse Tahu | 자체 `SparkplugCodec` (Tahu `sparkplug_b.proto` 생성 클래스 사용) | TCK 통과가 조건. 실패 시 Tahu로 교체 (B01) | 열림 |
| X5 | 단계 표기 | 아키텍처 v1.0 §1.1과 §14 불일치 | — | 본 문서 §14로 통일 | 해소 |
| X6 | 컨트롤러 구성 | 컨트롤러 3 + 브로커 3 분리 | 겸용 노드 3 | 운영 설치(Strimzi) 때 분리 (B07) | 열림 |
| X7 | R8·R9 | v0.2-C·본 문서 §11.4에 있음 | R9 `read_only`는 `localbus`·`health`·`cmd`·드라이버 템플릿에 적용, **`uplink`에는 없음**. 정책 검사기(Java·Go)는 R8·R9를 검사하지 않음 (`OOM_SCORE_ADJ` 상수만) | `uplink`에 R9 적용, `BundlePolicy`·`internal/policy`에 R8·R9 검사 추가, 스펙 00 개정 | 열림 (일부 해소) |
| X8 | 엣지 설정 저장소 이름 | `{edge_node_id}` | 소문자. 계약 `BundleSpec.configRepo()`가 소문자로 만듦 (C15·콘솔 공통) | — | 해소 |
| X9 | 관리자 인증서 사용 | 평소 미사용 | Kafka 콘솔이 카탈로그 적용·오프셋 재설정·토픽 삭제·사이트 폐기 동안 슈퍼유저 인증서를 열고 `ADMIN_CREDENTIAL_USE`로 기록 | 결정 필요 (I-04) | 열림 |
| X10 | C08 | OPC UA·REST 폴링 | ext MQTT → 가상 엣지 | 본 문서 §3으로 통일 | 해소 |
| X11 | Modbus 코덱 | — | 시뮬레이터 `WordCodec`, 엣지 `ModbusCodec`·드라이버 팩 내부 코덱 여러 벌. 계약 시험 벡터에는 Modbus 워드 규칙이 없음 (`test-vectors`는 `connector-schema`·`migrate`뿐) | 인코딩 규칙을 계약 시험 벡터로 (B06) | 열림 |
| X12 | Spring Boot | 3.x | 3.3.5 | 지원 종료 일정 확인 후 상향 검토 [제안] | 열림 |
| X13 | 수동 갱신 | 잔여일과 무관하게 즉시 (§6.9) | `renew`는 즉시, `renew --if-due`는 잔여 30일 이하일 때만(데몬) | — | 해소 |
| X14 | 수동 동기화와 자동 주기의 겹침 | 잠금 하나를 공유 (§6.9) | `/run/iiot/agent.lock`, CLI 30초 대기 후 종료 23 | — | 해소 |
| X15 | 수집 드라이버 배포 | 수집 드라이버 팩 (§6.5.1) | 공식 팩 2.0.0, 번들에 정적 collector 없음 | — | 해소 |
| X16 | 쓰기 대행 | 명령 링크로 대체 (§6.5.2) | C04 3.0.0 + 링크 팩, 쓰기 대행 토픽·`allowWrite` 제거 | — | 해소 |
| X17 | 다중 엣지 | 쌍 단위로 여러 벌 (§12.7) | `edges.sh` 구현, 1쌍 실기 확인 (2쌍 이상 미확인) | — | 해소 |
| X18 | 계약 N, N-1 동시 지원 (§13) | 계약 2.0 전환은 1.x와 섞어 쓰지 않는 일괄 전환 (B16 D-1a). `ContractVersion.SUPPORTED = [2.0]` | — | 이번 전환에 한한 예외. 운영 투입 뒤 메이저 변경에는 적용하지 않는다 | 기록 |
| X19 | 컨테이너 egress 제한 | §11.1: DOCKER-USER로 네트워크별 목적지 제한, 팩 `egress` 선언 | 드라이버별 네트워크 `edge-ot-{이름}`까지만. 팩 `egress` 선언을 방화벽 규칙으로 바꾸는 코드 없음 (C15·골든 이미지 모두) | 운영 호스트 nftables 규칙 생성 (B07) | 열림 (신규) |
| X20 | 로컬 버스 SIGHUP과 `current` 링크 | §12.2: 드라이버 추가 시 재시작 0 | SIGHUP은 마운트 시점의 `current` 대상 디렉터리를 다시 읽는다. 번들 교체로 `current`가 바뀌면 옛 `render/localbus`를 볼 수 있음. C15가 `/opt/iiot` 마운트 컨테이너를 재시작해 대부분 덮지만 실기 미확인 | 번들 교체 + 드라이버 추가가 겹친 경우를 실기로 확인하거나 로컬 버스 마운트를 릴리스 독립 경로로 | 열림 (신규) |
| X21 | 이중 브리지와 사이트 콘솔 | §7.4: 액티브·스탠바이 구분 | 콘솔 API는 `http://bridge:8081` 하나만 본다. 2개 구성에서 `bridge`가 스탠바이면 D6·스모크가 스탠바이 상태를 보여 줌. 그래서 통합 기본값이 1개 | 콘솔이 두 인스턴스를 모두 읽고 `role`로 액티브를 고름 | 열림 (신규) |
| X22 | K8s 리더 선출 | v2.3 §7.4: "`LeaderElector` 클래스 있음" | `LeaderElector`는 인터페이스와 "항상 리더"뿐, `bridge.ha.mode=k8s`는 기동 거부 | 본 문서 §7.4 정정. Lease 구현은 Helm 단계 (B07) | 문서 해소 / 구현 열림 |
| X23 | 파트 README의 옛 내용 (P3) | P3 README §2 단위 시험 표에 `drivers:cmdarea` `CommandAreaDriverTest`, `cmd-agent` `DriverWritePathTest`(v2.3에서 지운 쓰기 대행 시험)가 남아 있고, "C04 담당 절"을 가리키지만 그 절이 없음. §8 "하지 않은 것"의 일부(`render/uplink.yaml` 마운트 없음, P1 새 프로토콜 서버 없음, 연기 미실행 사유)는 실제 코드와 다름 | 실제: `cmd-agent`에는 `CommandAgentTest`·`CommandLinkPathTest`·`CommandLinkLoaderTest`, 링크 팩에는 `HandshakeScenariosTest` 등이 있음. 번들 `uplink`는 `render/uplink.yaml`을 마운트함. P1은 프로토콜 서버 SPI(B16-9) 있음 | P3 README에 C04·명령 링크 절(S3-35, S3-38–S3-40)과 갱신된 시험 표를 추가 | 해소 (README에 C04 명령 링크 절·시험 표 추가) |
| X24 | 상태 모델 | 계약 `payload.DeviceState`: `ONLINE`·`OFFLINE`·`STALE` | 허브 C12는 `ONLINE`·`DEGRADED`·`OFFLINE`·`MAINTENANCE`와 자체 `StateRecord` | 계약에 C12 형식 반영 (O-27) | 열림 (신규) |
| X25 | 간이 레지스트리 원본 | §7.7·§8.5: 2차에 C11로 이관 | C11 코드는 있으나 사이트 콘솔이 원본, C20은 콘솔 DB를 직접 읽음. 두 곳에 같은 테이블이 생겨 이중 원본 위험 | 이관 시점 결정 (O-09) 전까지 C11 쓰기 경로를 운영에서 쓰지 않음 | 열림 (신규) |
| X26 | Kafka 영역 연기 시험 | 구현 사양서: smoke 173 확인 | v2.2 변경(리더 토픽, 허브 주체 ACL, K7 jid, Protobuf std, jid-check) 뒤 `smoke-test.sh`를 다시 돌리지 않음 (기대값만 고침). 단위 51건과 통합 `check.sh`는 통과 | `smoke-test.sh` 재실행 | 열림 (신규) |
| X27 | 섀도의 업링크 설정 | B02 사양: 섀도 `config.uplink`(L2 승인) | 태그 그룹은 엣지 설정 `uplink` → `render/uplink.yaml`로만, C03 기동 때 한 번 읽음. 섀도 적용 경로 없음 | 섀도 경로를 넣을지 결정 (I-10과 함께) | 열림 (신규) |
| X28 | 엣지 화면 값 (매뉴얼을 쓰며 찾음) | 대시보드·상태는 실제 값을 보여 준다 | ① 저널 "잔여 시간"이 여유 디스크 ÷ 기록 속도를 9999h에서 자른 값이라 `retainHours`(72)를 반영하지 않음 ② C03 `/internal/stats`에 `sentPerSec`·`lastSentTs`가 없어 업링크 "초당 전송 0.0 / 마지막 전송 -"로 늘 보임 ③ CLI 한글 열 정렬이 글자 수 기준이라 어긋남 ④ `iiot-agent --help` 종료 2 ⑤ 재시도로 성공한 드라이버의 실패 개수가 남음 | ⑤는 수정(적용 성공 시 실패 기록 삭제). ①–④는 남음 | 일부 해소 |
| X29 | 사이트 콘솔 (매뉴얼을 쓰며 찾음) | 폐기·화면이 운영 상태를 정확히 보여 준다 | ① 엣지 폐기가 쓰지 않은 등록 토큰을 남김 → 그 토큰으로 재발급·접속 금지 해제 가능 ② 삭제한 엣지의 EMQX ban·`edge_ban`이 남음 ③ D6에 data/ack·백필·HA 지표가 없음(API에는 있음) ④ D7 이력에 CSR 공개키 지문 없음, "유효 인증서" 탭에 폐기 인증서도 보임 ⑤ D4 설정 유효 여부가 저장 때 값이라 낡음 ⑥ D4 동작 열이 1440px에서 잘림 ⑦ D5 클라이언트 zone 열이 빔 ⑧ 등록·검증 감사 기록의 대상이 비어 있음 | ①은 수정(엣지 단위 폐기 때 미사용 토큰 무효, 단위 시험). ②–⑧은 남음 | 일부 해소 |
| X30 | Kafka 콘솔·허브 (매뉴얼을 쓰며 찾음) | 화면이 운영 상태를 정확히 보여 준다 | ① K8 미매핑이 `sourceMetric`으로 묶는데 C09는 `unmappedMetrics`를 써서 모두 "(메트릭 미상)" ② 미매핑 비율 경보가 100%를 넘음(200%) ③ 경보 문구는 UTC, 화면은 KST ④ K2 랙 표 오른쪽 잘림, K4·K7 열이 가로 스크롤 뒤 ⑤ K9에 Protobuf StdRecord가 없고 시험 벡터 파일이 스키마로 보임 ⑥ `iiot-kafka` 사용법에 `jid-check` 없음, 사이트 폐기 CLI 없음 ⑦ C14 시계열 첫 값이 null | 점검에서 고침: ① 콘솔이 C09의 `unmappedMetrics` 헤더로 메트릭별 집계(B-13) ③ 경보 문구 시각을 `yyyy-MM-dd HH:mm:ss KST`로 ⑤ K9에 "StdRecord (JSON)"·"StdRecord (Protobuf)", 시험 벡터 숨김 ⑥ `iiot-kafka help`와 `jid-check` 사용법(B-21) ⑦ 값 없는 DBIRTH 메트릭이 std를 만들던 것(B-12). ②는 결함이 아니었다: 허브 stub을 단독 모드로 C09 옆에 같이 띄워 미매핑을 둘이 쓴 것이다 (stub은 `STUB_HUB_SERVICES=true`로 띄운다). 남은 것: ④ 표 잘림, ⑥ 사이트 중지·폐기 CLI 없음(콘솔만 — 의도) | 해소 (④ 제외) |
| X31 | 운영 설치물의 로컬 명령 스위치 (점검 A-01) | §10.1: 기본 꺼짐 | deb `postinst`·골든 이미지 스크립트가 `enabled`로 만들었음 | `disabled`로 만들고 이미 있는 파일은 건드리지 않음 | 해소 |
| X32 | 로컬 버스 계정 (점검 A-02) | §6.5.1: 드라이버는 자기 장치의 토픽만 발행 | 번들 고정 계정 `c01`이 모든 장치의 `raw`·`birth`·`conn`에 쓸 수 있었고, `c01`·`c03`–`c05` 비밀번호가 번들에 고정값(모든 엣지 공통) | 번들 3.1.0·에이전트 2.1.0: `c01` 삭제, 엣지별 무작위 계정 (§11.5, S3-41) | 해소 |
| X33 | 접속 금지 해제 (점검 A-03) | §11.3: 폐기한 엣지는 재발급 전까지 붙지 못함 | 같은 엣지의 다른 유효 인증서로 `simplereenroll` → 콘솔 sweep이 금지 해제 | 금지 중 갱신 403, sweep은 토큰 등록 발급만 해제 조건 (§11.6) | 해소. 금지가 엣지 ID 단위인 한계는 남음 (B04) |
| X34 | 운영 설치의 개발 비밀값 (점검 A-04) | §12.5: 개발 대체물은 `--dev`로만 | `--dev` 없이 설치해도 EMQX 대시보드·DB 기본 비밀번호, 콘솔 `admin:admin`, `ca.key` 마운트, 18083 게시 | 운영 설치 거부 규칙 (§11.7) | 해소 (사이트 스택). Kafka 영역·허브는 B07 |
| X35 | 명령 핸드셰이크 결과 (점검 A-05) | §6.5.2: 결과가 PLC 실행과 일치 | ① 앞 요청의 ACK·NAK·DONE이 내려가지 않아도 진행해 묵은 DONE을 새 결과로 읽을 수 있음 ② `finally`의 `CMD_REQ` 내림 예외가 DONE 결과를 덮어 `E_PLC_TIMEOUT` | ① 정리 시간 초과면 쓰지 않고 `E_PLC_TIMEOUT`(PLC 미실행 확정) ② `finally` 예외는 결과를 보존하고 경고만. 단위 시험 2건 | 해소 |
| X36 | 수집 컨테이너 종료 시 `conn` (점검 B-03) | 수집이 멈추면 장치가 끊김으로 보인다 | Will·종료 발행이 없어 `conn(true)` retained가 남음 | 종료 훅 발행 + C05 대리 발행 (§11.5) | 해소 |
| X37 | C15 (점검 B-01·B-02·B-04·B-05) | README대로 만든 deb가 동작, 적용 실패는 롤백·기록, `--purge`는 엣지 흔적을 지움, `journal.commitMs` 적용 | deb 기본 버전 1.0.0(모든 번들 거부), 로컬 버스 재적재 실패가 실패 경로를 타지 않음, `--purge`가 `cmdlinks`·`drivers`·`cmd`·계정 보관소를 남김, `commitMs`가 검증만 되고 전달되지 않음 | 버전 기본값을 코드 상수에서, `fail()` 경로로, 삭제 대상 추가 + `cmd-switch`를 `disabled`로, `.env` `IIOT_JOURNAL_COMMIT_MS` 추가 | 해소 |
| X38 | 허브 (점검 B-06–B-12·B-14) | §8.5 | 단독 실행 네트워크 기본값 오류, C09 다중 인스턴스에서 alias 표 분할·registry 그룹 고아, 늦은 BIRTH의 `NO_BIRTH` 미재처리, DLQ 건수 부풀림, C12 발행 실패 시 상태 유실·`HEALTH_TIMEOUT` 고착, stub이 `is_historical` 첫 값을 현재값으로 | 각 항목 수정 (§8.5 표에 반영). 단위 시험으로만 확인 | 해소. Kafka 위 전 구간 실측은 그대로 남음 (G8). 남은 것: 사이트 토픽이 삭제되면 `c09-raw`가 배치를 다시 받음, `NO_BIRTH` 표시가 메모리뿐 |
| X39 | 사이트 콘솔·통합 (점검 B-15–B-20) | §7.7 | `up.sh` 재실행 때 `IIOT_BRIDGE_INSTANCES` 무시·콘솔 대기 60초, ext 소스 중지가 접속을 끊지 않음, D1 구성요소 버전 하드코딩, 중복 등록 400, 로그아웃·CSV 올리기 감사 누락 | 각 항목 수정. P4 모듈 버전 2.0.0 | 해소 |
| X40 | 문서 (점검 C-01–C-12, D-01–D-06) | 문서가 현재 구현을 가리킨다 | 규약이 v1 그대로, 색인이 완성된 매뉴얼을 미완성으로 표시, 이력 표시 없음, 파트 README 기준 문서가 v1.0·v2.2, 문서 간 불일치, 용어 혼용, 전환 절차서·변경 이력·용어집·온보딩·백업·문제 해결 색인 없음 | 정정하고 새 문서 6종 추가 (`docs/README.md`) | 해소 |

---

## 16. 미결 항목

| # | 항목 | 결정 주체 | 기한(안) | 상태 (v2.5) |
|---|---|---|---|---|
| O-01 | 플랫폼 명칭 (IREX, 태백 등) | 시스템아키텍처팀 | 1.5차 | 미결 |
| O-02 | 저널 커밋 방식과 정전 시 유실 허용 폭 (§9.4) | 플랫폼 개발·운영 조직 | 1.5차 | **종결**: NORMAL 1초 + 커밋 뒤 PUBACK 채택 (B02). 정전 시험(S3-09)으로 확인만 남음 |
| O-03 | 브리지 이중화 방식 (Compose 운영 여부 포함) | 플랫폼 개발·운영 조직 | 1.5차 | **일부 종결**: Compose는 Kafka 컨슈머 그룹 리더 선출로 구현. 운영 설치 형태(Compose 인정 여부)는 O-25로 넘김 |
| O-04 | 사이트 브로커 제품·라이선스 계약 형태 | 플랫폼 개발·운영 조직 | 1.5차 | 미결 |
| O-05 | 인증서 도메인, NameConstraints, EST 최초 인증, PKI 연동 API | 정보보안 조직 | 1.5차 | 미결 (B04 선행 조건) |
| O-06 | 그룹사 간 라이선스 이용 범위 | 법무 | 1.5차 | 미결 |
| O-07 | 추가 드라이버 우선순위 (LS, CIMON, RTDE, S7, MC) | IoT 관리부서, 과제 조직 | 1.5차 | 미결. SDK·안내서·TCK가 준비돼 착수 장벽은 낮아짐 |
| O-08 | 고주기 데이터 처리안 (§9.5) | 과제 조직, 데이터표준 담당 조직 | 1.5차 | 미결 |
| O-09 | 간이 레지스트리를 C11로 옮기는 시점 | 플랫폼 개발·운영 조직 | 2차 | 미결. C11 코드는 준비됨 (X25) |
| O-10 | 시계열 DB 제품, 멱등 적재 방식 | 데이터표준 담당 조직 | 2차 | 미결. 멱등 키 `asset_id + metric_id + ts_ms` upsert는 구현. 제품은 `TimeSeriesSink` 뒤에서 교체 가능 |
| O-11 | AAS 서버 제품, ID 명명, semanticId 사전 | 데이터표준 담당 조직 | 3차 | 미결 |
| O-12 | UNS 계층 레벨·slug 규칙·보안 등급 | 데이터표준 담당 조직, 정보보안 조직 | 2차 | 미결 (C13 `asset_node` 5단·`std_metric` UNS 조각은 구현 기준으로 씀) |
| O-13 | LoRa(LMS) 연계 경로: `lora` 드라이버 팩 또는 D형 | 과제 조직 | 1.5차 | 미결 |
| O-14 | 이동 설비의 PLC 배치 (§6.8) | 과제 조직, 설비 제어 담당 | 1.5차 | 미결. 안 1의 바탕인 `metric_binding` 유효기간은 C13에 구현 |
| O-15 | PLC SourceTimestamp 보존 여부 | 데이터표준 담당 조직 | 2차 | 미결 |
| O-16 | 발송 후 명령 취소 도입 여부 | 현장 안전 담당 | 3차 | 미결 |
| O-17 | L3 명령 원격 허용 여부 | 현장 안전 담당 | 별도 | 미결 |
| O-18 | R&R 확정, 데이터표준 담당 조직으로의 이관 시점 | 경영층 | — | 미결 |
| O-19 | 등록 꾸러미 전달 수단과 현장 반입 절차, 골든 이미지 공용 범위 | 정보보안 조직, 플랫폼 개발·운영 조직 | 1.5차 | 미결. 2027-01-01 등록 코드(8자, 말이나 메모로 전달)를 더했고 2027-01-02에 꾸러미(파일·표준 입력)와 토큰 직접 입력을 없애 등록 코드가 유일한 전달 수단이다. QR 없음 — 반입 절차 결정은 그대로 남음 |
| O-20 | 드라이버 검수 담당과 처리 기한, 벤더 제출물 범위(소스 필수 여부) | 플랫폼 개발·운영 조직, 정보보안 조직 | 1.5차 | 미결 |
| O-21 | 명령 링크의 남는 위험(§6.5.2, 검수 통과 코드의 명령 영역 밖 쓰기) 수용 여부, L3 명령의 링크 제한 | 현장 안전 담당 | 1.5차 | **미결 (보류)**. 구조는 구현됨. 링크별 목적지 제한(X19)이 아직 없어 방어 ③이 빠진 상태로 판단해야 함 |
| O-22 | 기존 3종(opcua·modbus·lora)을 드라이버 팩으로 옮기는 시점 | 플랫폼 개발·운영 조직 | 1.5차 | **종결**: v2.2에서 공식 팩으로 옮김, v2.3에서 2.0.0 |
| O-23 | 네이티브 라이브러리가 필요한 드라이버(시리얼, 벤더 SDK)의 예외 승인 기준 | 정보보안 조직 | 1.5차 | 미결. 현재 `native: true`는 C15·수집 호스트·TCK가 일률 거부 |
| O-24 | 엣지 로컬 계정으로 대시보드에서 할 수 있는 변경 조작의 범위 (서비스 재시작 포함 여부) | 플랫폼 개발·운영 조직, 과제 조직 | 1.5차 | **구현으로 정함, 승인 대기**: root(euid 0)만 `s`·`r`·`x`, `x`는 서비스 이름 입력, 모두 감사 기록 |
| O-25 | 운영 설치 형태: Compose를 운영으로 인정할지, Kubernetes(Helm·Strimzi)로 갈지. 브리지 리더 선출 방식(Kafka 그룹 vs Lease)이 이에 따라 갈림 | 플랫폼 개발·운영 조직 | 1.5차 | 신규 (구 I-02) |
| O-26 | 브리지 백필 허가의 "백필이 필요한 엣지" 판정 기준(헬스 `journal_unsent`, 최근 `tier=backfill` 트래픽, 창 30초) 승인 | 플랫폼 개발·운영 조직 | 1.5차 | 신규. 사양에 없어 구현이 정함 |
| O-27 | 허브 C12 상태 모델(`DEGRADED`·`MAINTENANCE`, `StateRecord`)을 계약 `DeviceState`에 반영할지 | 데이터표준 담당 조직, 플랫폼 개발·운영 조직 | 2차 | 신규 (X24) |
| O-28 | 엣지 egress 강제 방식: C15가 nftables(DOCKER-USER) 규칙을 렌더링할지, 골든 이미지의 정적 규칙 + 사이트 방화벽으로 둘지 | 정보보안 조직, 플랫폼 개발·운영 조직 | 1.5차 | 신규 (X19, O-21과 연결) |
| O-29 | Kafka 콘솔의 슈퍼유저 인증서 사용 방식 (X9) | 정보보안 조직 | 1.5차 | 신규 (구 I-04) |

> 조직명은 역할 기준 표기다. 실제 담당 팀은 R&R 확정 시 기입한다.

---

## 부록 A. 반영한 프로젝트 대화

| 주제 | 반영 위치 | 채택 여부 |
|---|---|---|
| 디커플링 설계, K3s → Docker Compose | §1, §6 | 채택 (v0.2-C) |
| 식별자 주입·UNS·AAS 재설계, 아키텍처 v1.0 확정, 파트 분할 | §3–§5, §8 | 채택 (v1.0, 코드) |
| 사이트 브로커 EMQX Enterprise 가정 | §7 | 채택 |
| 사업부별 / 전사 통합 EMQX, UNS 생성 위치 | §2.3, §8.5 | 제안 |
| 디바이스 고유번호 전달 구조 | §4.3 | 설명 |
| 엣지 연산, 전단 엣지 | §6.7 | 제안 |
| NTP·PTP | §9.6 | 제안 |
| 시간·결과 결정성, 제어 보완 스펙 | §10.2 | 제안 (문서 작성됨) |
| 로컬 버퍼 엔진 선택 | §9.2 | 채택 (SQLite, 코드) |
| 장비 인증서 PKI (OpenBao) | §11.3 | 별도 과제, 도메인 미결 |
| 엣지 메시지 소실 방지 (저널·샘플링·백필) | §9.3–§9.4 | 채택 (추가 명세), v2.2에서 코드 반영 (단위 시험만) |
| 타 시스템 MQTT 릴레이 → 가상 엣지 | §6.6 | 채택 (추가 명세), 코드 미반영 |
| 엣지 프레임워크, C15 자체 갱신 | §12.3, §15 X12 | 제안 |
| EMQX 연결 수·TPS, 브리지 이중화 | §7.4–§7.5 | 제안 (이중화는 v2.2에서 Compose 방식으로 구현) |
| 시뮬레이터·수집기 구조 (드라이버, 포트, 이미지) | §6.5 | 설명 + 제안 |
| 산업용 프로토콜 대상 범위, RTDE 고주기 | §6.5, §9.5 | 제안 |
| 수집 모듈 컨테이너 배포 | §12.2 | 설명 |
| 시험 환경 배치 (서버 2대 + NAS) | §12.6 | 제안 |
| 이동 용접로봇과 PLC 배치 | §6.8 | 검토 중 |
| DinD 다중 엣지, 대시보드 CLI, 수동 동기화·갱신, 수집 모듈 jar 배포 | §6.5.1, §6.5.2, §6.9, §12.7 | 채택 (2026-12-31 결정 4건: 검수 후 플랫폼 서명, C04 검증 후 쓰기 대행(v2.3에서 명령 링크로 대체), 엣지마다 전용 설비 호스트, 수동 실행은 엣지 CLI만). v2.2·v2.3에서 구현 |
| 수집기 일반화·명령 링크 분리 (B16) | §6.5.1, §6.5.2, §11.4 R13 | 채택 (결정 D-1–D-9), v2.3 코드 반영 |

## 부록 B. 변경 이력

| 버전 | 일자 | 내용 |
|---|---|---|
| v0.2-C | 2026-11-24 | 엣지 실행 환경을 Docker Compose로 정한 개발 스펙 |
| v0.3 | 2026-11-29 | 식별자 주입, 유실 방지, UNS·AAS 계층 |
| v1.0 | 2026-11-30 | EMQX 가정, ext 수용, C15 부트스트랩·번들 2종, SQLite 저널, 파트 5개 분할 |
| v2.0 | 2026-12-30 | 1차 개발 코드 기준으로 전면 재작성. 구현·설계·제안 상태 구분, 추가 명세 3건 흡수, 실행 유형 D·ext 수용 정리, 혼잡 대응 정합안, 1.5차 단계 신설, 코드↔문서 차이표 |
| v2.1 | 2026-12-30 | §5.3에 운영 골든 이미지 등록의 빈 구간과 보완 방향 추가, O-19 추가 |
| v2.2 | 2026-12-31 | 수집 모듈 jar 배포(드라이버 팩)와 쓰기 대행(§6.5.1–6.5.2), 엣지 CLI 대시보드와 수동 동기화·갱신(§6.9), DinD 다중 엣지 환경(§12.7), 배포 아티팩트 3종(§12.1), R12, X13–X17, O-20–O-24 추가. "드라이버별 이미지 분리"안 폐기 |
| v2.3 | 2026-12-31 | B16 반영: 계약 2.0 (장치·태그 필드 정규형, 팩 스키마 필수, 커넥터 스키마 프로파일 v1), 수집 드라이버 읽기 전용, PLC 쓰기를 C04 명령 링크로 분리(§6.5.2 대체), R13, 배포 아티팩트 4종, 로컬 버스 무재시작(SIGHUP), X15·X16 정리, X18, O-21 개정 |
| v2.4 | 2026-12-31 | 최종 구현 반영 (`main` `ba12698`): 상태 표기를 코드·수용 기준에 맞춤 — §2.1·§3(허브 서비스 C09·C11–C14 [부분], C01·C04 팩 구조, C07 Compose 이중화 [구현]), §5.3 온보딩 빈 구간 현황, §6.2 정적 수집 서비스 제거, §6.5.2·§6.9·§12.7 [구현], §7.4 K8s 정정, §8.2–§8.5 리더 토픽·허브 주체·소비 계층, §9.2–§9.4 B02 반영과 결정, §11 egress·폐기 대체, §12 아티팩트·관측·개발 대체, §13 실측값 표, §14 완료분과 남은 일, §15 X1·X2·X3·X8·X13–X17 해소와 X19–X27 추가, §16 O-02·O-22 종결, O-03 일부 종결, O-24 구현으로 정함, O-25–O-29 추가. 근거 한계(소스 미열람) 문구 삭제. 짝 문서를 구현 사양서 v2.3으로 |
| v2.5 | 2026-12-31 | 점검 반영 (`AUDIT-2026-12-31.md`): §11.5 로컬 버스 엣지별 계정(번들 3.1.0, 에이전트 2.1.0, `c01` 삭제, C05 `conn` 대리 발행), §11.6 접속 금지 규칙(금지 중 갱신 403, 토큰 등록 발급만 해제), §11.7 운영 설치 거부 규칙. 정정: §4.2 식별자 규칙의 강제 지점, §6.2 `vendor-*` 프로파일, §7.1 8884 사용 주체, §7.6 갱신 검사 순서, §7.7 감사 범위·409, §8.2 `iiot.device.state` 키, §8.5 C09·C12 동작, R1–R13 표기. 용어 통일(수집 드라이버 팩, 배포 에이전트, 레지스트리 미러·간이 레지스트리 구분 — `docs/glossary.md`). §15 X30 일부 해소, X31–X40 추가. 짝 문서를 구현 사양서 v2.4로 |

## 부록 C. 참고 규격

- Eclipse Sparkplug Specification 3.0.0
- MQTT Version 5.0 (OASIS)
- RFC 7030 Enrollment over Secure Transport
- RFC 7515 JSON Web Signature, RFC 8037 (EdDSA in JOSE)
- OCI Distribution Specification, Compose Specification
- ISA-95 / Purdue Enterprise Reference Architecture
