# IIoT 표준 플랫폼 아키텍처 (가칭 IREX)

| 항목 | 내용 |
|---|---|
| 문서 버전 | v2.3 (초안) |
| 작성일 | 2026-12-31 |
| 작성 조직 | 시스템아키텍처팀 |
| 기준 코드 | `github.com/tuchy81/myiotsimulator` `main` (1차 개발 v1.0, 스펙 04·05는 v1.1) |
| 대체 문서 | 아키텍처 v1.0 (2026-11-30), 개발 스펙 v0.2 / v0.2-C |
| 흡수한 추가 명세 | 업링크 전송 신뢰성 v0.1, 실행 유형 D 가상 엣지(RabbitMQ·InfluxDB) v0.1, 제어 평면 보완 스펙 v0.1 |
| 짝 문서 | `../specs-v2.2/iiot-implementation-spec.md` (구현 사양서 v2.2), `../specs-v2.2/B16-collector-generalization.md` (B16 사양), `../specs-v2.2/INTERFACES-v2.3.md` |
| v2.3 변경 | 계약 2.0: 수집 드라이버 읽기 전용·설정 정규형·팩 스키마 필수, PLC 쓰기는 명령 링크로 분리 (§6.5.1, §6.5.2, §10.1, §11.2, §11.4, §12.1, §15, §16) |
| 상태 | 검토용 초안. 수치는 기본값 제안이며 파일럿 실측 후 확정 |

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

- 코드 근거: 저장소 루트·파트별 `README.md`, `build-support/CONVENTIONS.md`, `docs/specs-v1.0/`의 아키텍처 v1.0·스펙 00, `bundle/compose.yaml`, `dev/compose.dev.yaml`, `catalog/topics.yaml`, `catalog/acls.yaml`, `install/site.yaml`, `install/kafka-area.yaml`, `templates/emqx.conf.tmpl`, `templates/acl.conf.tmpl`, `integration/up.sh`, `hub-stubs/config/bindings.yaml`
- 한계 1: 조직 설정으로 GitHub 커넥터가 꺼져 있어 저장소를 세션에 붙이지 못했다. 위 파일을 웹으로 한 건씩 읽었고, **Java·Go 소스 파일 본문은 직접 열지 못했다.** 클래스 이름은 README에 적힌 것만 썼다.
- 한계 2: 읽은 내용은 2026-12-07 시점 저장본이다. 그 뒤 커밋은 반영되지 않았다.
- 대화 근거: 프로젝트 내 대화 약 20건(부록 A). 대화에서 Claude가 낸 안은 사용자가 채택을 밝힌 경우만 [설계]로, 나머지는 [제안]으로 적었다.

---

## 1. 목표·범위·원칙

### 1.1 목표

- 엣지(현장 수집·제어)와 데이터 허브를 **연계 계약**만으로 연결한다. 한쪽의 제품·배포·장애·조직 변경이 다른 쪽에 전파되지 않게 한다.
- 엣지 솔루션 교체 이력(ThingWorx → IoTGate → Edgewise)의 반복 비용을 "엣지 + 계약 검수" 범위로 한정한다.
- 플랫폼의 자산은 제품이 아니라 **산업 데이터 표준과 데이터 흐름 표준**이다. 엣지는 상용 SW를 쓸 수 있다.

### 1.2 범위

| 구분 | 1차 (구현됨) | 2차 이후 |
|---|---|---|
| 데이터 평면 | 설비 → 엣지 → 사이트 브로커 → 브리지 → 사업부 Kafka `iiot.raw` | 표준화(`iiot.std`), 싱크, UNS, AAS |
| 제어 평면 | 엣지 G4 검증, PLC 핸드셰이크, ACK 왕복 (명령 발행은 시험 도구) | 명령 서비스 C10(G1–G3), 승인, 감사 |
| 관리 평면 | 헬스 `_sys/*`, 섀도 일부, 간이 레지스트리(사이트 콘솔), 인증서 등록 | C11, C12, 알람 |
| 설치·운영 | Docker Compose 설치, 사이트 콘솔 D1–D10, Kafka 콘솔 K1–K10 | Helm·Strimzi, 이중화, 골든 이미지 |

### 1.3 원칙

| # | 원칙 | 수준 |
|---|---|---|
| 1 | OT로 들어오는 연결은 0개다. 모든 연결은 하위 → 상위로 열고, 하향 데이터는 이미 열린 연결의 응답 방향으로 간다 | MUST |
| 2 | 사이트 브로커 구간은 스펙 00 형식만 쓴다. 수집은 Sparkplug B, 명령·섀도·데이터 ack는 `iiot/v1` 확장 | MUST |
| 3 | 엣지에서 상위망으로 나가는 컨테이너는 C03 하나, 호스트에서는 C15 하나다 | MUST |
| 4 | 중간 구간은 신뢰하지 않는다. 명령 서명은 C10이 만들고 C04만 검증한다 (종단 간 서명) | MUST |
| 5 | 식별자는 원본 한 곳에서만 정한다. 엣지 ID는 등록값, 자산 키·UNS·AAS는 C13 | MUST |
| 6 | 멈춘 구간의 바로 앞 단계가 데이터를 보관한다. 엣지 저널 72시간, `iiot.raw` 7일, `iiot.std` 30일 | MUST |
| 7 | 엣지에는 C15만 사람이 설치한다. 나머지는 C15가 서명된 번들과 서명된 드라이버 팩(수집 모듈 jar)으로 설치·갱신한다 | MUST |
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
    C01["C01 수집 커넥터"] --> C02["C02 로컬 버스"]
    C02 <--> C03["C03 업링크 + 저널"]
    C05["C05 헬스·섀도"] --> C02
    C02 --> C04["C04 명령 에이전트"]
    C15["C15 배포 에이전트 (호스트)"]
  end
  subgraph L35["L3.5 DMZ (Compose 프로젝트 iiot-site)"]
    C06["C06 사이트 브로커 EMQX"]
    C07["C07 사이트 브리지"]
    C20["C20 인증서 등록 프록시"]
    C08["C08 예외 어댑터"]
    REG["레지스트리 미러"]
    SC["사이트 콘솔 D1-D10"]
  end
  subgraph L4["L4 사업부 IT (Compose 프로젝트 iiot-kafka)"]
    K[("사업부 Kafka KRaft")]
    KC["Kafka 콘솔 K1-K10"]
    HUB["허브 서비스 C09-C14, C16-C19"]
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

| 계층 | 구성 | 1차 구현 상태 |
|---|---|---|
| L0–L1 설비 | PLC, 센서. 개발에서는 설비 시뮬레이터 | [구현] 시뮬레이터 |
| L2 엣지 | C01–C05, 업링크 저널, C15 | [구현] (TPM 제외) |
| L3.5 DMZ | C06, C07, C08, C20, 레지스트리, 사이트 콘솔 | [구현] (이중화·NTP·로그 수집기 제외) |
| L4 사업부 IT | Kafka, 토픽·ACL 카탈로그, Kafka 콘솔 | [구현] 단일·3노드 Compose |
| L4 허브 서비스 | C09–C14, C16–C19 | [부분] stub만 |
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
| — | 설비 시뮬레이터 | L0–L1 | Java 21, Spring Boot 3.3.5, Milo 0.6.14, 자체 Modbus 서버, Vue 3 | [구현] | `l1-equipment/spec01-equipment-simulator/` |
| C01 | 수집 커넥터 | L2 | 현재: Java, 이미지 1개에 드라이버 3종(opcua·modbus·lora) 내장. 목표: 수집 호스트 이미지 + 드라이버 팩(jar) (§6.5.1) | [구현] 내장형 / [설계] jar 배포 | `…/spec03-edge-runtime/collector/` |
| C02 | 로컬 버스 | L2 | Mosquitto, 서비스별 계정·ACL | [구현] | `…/localbus/` |
| C03 | 업링크 에이전트 | L2 | Java, 계약 라이브러리 `SparkplugCodec`, SQLite 세그먼트 저널 | [구현] | `…/uplink/` |
| C04 | 명령 에이전트 | L2 | Java, `G4Verifier`, `plc/Handshake` | [구현] | `…/cmd-agent/` |
| C05 | 헬스·섀도 에이전트 | L2 | Java, `SysBuilder`, `ShadowPolicy` | [구현] | `…/health-agent/` |
| C15 | 배포 에이전트 `iiot-agent` | L2 호스트 | Go, systemd, OCI 클라이언트·서명 검증 자체 구현 | [구현] (TPM 미구현) | `l2-edge/host/spec02-deploy-agent/` |
| C06 | 사이트 브로커 | L3.5 | 운영 EMQX Enterprise 가정, 개발 `emqx/emqx:5.8.3` | [부분] | `l35-dmz/spec04-site-stack/install/` |
| C07 | 사이트 브리지 | L3.5 | Java, Spring Boot, Spring Kafka | [구현] (단일 인스턴스) | `…/spec04-site-stack/bridge/` |
| C08 | 예외 어댑터 | L3.5 | Java, `ext/v1/#` → 가상 엣지 `EXT-{이름}-01` | [구현] | `…/ext-adapter/` |
| C20 | 인증서 등록 프록시 | L3.5 | Java, EST(RFC 7030) 중계 | [부분] `ra.mode: dev`만 검증 | `…/est-proxy/` |
| — | 사이트 콘솔 + 간이 레지스트리 | L3.5 | Spring Boot + PostgreSQL 16 + Flyway, Vue 3 | [구현] (화면 조작 미확인) | `…/console/` |
| — | 사업부 Kafka | L4 | `apache/kafka:3.9.0` KRaft, mTLS, StandardAuthorizer | [구현] | `l4-it/spec05-kafka-area/` |
| — | Kafka 콘솔 | L4 | Spring Boot 3 + PostgreSQL 16, Vue 3 | [구현] | `…/spec05-kafka-area/console/` |
| C09 | 수집 서비스 | L4 | Kafka Streams 예정 | [부분] stub | `l4-it/hub-stubs/` |
| C10 | 명령 서비스 | L4 | Spring Boot, OPA, KMS/HSM | [설계] | — |
| C11 | 디바이스 레지스트리·섀도 | L4 | Spring Boot, PostgreSQL, Redis | [설계] 1차는 사이트 콘솔이 대신 | — |
| C12 | 상태 서비스 | L4 | Kafka Streams | [설계] | — |
| C13 | 자산·태그 레지스트리 | 그룹 원본 + 사업부 복제 | Spring Boot, PostgreSQL | [부분] 정적 파일 `bindings.yaml` | `l4-it/hub-stubs/config/` |
| C14 | 싱크 | L4 | Kafka Connect, 시계열 DB upsert | [부분] 메모리 보관 stub | `l4-it/hub-stubs/` |
| C16 | UNS 퍼블리셔 | L4 | `iiot.std` → UNS 경로 | [부분] REST 노출 stub | `l4-it/hub-stubs/` |
| C17 | UNS 브로커 | L4 | 읽기 전용 MQTT | [설계] | — |
| C18 | AAS 동기화 | L4 | `iiot.std` → Submodel | [부분] stub | `l4-it/hub-stubs/` |
| C19 | AAS 서버 | L4 | 제품 미정 | [설계] | — |
| C21 | 엣지 분석 앱 | L2 | 로컬 버스의 가상 장치로 취급 | [제안] | — |

- C08 정의가 바뀌었다. v0.2는 "OPC UA·REST 폴링 → Kafka 직접 발행"이었고, 코드는 "`ext` 리스너로 들어온 일반 MQTT를 가상 엣지 노드의 Sparkplug로 재발행"이다. 허브가 보는 형식은 같다.
- 엣지 분석 앱은 이전 대화에서 "C16"으로 불렀으나, v1.0에서 C16이 UNS 퍼블리셔로 확정돼 C21로 다시 매겼다.
- 타 시스템 연계 커넥터(이전 표기 C01')는 C01의 드라이버 팩 하나(`amqp`)로 본다 (§6.6).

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
| `group_id` (사이트 코드) | `{법인}-{사업부코드}-{위치코드}`, 정규식 `^[A-Z][A-Z0-9]{1,7}-[A-Z][0-9]{2}-[A-Z][0-9]{2,3}$` | `HHI-D01-P03` |
| `edge_node_id` | `{부서코드}-EDGE-{3자리}` | `WELD-EDGE-012` |
| `device_id` | `^[A-Z0-9-]{1,32}$`. 등록 때 사람이 정함 | `PLC-03` |
| 자산 ID | `AST-` + 6자리 일련번호. 위치·조직 코드 금지 | `AST-000731` |
| 브리지 호스트 ID | `bridge-{group_id}` | `bridge-HHI-D01-P03` |
| 가상 엣지(ext) | `EXT-{소스이름}-01` | `EXT-LORA01-01` |
| 명령 서명 키 ID | `cmd-sign-{연도}q{분기}` | `cmd-sign-2026q4` |

### 4.3 주입 경로

| 경로 | 흐름 | 상태 |
|---|---|---|
| 엣지 ID | 등록 → 1회용 토큰(24시간) → C15가 CSR(`CN={edge}`) 제출 → C20이 등록값으로 OU·SAN 채움 → 인증서 `CN=WELD-EDGE-012, OU=HHI-D01-P03`, `SAN URI:urn:iiot:HHI-D01-P03:WELD-EDGE-012` → C03이 인증서에서 `{G}`·`{E}` 읽음 | [구현] 개발 CA |
| 브로커 ACL | EMQX가 DN의 CN·OU를 `client_attrs.edge`·`grp`로 뽑아 ACL 자리표시자에 씀. SAN은 쓰지 못해 OU로 대신함 | [구현] |
| 접속 주소 | 엣지 설정 번들의 `brokerUrl` → C15가 `.env`의 `IIOT_BROKER_URL`로 렌더링. IP가 아닌 사이트 DNS 이름(`mqtts://mqtt.p03.local:8883`) | [구현] |
| 자산 키·UNS·AAS | C13 → C09·C16·C18 캐시, `iiot.registry.change`로 갱신 | [부분] 정적 파일 |

- 엣지에 사람이 넣는 값은 4개다: 엣지 ID, 1회용 등록 토큰, 레지스트리 미러 주소, 등록 프록시 주소.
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

1. 사이트 콘솔에서 엣지를 등록하고 엣지 설정(`edge-config.yaml`)을 작성·게시한다.
2. 1회용 등록 토큰을 발급한다 (24시간, SHA-256 해시만 저장).
3. 엣지 PC에서 `iiot-agent enroll --edge … --registry … --ra … --token -` 를 1회 실행한다.
4. C15가 키를 만들고 C20에 CSR을 낸다. 인증서의 CN·OU·SAN을 검증한다.
5. C15가 엣지 설정 번들과 공통 배포 번들을 받고, 서명·정책(R1–R11)·`minAgentVer`를 검사한다.
6. `.env`와 커넥터 파일을 렌더링하고 `docker compose up -d --wait`로 기동한다.
7. 헬스 게이트(기본 120초)를 통과하면 완료다. 이후 5분마다 동기화, 만료 30일 전 인증서 갱신.

운영 골든 이미지에서의 빈 구간 (상세는 구현 사양서 §4.7, 보완 사양 B14)

| 빈 곳 | 현재 | 보완 방향 [제안] |
|---|---|---|
| 키 보관 | 운영 빌드는 TPM 키 공급자가 없어 등록이 멈춤. 개발은 PEM 파일 | TPM 공급자 구현 (선행 조건) |
| 골든 이미지 | 레시피만 있고 빌드한 적 없음. 신뢰 앵커를 누가 넣는지 미정 | 이미지에 `cosign.pub`·`ca-roots.pem` 포함, 전 사이트 공용 |
| 현장 입력값 | 엣지 ID, 토큰, 레지스트리 주소, RA 주소 4개를 따로 입력 | 콘솔이 내는 **등록 꾸러미** 1개로 통합 |
| 사전 점검 | 없음 | `iiot-agent preflight` (TPM, 시각, 이름 해석, 도달성, 디스크) |
| 재등록·해제 | 명령 없음. 디스크 교체 시 409에서 막힘 | `reenroll`, `unenroll`, 콘솔 쪽 `reissue`(폐기 + 재발급) |
| 사이트 쪽 조작 | 콘솔 화면·REST만 | `iiot-site edge` 명령 |
| 폐기 | 브로커가 폐기 인증서를 만료 전까지 받음 | CRL·OCSP 확인 (§11.3) |

- 사람이 들고 이동하는 비밀은 1회용 토큰뿐이다. 개인키는 엣지 TPM에서 만들고 밖으로 나가지 않는다. (MUST)
- 동기화(5분)와 인증서 갱신(만료 30일 전)은 자동 주기와 별개로 엣지 CLI에서 즉시 실행할 수 있다 (§6.9). 사이트 콘솔에서 원격으로 실행하는 경로는 두지 않는다. 계약 채널을 늘리지 않기 위해서다.
- 용어: 엣지 정보를 바꾸는 곳은 사이트 브로커가 아니라 **사이트 콘솔**(간이 레지스트리)이다. 콘솔이 엣지 설정을 서명해 레지스트리 미러에 게시하고, 엣지의 C15가 그것을 가져간다. 브로커는 이 경로에 관여하지 않는다.

---

## 6. 엣지

### 6.1 구조

| 구분 | 내용 |
|---|---|
| 호스트 | Linux LTS, 디스크 암호화, TPM 2.0, Docker Engine + Compose v2, C15(systemd), chrony, Fluent Bit, nftables |
| 컨테이너 | Compose 프로젝트 `iiot-edge`. 서비스 `localbus`, `uplink`, `health`, `cmd`, `collector-opcua`, `collector-modbus`, `collector-lora` |
| Docker 소켓 | C15만 접근 (MUST) |
| 포트 게시 | 없음. 모든 서비스가 클라이언트로만 동작 (MUST, R2) |

### 6.2 프로파일과 자원 한도 (`bundle/compose.yaml`)

| 서비스 | 프로파일 | 네트워크 | cpus / mem | `oom_score_adj` |
|---|---|---|---|---|
| `localbus` | `core` | `edge-internal` | 0.5 / 256m | −300 |
| `uplink` | `core` | `edge-internal`, `edge-uplink` | 1.0 / 2g | −300 |
| `health` | `core` | `edge-internal` | 0.5 / 512m | 0 |
| `cmd` | `cmd` | `edge-internal`, `edge-ot` | 1.0 / 1g | −500 |
| `collector-opcua` | `conn-opcua` | `edge-internal`, `edge-ot` | 1.0 / 1g | 0 |
| `collector-modbus` | `conn-modbus` | `edge-internal`, `edge-ot` | 0.5 / 512m | 0 |
| `collector-lora` | `conn-lora` | `edge-internal`, `edge-ot` | 0.5 / 512m | 0 |

- 엣지별로 켤 프로파일은 엣지 설정 번들의 `profiles`가 정한다. 공통 배포 번들은 모든 사이트에서 같다.
- 위 표의 `collector-*` 3행은 현재 코드 기준이다. jar 배포로 바꾸면 수집 서비스는 프로파일이 아니라 엣지 설정의 `drivers` 목록으로 정해지고, 드라이버마다 `collector-{이름}` 컨테이너가 하나씩 생긴다 (§6.5.1).
- `edge-internal`은 `internal: true`다. 상위망으로는 `uplink`만, 설비망으로는 `cmd`와 `collector-*`만 나간다.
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
| A 표준형 | 산업용 PC + 표준 커넥터 + 표준 에이전트 | 가능 | [구현] |
| B 상용 혼합형 | 상용 SW + 표준 에이전트. 컨테이너 설치 SW는 로컬 버스 MQTT, 네이티브·VM 설치 SW는 OPC UA로만 출력 | C04 경유 시 가능 | [설계] `vendor-*` 어댑터 없음. 쓰기 대행 규칙은 §6.5.2와 같음 |
| C 설비 직결형 | 장비 내장 MQTT가 사이트 브로커에 직접 연결 (Sparkplug 충족 시) | 불가 | [설계] |
| D 시스템 연계형 | VM + 연계 커넥터 + C02·C03·C05. C04 없음 | 불가 | [설계] §6.6 |
| ext 수용 | 일반 MQTT 장치 → `ext` 리스너 8885 → C08이 가상 엣지로 변환 | 불가 | [구현] |

### 6.5 수집 드라이버

| 드라이버 | 방식 | 상태 | 비고 |
|---|---|---|---|
| OPC UA | 구독 | [구현] | 보안 정책 None만 지원 |
| Modbus TCP | 연속 주소 묶음 폴링 | [구현] | REAL은 2워드 big-endian |
| LoRa | LNS(ChirpStack 계열) MQTT 구독, `devEUI` → `device_id`, `ts`는 LNS 수신 시각 | [구현] | 무수신 판정 = 기대 주기 × 3. 명령 미지원 |
| S7, MC | — | [설계] | v0.2 스펙의 C01 범위였으나 코드 없음 |
| LS XGT | FEnet(TCP 2004 / UDP 2005), Cnet, Modbus 중 선택. XGK/XGI/XGB 주소 체계 구분 | [제안] | |
| CIMON | PLC/SCADA 구분, CPU·통신 모듈 확인 후 확정 | [제안] | |
| UR RTDE | 30004/TCP, 읽기 전용. 쓰기는 C04만 | [제안] | 고주기 처리 §9.5 |
| VDA 5050 | 제어 루프는 OT에 두고 C01이 읽기 전용 구독 (`conn-vda5050`) | [제안] | 2.x / 3.0 버전 미확인 |
| RTSP | C01 대상에서 제외. 영상은 별도 경로(오브젝트 저장) | [제안] | |
| Serial RF | 데이터 형식 확인 전까지 보류. LoRa 경로와 중복 여부 점검 | [제안] | |

- 프로토콜 → MQTT 변환은 2단계다. ① C01 드라이버 → 계약 JSON(`local/v1/raw/{deviceId}`, 프로토콜과 무관하게 한 형식), ② C03 → Sparkplug B. 장치별 차이는 코드가 아니라 매핑(`connectors/{deviceId}.yaml`)에 둔다.
- 프로토콜이 늘어도 엣지의 리슨 포트는 늘지 않는다. 늘어나는 것은 `edge-ot`에서 PLC로 나가는 목적지 포트다 (OPC UA 4840, Modbus 502, S7 102 등).
- 구조 보완: ① 드라이버 SPI 정의, ② 수집 모듈을 jar로 따로 배포(§6.5.1), ③ `edge-ot`를 드라이버별 네트워크로 나눠 최소 권한 적용. 이전에 검토한 "드라이버별 이미지 분리"안은 ②로 대체한다.

#### 6.5.1 수집 모듈 jar 배포 (드라이버 팩) [구현]

- 결정: 수집 모듈은 이미지에 굽지 않고 **jar로 따로 배포**한다. 새 프로토콜을 넣을 때 이미지와 공통 번들을 다시 만들지 않는다.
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

- 적용 단위는 (공통 번들, 엣지 설정, 드라이버 다이제스트 목록) 조합으로 넓어진다.
- 기존 3종(opcua·modbus·lora)도 같은 형식의 공식 드라이버 팩으로 옮긴다. 옮기기 전까지 `profiles`의 `conn-{이름}`은 `drivers`의 `{이름}`과 같은 뜻으로 읽는다.
- 한계: Java 21에서는 Security Manager가 폐지 예정이라 jar 단위로 권한을 가둘 수단이 없다. 격리는 컨테이너 경계(드라이버당 1개)와 검수에 의존한다.
- 영향: 드라이버 컨테이너가 재생성되는 수 초 동안 그 드라이버의 장치만 수집이 끊긴다. 재기동하면 `birth` → DBIRTH부터 다시 보낸다.

#### 6.5.2 PLC 쓰기: 명령 링크 [설계] (v2.3에서 "jar 드라이버의 쓰기 대행"을 대체)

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

- 남는 위험: 검수를 통과한 링크가 명령 영역 밖 주소에 쓰는 것을 실행 시점에 막을 기술 수단은 여전히 없다. 방어는 ① 2인 검수, ② PLC 인터록(G5), ③ 링크별 목적지 제한, ④ 링크가 필드 I/O만 하도록 줄인 인터페이스다. 수용 여부는 현장 안전 담당이 정한다 (O-21).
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
- LoRa는 LMS가 MQTT로 전송하는 구조다. LMS 브로커를 직접 구독하면 `conn-lora`, RabbitMQ 경유면 D형으로 본다. 어느 쪽인지는 미결(O-13).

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

### 6.9 엣지 CLI 대시보드와 수동 조작 [설계]

- 엣지 PC에 들어가 `iiot-agent ui`를 실행하면 전체 화면 대시보드가 뜬다. C15 바이너리에 들어 있고 별도 설치물이 없다.

| 영역 | 보여 주는 것 | 출처 |
|---|---|---|
| 머리줄 | 엣지 ID, 사이트, 상태(`RUNNING`·`DEGRADED` 등), 에이전트·번들·설정 버전, 시각 오차 | `state.json`, `host-metrics.json` |
| 수집 | 장치별 드라이버, 연결, 마지막 수집 경과, 태그 품질(GOOD/전체), 초당 건수, 오류 수 | `edge-status.json` (C05가 기록) |
| 업링크·저널 | 브로커 연결, 호스트 STATE, 저널 상태(`LIVE`·`HOLD`·`REPLAY`), 밀린 행, 잔여 시간, 삭제 누계 | `edge-status.json` |
| 서비스 | 컨테이너별 상태·헬스·재시작 횟수·CPU·메모리 | Docker |
| 인증서 | CN·OU, 일련번호, 만료일, 잔여일, 마지막 갱신 | 인증서 파일 |
| 동기화 | 마지막 결과, 다음 자동 실행까지 남은 시간, 대기·실패 조합 | `state.json` |
| 명령 | 로컬 스위치 상태, 최근 명령 결과 | `edge-status.json` |

| 키 | 동작 |
|---|---|
| ↑ ↓ / Tab | 목록 안 이동 / 영역 전환 |
| Enter / Esc | 선택한 서비스·장치의 상세 / 뒤로 |
| `s` | 지금 동기화 (확인 후 실행, 단계별 진행 표시) |
| `r` | 인증서 지금 갱신 (확인 후 실행) |
| `l` / `d` | 로그 보기 / 진단 파일 만들기 |
| `q` | 종료 |

- 상세 화면: 서비스(이미지·드라이버 버전, 헬스 이력, 자원 사용, 서비스별 지표, 최근 로그, 재시작), 장치(태그 품질 분포, 최근 오류 사유), 인증서, 동기화 이력.

| 원칙 | 수준 |
|---|---|
| C15는 컨테이너 내부망에 붙지 않는다. 수집·저널 상태는 C05가 `/run/iiot/status/edge-status.json`에 5초마다 써 주는 것을 읽는다 | MUST |
| 상태 파일이 15초 넘게 갱신되지 않으면 값 대신 "상태 정보 지연"을 표시한다. 오래된 값을 정상처럼 보여 주지 않는다 | MUST |
| 조회가 기본이다. 변경 조작(동기화, 갱신, 서비스 재시작)은 확인을 받고 로컬 감사 기록에 남긴다 | MUST |
| 수동 실행과 자동 주기는 잠금 하나를 같이 쓴다. 겹치면 수동 쪽이 기다렸다가 실행하거나 "진행 중"으로 끝낸다 | MUST |
| 수동 동기화가 끝나면 자동 주기는 그 시점부터 다시 5분을 센다 | SHOULD |
| 수동 갱신은 잔여일과 무관하게 즉시 한다. C20은 엣지당 갱신을 1시간 3회로 제한한다 | MUST |
| 터미널이 아닌 곳에서는 `--once`로 같은 내용을 글자로 한 번 출력한다 | SHOULD |

- 수동 동기화·갱신은 **엣지 CLI에서만** 한다. 사이트 콘솔 원격 실행은 넣지 않는다. 콘솔에서 바꾼 내용은 엣지에서 `s`를 누르거나 최대 5분을 기다리면 반영된다.
- 현재 코드에는 `iiot-agent sync`와 `renew` 명령이 이미 있다. 대시보드 화면, 상태 파일, 잠금, 갱신 횟수 제한이 새로 만들 것이다 (구현 사양서 B14).

---

## 7. 사이트 (DMZ)

### 7.1 브로커 리스너 (`emqx.conf.tmpl`)

| 리스너 | 포트 | 인증 | zone 설정 | 용도 |
|---|---|---|---|---|
| `ssl.edge` | 8883 | mTLS, CN = 사용자명 | `max_connections` 10000, `max_conn_rate` 10/s, `messages_rate` 2000/s | 엣지 C03 |
| `ssl.bridge` | 8884 | mTLS | `max_mqueue_len` 200000, `max_inflight` 1024, `force_shutdown` 힙 512MB·mailbox 300000 | 브리지 |
| `ssl.ext` | 8885 | TLS + 내장 DB 계정(`ext-` 접두어) | mountpoint `ext/v1/${username}/`, 패킷 64KB, 100/s | 일반 MQTT 장치 (예외) |

- 기본 리스너(tcp·ws·wss·ssl default)는 모두 끈다.
- 전역: `max_packet_size` 256KB, `session_expiry_interval` 2h, 권한 `no_match = deny`, `deny_action = ignore`.
- 브로커는 분기점이지 저장소가 아니다. 브리지 zone의 큐 200,000건은 복구 버스트 흡수용이다. 데이터 보관은 엣지 저널과 Kafka가 한다.

### 7.2 ACL (`acl.conf.tmpl`, 위에서부터 첫 일치 적용)

| 순서 | 주체 | 규칙 |
|---|---|---|
| 1 | 전원 | `spBv1.0/+/DCMD/#` 전부 거부 |
| 2 | `bridge-{site}` | 발행: `spBv1.0/STATE/bridge-{site}`, `spBv1.0/{site}/NCMD/+`, `iiot/v1/{site}/+/cmd/req`, `…/shadow/desired`. 구독: `spBv1.0/{site}/#`, `…/cmd/ack`, `…/shadow/reported` |
| 3 | `site-console-{site}` | 구독만: `spBv1.0/{site}/#`, `spBv1.0/STATE/#`, `site-console/authz/deny` |
| 4 | `ext-adapter-{site}` | 구독: `ext/v1/#`, 브리지 STATE. 발행: 등록된 가상 엣지별 규칙(콘솔이 생성) |
| 5 | `ext-*` 계정 | 발행만 허용, 구독 불가 |
| 6 | 엣지 (8883) | 자기 `${grp}`·`${edge}` 범위만. 발행: NBIRTH·NDATA·NDEATH, DBIRTH·DDATA·DDEATH, `cmd/ack`, `shadow/reported`. 구독: 브리지 STATE, NCMD, `cmd/req`, `shadow/desired` |
| 7 | 그 외 | 거부 |

- DCMD를 막는 이유: Sparkplug를 지원하는 상용 엣지 SW가 DCMD를 받아 PLC에 직접 쓰면 서명 검증(G4)을 우회한다.
- NDEATH는 Will이어도 엣지 자신의 발행 권한으로 검사되므로 발행 규칙에 넣는다.

### 7.3 브리지 (C07)

| 방향 | 입력 | 출력 | 비고 |
|---|---|---|---|
| 상향 | `DBIRTH`, `DDATA` | `iiot.raw.{site}` | 바이트 원본 |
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

### 7.4 브리지 이중화

| 환경 | 방식 | 상태 |
|---|---|---|
| Kubernetes | active-standby, Lease 리더 선출. 액티브만 구독·STATE 발행 | [설계] `LeaderElector` 클래스 있음, Compose에서 `POST /admin/failover`는 409 |
| Docker Compose | Kafka 컨슈머 그룹 리더 선출. 토픽 `iiot.bridge.leader.{site}`, `session.timeout.ms=10000`, `heartbeat.interval.ms=3000`, `max.poll.interval.ms=15000` | [제안] |
| 처리량 초과 시 | `group_id`를 나눠 브리지를 여러 쌍으로 분할 + 교차 standby | [제안] |

- active-active 공유 구독은 쓰지 않는다. Sparkplug `seq` 검증은 엣지 노드별 메시지가 한 인스턴스에 순서대로 들어와야 한다.
- 이중 액티브 방지 [제안]: 리더 갱신 실패 시 스스로 MQTT 연결을 끊고, 두 인스턴스가 같은 Client ID를 써서 브로커가 한쪽을 밀어내게 한다.
- 스탠바이는 `iiot.device.birth.{site}`를 소비해 BIRTH 캐시를 미리 채운다 [제안].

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
| `POST …/simplereenroll` | 기존 인증서 mTLS | 갱신 |

- 검사 순서: 토큰(401) → CSR CN = 토큰의 엣지(403) → 기존 유효 인증서(409) → 발급. PKI 장애는 503 + `Retry-After: 300`, 토큰 미소모.
- 키는 ECDSA P-256만 받는다. 유효기간 365일.
- C20은 발급 권한이 없는 중계자다. `ra.mode: pki`의 PKI API는 가정한 REST 계약이며 미검증이다.

### 7.7 사이트 콘솔

- 화면 D1–D10: 설치 점검(마법사 6단계), 엣지 목록·상세(메시지 흐름 추적), 브로커(설정 어긋남·retained·세션 큐·한도), 브리지, 인증서, 배포, 레지스트리 미러, 예외 소스, 경보·감사.
- `site.yaml`이 설정 원본이다. 브로커를 제품 대시보드에서 직접 바꾸면 "설정 어긋남" 경보로 잡고 되돌린다.
- 역할 `viewer` < `operator` < `admin`. GET이 아닌 모든 `/api/**` 요청을 감사 기록한다.
- 간이 레지스트리가 1차의 C11 역할(엣지 등록, 토큰, 엣지 설정 게시)을 한다. 2차에 C11로 옮긴다 (O-09).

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
| 공용 | `iiot.device.lifecycle` | `edgeNodeId[/deviceId]` | 6 | 7일 | delete | C07 → C12 |
| 공용 | `iiot.device.health` | `edgeNodeId` | 6 | 7일 | delete | C07 → C12 |
| 공용 | `iiot.device.state` | `edgeNodeId[/deviceId]` | 6 | — | compact | C12 → C10, C16 |
| 공용 | `iiot.device.shadow.reported` | `edgeNodeId` | 6 | — | compact | C07 → C11 |
| 공용 | `iiot.cmd.result` | `commandId` | 6 | 30일 | delete | C07 → C10 |
| 공용 | `iiot.cmd.audit` | `commandId` | 6 | 365일 | delete | C10 → 감사 싱크 |
| 공용 | `iiot.uns.state` | UNS 경로 | 12 | — | compact | C16 → C16 복구 |
| 공용 | `iiot.registry.change` | 테이블 + PK | 3 | 7일 | delete | C13 → C09, C16, C18 |

- 공용 8개는 설치 때, 사이트별 7개는 사이트 온보딩 때 만든다. MQTT 토픽은 만들 필요가 없다.
- 토픽은 손으로 만들지 않는다. 카탈로그 밖 토픽은 "차이"로 경보하고 승인 후에만 지운다.

### 8.3 ACL 카탈로그 (`catalog/acls.yaml`)

| 주체 | 권한 |
|---|---|
| `bridge-{site}` | 쓰기: `iiot.raw.{site}`, `iiot.device.birth.{site}`, lifecycle, health, `iiot.cmd.result`, `shadow.reported`. 읽기: `iiot.cmd.request.{site}`, `shadow.desired.{site}`. 그룹 `bridge-{site}` |
| `c09-ingest` | 읽기: `iiot.raw.*`, `iiot.device.birth.*`, `iiot.registry.change`. 쓰기: `iiot.std.*`, `iiot.unmapped.*`, `iiot.dlq.*` |
| `c10-command` | 쓰기: `iiot.cmd.request.*`(이 주체만), `iiot.cmd.audit`. 읽기: `iiot.cmd.result`, `iiot.device.state` |
| `kafka-console` | `iiot.*` 읽기 전용 |
| `kafka-console-maint` | `iiot.device.birth.*` 쓰기(폐기 엣지 키 정리), `iiot.dlq.*`·`iiot.unmapped.*` 삭제 |

- 운영 카탈로그에는 사람이 쓰는 쓰기 계정을 두지 않는다. 개발 계정(`dev-test`)은 덧씌움 파일에만 둔다.

### 8.4 사이트 온보딩

1. `iiot-kafka onboard {site} -o kafka-connection-{site}.json` 또는 `POST /api/sites`: 토픽 7개 + `bridge-{site}` ACL 10건 생성 (멱등).
2. 접속 패키지(`site`, `bootstrapServers`, `principal`, `auth`, `topics`, `caCert`, `contractVer`)를 사이트 콘솔 D1 3단계에 올린다.
3. 사이트 스택 설치 → 마법사 6단계 통과.

- 사이트를 추가해도 사업부 허브의 코드·설정 변경은 0이다. 브로커·브리지 1세트만 배포한다.

### 8.5 소비 계층 (2차 이후)

| 구성 | 역할 | stub이 하는 것 | 본 구현에 필요한 것 |
|---|---|---|---|
| C09 | birth 토픽으로 alias 복원 → 계약 검증 → 자산 매핑 → `iiot.std` | alias 복원, StdRecord 기록, unmapped·dlq 분기 | 미매핑 자동 재처리, `iiot.registry.change` 반영, `is_historical` 값은 현재값 캐시 제외 |
| C13 | `asset_node`(5단), `std_metric`, `uns_policy`, `aas_binding`, `metric_binding`(유효기간) | 정적 `bindings.yaml` | DB, 변경 이벤트, 그룹 원본 → 사업부 복제 |
| C14 | 시계열 DB upsert, 키 `asset_id + metric_id + ts_ms` | 메모리 최신값 | 시계열 DB (제품 미정 O-10) |
| C16 → C17 | UNS 경로 `{기업}/{사이트}/{구역}/{라인}/{자산}/{메트릭}`. 상태형은 retain, 10분 재발행, 30분 만료 | REST 노출 | 읽기 전용 MQTT 브로커, `iiot.uns.state` |
| C18 → C19 | 현재값은 Submodel Property, 이력은 Time Series의 LinkedSegment로 시계열 DB 참조 | Shell·Submodel `OperationalData`·Property | AAS 표준 API, 서버 제품 (O-11) |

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
| 브리지 장애 | 업링크 저널 | 72시간 | STATE offline(Will) → standby 승격 30초 목표 |
| Kafka 장애 | 업링크 저널 | 72시간 | 브리지가 5초 뒤 STATE offline |
| C09 중단 | `iiot.raw` | 7일 | 오프셋 재개 |
| 바인딩 없음 | `iiot.unmapped` | 30일 | 등록 이벤트로 자동 재처리 |
| C14·C16·C18 중단 | `iiot.std` | 30일 | 오프셋 재개 |
| C17 장애 | `iiot.uns.state` | 무기한 | retained 재적재 |

### 9.2 업링크 저널 [구현]

| 항목 | 값 |
|---|---|
| 저장 | `/var/lib/iiot/buffer/seg-YYYYMMDDHH.db` (UTC 1시간당 1개), 커서 `cursor.db` |
| 설정 | SQLite WAL, `synchronous=NORMAL`, 1초 또는 500건마다 커밋 |
| 보존 | `retainHours` 72. 지난 세그먼트는 파일째 삭제 |
| 가득 참 | 파티션 95% 초과 시 오래된 세그먼트부터 삭제, `_sys/buffer_dropped_total` 증가 |
| 원칙 | raw·birth·conn·sys를 항상 저널에 먼저 쓰고 송신기가 읽어 보낸다 |

| 상태 | 조건 | 동작 |
|---|---|---|
| `LIVE` | STATE online, 밀린 분량 없음 | 기록 후 즉시 전송 |
| `HOLD` | F1 단절, 브로커 장애, STATE offline | 기록만 |
| `REPLAY` | 복귀 후 밀린 분량 있음 | 끊긴 시각 − 10초로 되감아 `is_historical=true`로 실시간 유입률 × 5 이하 전송 |

### 9.3 혼잡 대응 (업링크 신뢰성 추가 명세) [설계, 코드 없음]

- 현재 구현은 **단절**에 강하다. **연결은 유지되지만 대역이 부족한 상태**에서는 QoS 0 송신분과 브로커 큐 초과분이 사라지고, 커서는 이미 지나가 있어 복구되지 않는다.

| 추가 요소 | 내용 |
|---|---|
| `jid` | 저널 행 번호(엣지별 64비트 단조 증가). DDATA의 MQTT 5 User Property `jid`·`tier`로 실어 보냄 |
| 데이터 ack | 브리지가 Kafka 적재(`acks=all`) 완료한 `jid` 범위를 `iiot/v1/{G}/{E}/data/ack`(QoS 1)로 알림. 1초 또는 1,000건 주기 |
| 삭제 기준 | 시간 경과가 아니라 "확인받은 행"부터. 미확인 행은 `ackTimeout` 뒤 재전송 |
| 샘플링 실시간 전송 | 모두 저널에 쓰고, 실시간으로는 1/N만 보냄. 나머지는 백필. S0 1/1 → S1 1/5 → S2 1/10 → S3 1/60 |
| 전송 등급 | 태그 그룹별 `realtime` / `deferred`. 상태·알람 변화는 샘플링과 무관하게 즉시 |
| 백필 허가 | 브리지가 사이트 단위로 조정. 동시 10대, 엣지당 256KB/s(여유 시 1MB/s) |
| 확정 시각 | `_sys/journal_complete_until_ts`. 분석·학습 추출은 이 시각 이전만 |

- DDATA는 QoS 0을 유지한다. QoS 1로 올리면 ① Sparkplug 규정 위반으로 TCK 불합격, ② PUBACK은 브로커 수신까지만 보장, ③ 응답 대기 상한 때문에 처리량이 급감한다.
- 샘플링은 총량을 줄이지 않고 순서만 바꾼다. 평균 생성량이 평균 가용 대역보다 크면 RBE·데드밴드, `deferred` 재분류, 회선 증설로 푼다.

### 9.4 구현과 추가 명세의 정합 (결정 필요)

| 항목 | 현재 코드 | 추가 명세 v0.1 | 권고 |
|---|---|---|---|
| 저널 구조 | 시간 세그먼트 + 커서 | 단일 테이블 + 행 상태 | 세그먼트 유지. 행 id를 `jid`로 쓰고, 세그먼트 삭제 조건을 "보존 시간 경과 **또는** 전 행 확인"으로 |
| 커밋 | NORMAL, 1초 / 500건 | FULL, 100ms / 500건 | 정전 시 유실 허용 폭(최대 1초)을 받아들일지 결정. 받아들이면 PUBACK을 커밋 뒤로 미뤄 로컬 버스 재전달로 보완 |
| 재전송 속도 | 실시간 × 5 (엣지 단독) | 브리지 허가 속도 | 허가가 있으면 허가 우선, 없으면(N-1 브리지) ×5 |
| 브리지 큐 | 200,000 / mailbox 300,000 | 100,000 / 50,000 | 코드 값 유지 |
| 가득 참 | 95%에서 삭제 | 90% 경보, 100% 삭제 | 90% 경보 추가 |
| 헬스 이름 | `buffer_oldest_age_s`, `buffer_dropped_total`, `replay_rate`, `journal_state` | `journal_*`, `uplink_mode` 등 10종 | 기존 4종 유지 + 신규만 `journal_` 접두어로 추가 |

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
| G3 서명·발행 | C10 + KMS/HSM | Ed25519 JWS, TTL 10초 | [부분] 개발 키 서명 도구 |
| G4 엣지 검증 | C04 | 서명·`kid`, 대상 ID, 만료, 중복, 로컬 화이트리스트, 로컬 스위치, 사전조건 | [구현] |
| G5 PLC 인터록 | PLC | 명령 전용 영역, 사전 정의 명령 코드 | [구현] 시뮬레이터 |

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
| F12 | C20 | 사내 PKI | 443/TCP | CSR 중계 | [부분] |
| F13 | 일반 MQTT 장치 | 브로커 `ext` 리스너 | 8885/TCP TLS | 비-Sparkplug 수용 (예외) | [구현] |
| F14 | 엣지 호스트 | 사이트 패키지 미러 | 443/TCP | C15 자체·OS 패키지 갱신 | [제안] |
| F-D1–D3 | 가상 엣지 | 타 시스템 RabbitMQ 5671·15671, InfluxDB 8086 | TLS | 연계 큐 소비, 큐 깊이 조회, 결손 보정 | [설계] |

- IT → OT 인바운드 포트는 0개다. F8과 F-D 계열은 예외 승인 절차를 거친 건만 연다.
- 엣지 호스트 INPUT은 기본 거부이고, 컨테이너 egress는 DOCKER-USER 체인에서 네트워크별 목적지로 제한한다.

### 11.2 인증 주체

| 주체 | 수단 | 운영 | 개발 대체 |
|---|---|---|---|
| C03 → 브로커 | X.509 mTLS, CN = `edge_node_id` | 키는 TPM | PEM 파일 (`--dev`) |
| C15 → C20 | 최초 1회용 토큰 + TLS, 갱신은 mTLS | 사내 PKI | 개발 CA |
| C15 → 레지스트리 | 엣지 인증서 mTLS 또는 로봇 계정 | Harbor | `registry:2` 익명·Basic |
| C07 → 브로커·Kafka | mTLS, CN `bridge-{site}` | 사내 PKI | 개발 CA |
| 콘솔 사용자 | OIDC, 역할 `viewer`·`operator`·`admin` | Keycloak | 설정 파일 사용자 |
| 명령 서명 | Ed25519, KMS/HSM | 그룹 키 관리 | `cmd-sign-2026q4.key` 파일 |
| 번들 서명 | cosign 호환 ECDSA P-256 정적 키 | — | `cosign.key` 파일 |
| 드라이버·명령 링크 팩 서명 | 같은 방식, 번들 키와 별도 키 (`driver-sign-{연도}`). 수집 드라이버와 명령 링크가 같은 키를 쓰고(D-7) 종류는 저장소·`kind`로 구분 | 검수 뒤 CI만 사용 | `shared/dev-pki` `driver-sign-2027` |

### 11.3 장비 인증서 PKI [제안, 별도 과제]

- 사설 루트 CA 기반으로 장비별 인증서를 발급·자동 갱신한다. 루트 공개키는 장비마다 설치한다.
- 구성안: OpenBao PKI(발급 CA `pki-e1` ECC, `pki-r1` RSA) + 자체 RA/EST 게이트웨이(Spring Boot) + 에이전트. 서버는 ACME, 엣지 장비는 EST(엣지는 OT망의 클라이언트 전용이라 DNS 소유 증명이 맞지 않음).
- 본 플랫폼과의 접점: C20의 `ra.mode: pki`가 이 RA/EST 게이트웨이를 상위로 호출한다. C15의 EST 클라이언트는 그대로 쓴다.
- 도메인은 미결이다. 전용 도메인(예: `iiot.internal`) + 장비 hosts 등록안이 검토 중이며, NameConstraints는 발급 CA 생성 전에 확정해야 한다 (O-05).
- 폐기: 현재는 콘솔 DB에 기록해 C20 갱신 거부까지만 한다. 브로커의 CRL·OCSP 확인이 없어 폐기 인증서도 만료 전까지 8883에 붙는다. 운영 전 보완 필수.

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
| R13 | 명령 링크 디렉터리는 cmd 서비스에만 `/opt/iiot/cmdlinks/{이름}/{다이제스트}:/opt/iiot/cmdlinks/{이름}:ro` 형태로 붙인다. 다른 서비스에는 붙일 수 없다 (v2.3) |

- 위반 번들은 서명하지 않고(`bundlectl policy`), C15도 적용 전에 같은 검사를 한다.
- 스펙 00 본문에는 R8·R9가 빠져 있고 번들 compose에는 R9가 적용돼 있지 않다 (§15).

---

## 12. 배포·운영

### 12.1 배포 아티팩트 4종

| 아티팩트 | 저장소 | 단위 | 내용 | 상태 |
|---|---|---|---|---|
| 공통 배포 번들 | `iiot/edge-bundle:{ring}` | 모든 사이트 동일 | `bundle.yaml`, `compose.yaml`, `config/`, `trust/` | [구현] |
| 엣지 설정 번들 | `iiot/edge-config/{edge 소문자}:current` | 엣지 1대 | `edge-config.yaml` (프로파일, 브로커 주소, 장치·태그, 명령 화이트리스트, 저널 설정, 링, 드라이버 목록) | [구현] (드라이버 목록은 [설계]) |
| 수집 드라이버 팩 | `iiot/edge-driver/{이름}:{버전}` 또는 `:{ring}` | 드라이버 1종 | `driver.yaml`, 드라이버 jar, 의존 jar, `schema/connector.schema.json`(필수), SBOM | [구현] |
| 명령 링크 팩 | `iiot/edge-cmdlink/{이름}:{버전}` 또는 `:{ring}` | 링크 1종 | `cmdlink.yaml`, 링크 jar, 의존 jar, `schema/connector.schema.json`(필수), SBOM | [설계] (v2.3) |

- 모두 OCI 아티팩트이고 `sha256-<hex>.sig` 태그로 서명한다. 검증 실패한 것은 디스크에 풀지 않는다. (MUST)
- 서명 키는 둘이다. 번들 2종은 번들 서명 키, 수집 드라이버 팩과 명령 링크 팩은 드라이버 서명 키 (종류 구분은 저장소·`kind`).
- 적용 단위는 (공통 번들 다이제스트, 엣지 설정 다이제스트, 드라이버 다이제스트 목록, 명령 링크 다이제스트 목록) 조합이다. 실패한 조합은 자동으로 다시 시도하지 않는다. 수동 동기화에서만 재시도를 지정할 수 있다.
- 링: `ring-5` → `ring-25` → `ring-100`, 명령 대상은 `ring-cmd`(계획정지 시간에만 이동).
- 롤백: 엣지 단위(헬스 게이트 미통과 시 직전 릴리스)는 [구현], 링 단위(상태 비율 악화 시 태그 되돌림)는 [설계].

### 12.2 새 수집 모듈이 엣지에 닿는 경로

v2.2까지 (이미지 내장): 드라이버 코드가 수집 이미지에 들어 있어 Modbus만 고쳐도 `collector-*` 전체가 재생성됐다. v2.2에서 jar 배포로 바뀌었고 v2.3(계약 2.0)에서 `conn-*` 프로파일은 없어졌다.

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

- 이미 돌고 있는 엣지에 주는 영향: 바뀐 서비스만 재생성돼 수 초 끊기고, 로컬 버스 큐와 저널이 흡수한다.

### 12.3 C15 자체 갱신 [제안]

- C15는 자기 자신을 번들로 갱신하지 않는다. 지금은 실행 주체·패키지 경로·서명 검증·버전 지표가 정해져 있지 않다.
- 안: 사이트 패키지 미러(F14) + systemd timer + 패키지 GPG 검증 + `_sys/deployer_ver` 지표 + `minAgentVer`로 번들과 순서 맞춤.

### 12.4 관측

| 대상 | 수집 | 핵심 지표 |
|---|---|---|
| 엣지 | 헬스 계약 `_sys/*` (60초) | 저널 상태·잔여, 시각 오차, PLC 연결, 버전, 인증서 잔여 |
| 브로커 | 제품 exporter | 연결 수, 메시지율, 드롭, 인증 실패 |
| 브리지 | `/actuator/prometheus` | `iiot_bridge_seq_gap_total`, `iiot_bridge_produce_latency_seconds`, `iiot_bridge_state_online` |
| Kafka | JMX exporter | 컨슈머 랙, ISR 축소 |
| 허브 | Micrometer | 처리량, DLQ율, 미매핑률 |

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
| Kubernetes(Helm, Strimzi), 브리지 이중화, 골든 이미지 | 만들지 않음 |
| Sparkplug TCK, 성능 시험 | 실행하지 않음. 부하 도구만 있음 |

### 12.6 시험 환경 배치안 [제안] (서버 2대 + NAS)

| 장비 | 배치 |
|---|---|
| 서버 A (64GB) | 사이트 구역: EMQX 단일 노드, 브리지 2개, C20, 사이트 콘솔 |
| 서버 B (256GB) | 사업부 구역: Kafka 3노드, Kafka 콘솔, 허브 stub, 엣지 시뮬레이터 |
| NAS | 백업. 오브젝트 저장은 싱크·감사 시험 때 추가 |

- Kafka 로그를 NAS에 두지 않는다. 서버 간 방화벽 방향은 nftables로 재현한다.
- 한계: 물리 HA 검증 불가, 1GbE로는 운영 사이징 검증 불가.

### 12.7 DinD 다중 엣지 개발 환경 [설계]

- 개발·시험 전용이다. 바깥 컨테이너를 `privileged`로 돌리므로 운영 망에 두지 않는다. 엣지 **안쪽**에서 도는 번들에는 R1–R12가 그대로 적용된다.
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
| 엣지 호스트 | `iiot-edge-host-{edge 소문자}` | `iiot/edge-host:dev` (`docker:27-dind` + 개발 빌드 `iiot-agent`) | 내부 dockerd, `iiot-agent run`, 번들 컨테이너 | [구현] 1대 고정 이름. 다중화는 [설계] |
| 설비 호스트 | `iiot-equip-host-{edge 소문자}` | `docker:27-dind` | 내부 dockerd, 시뮬레이터 (OPC UA 4840–4859, Modbus 502–521, 화면 8090) | [설계] 현재 시뮬레이터는 일반 컨테이너 1개 |
| 설비망 | `edge-ot-{edge 소문자}` | — | `10.211.{n}.0/24`. 설비 호스트 `.10`, 엣지 호스트 `.20` | [설계] |
| 상위망 | `iiot-edge-dmz` | — | `10.210.6.0/24`. 브로커·C20·레지스트리에 사이트 DNS 별칭 | [구현] |

- 설비 호스트를 DinD로 두면 쌍마다 "PLC가 달린 설비 한 벌"이 고정 IP 하나로 보인다. Modbus가 실제 번호(502번대)로 열리고, 장애 주입과 전원 차단을 엣지별로 따로 할 수 있다.
- 엣지 호스트의 `/etc/iiot`, `/opt/iiot`, `/var/lib/iiot`, `/var/lib/docker`는 엣지별 볼륨에 둔다. 컨테이너를 지웠다 다시 만들어도 등록이 남는다. 볼륨이 없으면 재등록 때 C20이 409를 낸다.
- 로컬 명령 스위치는 기본 꺼짐으로 띄운다. 명령 시험을 할 엣지만 옵션으로 켠다.

스크립트 `integration/edges.sh`

| 명령 | 동작 |
|---|---|
| `up {EDGE} [--ring …] [--org …] [--cmd-enabled] [--no-sim]` | 쌍 생성 → 콘솔 등록·설정 게시·토큰 발급 → `iiot-agent enroll` |
| `up-many {부서코드} {시작} {끝}` | 예: `WELD 13 15` → `WELD-EDGE-013`–`015` 3쌍을 차례로 |
| `ls` | 쌍 목록, 컨테이너 상태, 설비망 주소, 시뮬레이터 화면 포트 |
| `sh {EDGE}` | 엣지 PC에 들어가기 (안에서 `iiot-agent` 명령 실행) |
| `ui {EDGE}` | 대시보드. `iiot-agent ui`가 없는 빌드에서는 2초 갱신 상태 화면으로 대체 |
| `sync {EDGE}` / `renew {EDGE}` / `status {EDGE}` | 수동 동기화 / 수동 인증서 갱신 / 상태 |
| `stop {EDGE}` / `start {EDGE}` | 전원 차단·재투입 흉내 (볼륨 유지) |
| `down {EDGE} [-v]` | 쌍 삭제. `-v`는 볼륨과 콘솔 등록까지 삭제 |

- 자원 (한도 기준 계산값, 실측 아님): 쌍당 메모리 한도 엣지 2g + 설비 768m ≈ 2.8GB, 공용 스택 약 3.5GB. 16GB PC에서 3–4쌍, 8GB PC에서 1쌍. 엣지마다 내부 Docker가 번들 이미지를 따로 받으므로 디스크도 엣지 수만큼 든다.
- PLC 접속 주소는 이름이 아니라 IP로 적는다. 안쪽 Docker가 바깥 컨테이너 이름을 풀지 못한다.
- `up.sh`가 직접 띄운 `WELD-EDGE-012` 런타임이 떠 있는 동안 같은 ID를 쓰지 않는다. 같은 ID의 클라이언트 둘이 브로커에 붙는다. 다른 ID를 쓰거나 `edges.sh stop-direct`로 먼저 내린다.
- 스크립트는 이 문서와 함께 초안으로 냈고, 저장소에서 실행해 검증하지는 못했다.

---

## 13. 비기능 목표 (초안)

| 분류 | 항목 | 목표 |
|---|---|---|
| 성능 | 엣지 수집 → `iiot.raw` | p95 1초 |
| 성능 | `iiot.raw` → `iiot.std` | p95 500ms |
| 성능 | `iiot.std` → UNS / 시계열 DB / AAS | 500ms / 5초 / 10초 |
| 성능 | 명령 왕복 (승인 제외) | p95 3초 |
| 가용성 | 브리지 장애 전환 | 30초 이내 |
| 내구성 | 단절 | 저널 72시간 이내 유실 0 |
| 내구성 | 혼잡 | §9.3 반영 후 유실 0 (현재는 미보장) |
| 확장성 | 사이트 추가 / 엣지 벤더 교체 | 허브 변경 0 |
| 호환성 | 계약 버전 | N, N-1 동시 지원 |
| 사이징 | 엣지 1대 | PLC 20대, 태그 5,000개 |
| 사이징 | 사이트 성능 시험 | 엣지 50대 × 태그 5,000개 × 1초 (최악 약 12.5MB/s) |

- 실측된 값: 브리지의 Kafka 차단 감지 5.9초, 재개 후 online 10.6초. 시뮬레이터 명령 ACK +152ms, DONE +610ms. C15 hang 컨테이너 재시작 74초. 그 밖의 성능 목표는 모두 미검증이다.

---

## 14. 이행 순서

| 단계 | 범위 | 완료 기준 | 상태 |
|---|---|---|---|
| P0 | 스펙 00, 인증서 프로파일, EMQX ACL PoC | 계약 승인 | 완료 (v1.0) |
| 1차 | P1–P5, 통합 순서 1–4 | 값 흐름·명령 왕복 | 완료 (`integration/check.sh --cmd`) |
| 1차 잔여 | 통합 순서 5: 장애 시험 F01–F11, 성능, TCK | 수용 기준 미확인 항목 해소 | **다음 작업** |
| 1.5차 | 업링크 신뢰성(§9.3), 브리지 이중화, 수집 모듈 jar 배포와 쓰기 대행(§6.5.1–6.5.2), 엣지 CLI 대시보드(§6.9), DinD 다중 엣지 환경(§12.7), 추가 드라이버, TPM·PKI 연동, 폐기 확인 | 파일럿 사이트 투입 가능 | [설계]·[제안] |
| 2차 | C09, C11, C12, C13, C14 | 파일럿 표준 데이터 적재 | [설계] |
| 3차 | C16·C17(UNS), C10(명령) + 제어 보완 | UNS 구독, 명령 안전 시험 | [설계] |
| 4차 | C18·C19(AAS), D형 연계, 확산 | 파일럿 자산 Shell 조회 | [설계] |

- 1.5차는 이 문서에서 새로 끼운 단계다. 1차 코드는 개발 PC 한 대에서 도는 수준이고, 현장 투입에 필요한 항목이 2차 범위와 별개로 남아 있기 때문이다.

---

## 15. 코드와 문서가 어긋나는 곳

| # | 항목 | 문서 | 코드 | 처리안 |
|---|---|---|---|---|
| X1 | C15 헬스 감시 | 30초, 3회 연속 | 20초, 2회 연속 | 90초 이내 재시작 기준과 함께 지키려면 코드 값이 맞음. 문서 개정 |
| X2 | `current` 링크 교체 | 성공 뒤 | `up` 직전, 실패 시 되돌림 | 번들이 `current/render`를 마운트하므로 코드가 맞음. 문서 개정 |
| X3 | 저널 가득 참 | 90% 경보, 한도에서 삭제 | 95%에서 삭제 | 90% 경보 추가 |
| X4 | Sparkplug 라이브러리 | Eclipse Tahu | 자체 `SparkplugCodec` | TCK 통과가 조건. 실패 시 Tahu로 교체 |
| X5 | 단계 표기 | 아키텍처 v1.0의 §1.1은 C10·C16–C19를 2차, §14는 3·4차 | — | 본 문서 §14로 통일 |
| X6 | 컨트롤러 구성 | 컨트롤러 3 + 브로커 3 분리 | 겸용 노드 3 | 운영 설치(Strimzi) 때 분리 |
| X7 | R8·R9 | v0.2-C에는 있음 | 스펙 00에 없음, 번들에 `read_only` 없음 | 스펙 00에 추가, R9 적용 |
| X8 | 엣지 설정 저장소 이름 | `{edge_node_id}` | 소문자 | OCI 규칙상 코드가 맞음. 스펙 00 개정 |
| X9 | 관리자 인증서 사용 | 평소 미사용 | 카탈로그 적용·삭제 때 슈퍼유저 인증서를 동작 중에만 사용 | 결정 필요 |
| X10 | C08 | OPC UA·REST 폴링 | ext MQTT → 가상 엣지 | 본 문서 §3으로 통일. 폴링형은 필요 시 별도 |
| X11 | Modbus 코덱 | — | 시뮬레이터 `WordCodec`, 엣지 `ModbusCodec` 두 벌 | 코드는 따로 두고 인코딩 규칙만 스펙 00에 시험 벡터로 |
| X12 | Spring Boot | 3.x | 3.3.5 | 지원 종료 일정 확인 후 상향 검토 [제안] |
| X13 | 수동 갱신 | 잔여일과 무관하게 즉시 (§6.9) | `renew` 명령은 있으나 잔여 30일 조건을 무시하는지 README에 없음 | 소스 확인 후 `renew`는 즉시, `renew --if-due`는 조건부로 정리 |
| X14 | 수동 동기화와 자동 주기의 겹침 | 잠금 하나를 공유 (§6.9) | `sync`를 데몬 실행 중에 쳤을 때의 동작이 README에 없음 | 잠금 추가 |
| X15 | 수집 모듈 배포 | jar 드라이버 팩 (§6.5.1) | B05로 전환 완료 (v2.2 구현) | 해소 |
| X16 | 쓰기 대행 | v2.3에서 쓰기 대행 자체를 없애고 명령 링크로 대체 (§6.5.2) | B16-4 구현 | B16 |
| X18 | 계약 N, N-1 동시 지원 (§13) | 계약 2.0 전환은 1.x와 섞어 쓰지 않는 일괄 전환 (B16 D-1a) | — | 이번 전환에 한한 예외. 운영 투입 뒤 메이저 변경에는 적용하지 않는다 |
| X17 | 다중 엣지 | 쌍 단위로 여러 벌 (§12.7) | `up-agent.sh`는 `iiot-edge-host` 1대와 공용 시뮬레이터 1개만 | `edges.sh` 추가 |

---

## 16. 미결 항목

| # | 항목 | 결정 주체 | 기한(안) |
|---|---|---|---|
| O-01 | 플랫폼 명칭 (IREX, 태백 등) | 시스템아키텍처팀 | 1.5차 |
| O-02 | 저널 커밋 방식과 정전 시 유실 허용 폭 (§9.4) | 플랫폼 개발·운영 조직 | 1.5차 |
| O-03 | 브리지 이중화 방식 (Compose 운영 여부 포함) | 플랫폼 개발·운영 조직 | 1.5차 |
| O-04 | 사이트 브로커 제품·라이선스 계약 형태 | 플랫폼 개발·운영 조직 | 1.5차 |
| O-05 | 인증서 도메인, NameConstraints, EST 최초 인증, PKI 연동 API | 정보보안 조직 | 1.5차 |
| O-06 | 그룹사 간 라이선스 이용 범위 | 법무 | 1.5차 |
| O-07 | 추가 드라이버 우선순위 (LS, CIMON, RTDE, S7, MC) | IoT 관리부서, 과제 조직 | 1.5차 |
| O-08 | 고주기 데이터 처리안 (§9.5) | 과제 조직, 데이터표준 담당 조직 | 1.5차 |
| O-09 | 간이 레지스트리를 C11로 옮기는 시점 | 플랫폼 개발·운영 조직 | 2차 |
| O-10 | 시계열 DB 제품, 멱등 적재 방식 | 데이터표준 담당 조직 | 2차 |
| O-11 | AAS 서버 제품, ID 명명, semanticId 사전 | 데이터표준 담당 조직 | 3차 |
| O-12 | UNS 계층 레벨·slug 규칙·보안 등급 | 데이터표준 담당 조직, 정보보안 조직 | 2차 |
| O-13 | LoRa(LMS) 연계 경로: `conn-lora` 또는 D형 | 과제 조직 | 1.5차 |
| O-14 | 이동 설비의 PLC 배치 (§6.8) | 과제 조직, 설비 제어 담당 | 1.5차 |
| O-15 | PLC SourceTimestamp 보존 여부 | 데이터표준 담당 조직 | 2차 |
| O-16 | 발송 후 명령 취소 도입 여부 | 현장 안전 담당 | 3차 |
| O-17 | L3 명령 원격 허용 여부 | 현장 안전 담당 | 별도 |
| O-18 | R&R 확정, 데이터표준 담당 조직으로의 이관 시점 | 경영층 | — |
| O-19 | 등록 꾸러미 전달 수단과 현장 반입 절차, 골든 이미지 공용 범위 | 정보보안 조직, 플랫폼 개발·운영 조직 | 1.5차 |
| O-20 | 드라이버 검수 담당과 처리 기한, 벤더 제출물 범위(소스 필수 여부) | 플랫폼 개발·운영 조직, 정보보안 조직 | 1.5차 |
| O-21 | 명령 링크의 남는 위험(§6.5.2, 검수 통과 코드의 명령 영역 밖 쓰기) 수용 여부, L3 명령의 링크 제한 | 현장 안전 담당 | 1.5차 |
| O-22 | 기존 3종(opcua·modbus·lora)을 드라이버 팩으로 옮기는 시점 | 플랫폼 개발·운영 조직 | 1.5차 |
| O-23 | 네이티브 라이브러리가 필요한 드라이버(시리얼, 벤더 SDK)의 예외 승인 기준 | 정보보안 조직 | 1.5차 |
| O-24 | 엣지 로컬 계정으로 대시보드에서 할 수 있는 변경 조작의 범위 (서비스 재시작 포함 여부) | 플랫폼 개발·운영 조직, 과제 조직 | 1.5차 |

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
| 엣지 메시지 소실 방지 (저널·샘플링·백필) | §9.3–§9.4 | 채택 (추가 명세), 코드 미반영 |
| 타 시스템 MQTT 릴레이 → 가상 엣지 | §6.6 | 채택 (추가 명세), 코드 미반영 |
| 엣지 프레임워크, C15 자체 갱신 | §12.3, §15 X12 | 제안 |
| EMQX 연결 수·TPS, 브리지 이중화 | §7.4–§7.5 | 제안 |
| 시뮬레이터·수집기 구조 (드라이버, 포트, 이미지) | §6.5 | 설명 + 제안 |
| 산업용 프로토콜 대상 범위, RTDE 고주기 | §6.5, §9.5 | 제안 |
| 수집 모듈 컨테이너 배포 | §12.2 | 설명 |
| 시험 환경 배치 (서버 2대 + NAS) | §12.6 | 제안 |
| 이동 용접로봇과 PLC 배치 | §6.8 | 검토 중 |
| DinD 다중 엣지, 대시보드 CLI, 수동 동기화·갱신, 수집 모듈 jar 배포 | §6.5.1, §6.5.2, §6.9, §12.7 | 채택 (2026-12-31 결정 4건: 검수 후 플랫폼 서명, C04 검증 후 쓰기 대행, 엣지마다 전용 설비 호스트, 수동 실행은 엣지 CLI만) |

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

## 부록 C. 참고 규격

- Eclipse Sparkplug Specification 3.0.0
- MQTT Version 5.0 (OASIS)
- RFC 7030 Enrollment over Secure Transport
- RFC 7515 JSON Web Signature, RFC 8037 (EdDSA in JOSE)
- OCI Distribution Specification, Compose Specification
- ISA-95 / Purdue Enterprise Reference Architecture
