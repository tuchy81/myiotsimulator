# IIoT 표준 플랫폼 구현 사양서 (가칭 IREX)

| 항목 | 내용 |
|---|---|
| 문서 버전 | v2.4 (점검 반영) |
| 작성일 | 2026-12-31 |
| 작성 조직 | 시스템아키텍처팀 |
| 기준 코드 | `github.com/tuchy81/myiotsimulator` `main` `ba12698` (`f0e201b` v1.0 1차 → `4c34ae3` v2.2 1.5차 + B09 허브 → `ce5ed08` B16 계약 2.0) |
| 상위 문서 | `iiot-platform-architecture.md` (아키텍처 v2.5, 같은 폴더) |
| 점검 | `AUDIT-2026-12-31.md` (같은 폴더). 그 보고서의 수정 설계 §1·§2·§5를 이 문서에 반영했다. 항목별 조치 결과는 보고서 §6 |
| 대체 문서 | 구현 사양서 v2.2 (`../specs-v2.2/iiot-implementation-spec.md`), `INTERFACES-v2.2.md`·`INTERFACES-v2.3.md`, `B16-collector-generalization.md` (모두 이력으로 남김) |
| 계약 버전 | `contract_ver = 2.0` (`ContractVersion.SUPPORTED = [2.0]`, N-1 없음 — B16 D-1a) |
| 상태 | 검토용. 수치는 기본값 제안이며 파일럿 실측 후 확정 |

---

## 0. 문서 읽는 법

- 1부(§1–§9)는 **지금 저장소에 있는 것**의 사양이다. v2.2의 1부(v1 구현)를 v2.2 1.5차·B09·B16 구현까지 넣어 다시 썼다. 새로 합류한 개발자가 코드를 따라갈 수 있게 적었다.
- 2부(§10–§12)는 **남은 개발**만 적는다. 끝난 백로그(B02 코드, B03 Compose, B05, B09 코드, B14 대부분, B15, B16)는 1부로 옮겼다.
- 상태 표기 **[구현]**·**[부분]**·**[설계]**·**[제안]**, 요구 수준 MUST·SHOULD·MAY는 아키텍처 문서 §0과 같다.
- 수용 기준의 "확인" 열: **확인** = 파트 시험 스크립트·실기에서 기대대로 동작, **부분** = 일부 조건(짧은 시간, 소규모, 단위 시험만, 개발 대체)으로만 확인, **미확인** = 돌리지 않음. 근거는 파트 README의 수용 기준 표, `integration/` 실기, 커밋 메시지다.
- 근거: 로컬 저장소의 파트 README·코드·스크립트를 직접 읽었다. 성능·장시간·TCK(B01)는 실행하지 않았으므로 해당 목표치는 모두 미검증이다.
- 문서 간 우선순위: 계약 라이브러리 `shared/spec00-contract`(코드·스키마·시험 벡터) → 본 문서 → 파트 README → `build-support/CONVENTIONS.md`. 스펙 00–05 v1.x(`docs/specs-v1.0/`)와 `docs/specs-v2.2/`는 이력이다.
- 용어는 `docs/glossary.md`의 표준 표기를 쓴다 (수집 드라이버 팩, 명령 링크 팩, 배포 에이전트, 레지스트리 미러, 간이 레지스트리). 버전별 변경은 저장소 루트 `CHANGELOG.md`.
- 자동 시험 건수는 점검 조치 뒤 값이다 (C15 수용 202/0, P4 격리 e2e 52/0, 단위 시험). 연기 스크립트와 통합 실기(§9.3)는 점검 뒤 다시 돌리지 않았으므로 점검 전 값이다. 무엇을 돌렸고 무엇을 돌리지 않았는지는 점검 보고서 §6.1에 있다.

---

# 1부. 현재 구현

## 1. 저장소와 빌드 규약

### 1.1 폴더

| 경로 | 스펙 | 내용 | 언어 |
|---|---|---|---|
| `shared/spec00-contract/` | 00 (계약 2.0) | 계약 라이브러리 `iiot-contract`, 수집 SPI `iiot-collector-spi`(SPI `"2"`), 명령 링크 SPI `iiot-cmdlink-spi`(SPI `"1"`), `schemas/`(JSON 스키마 8종, 커넥터 스키마 프로파일 v1, 공용 시험 벡터) | Java |
| `shared/dev-pki/` | — | 개발용 CA·인증서·서명 키 3종 (`out/`은 git 제외) | bash |
| `l1-equipment/spec01-equipment-simulator/` | 01 (P1) | 설비 시뮬레이터, 프로토콜 서버 SPI | Java + Vue |
| `l2-edge/host/spec02-deploy-agent/` | 02 (P2) | C15 `iiot-agent` 2.1.0, `bundlectl`, 모의 EST, 시험 키트, deb·골든 이미지 레시피 | Go |
| `l2-edge/containers/spec03-edge-runtime/` | 03 (P3) | C01 수집 호스트·드라이버 팩, C02–C05, 명령 링크 팩, SDK 2종, 공통 배포 번들 3.1.0, 시험 키트 | Java |
| `l35-dmz/spec04-site-stack/` | 04 (P4) | 브로커 설정, C07, C08, C20, 사이트 콘솔(D1–D11), `iiot-site`, 엣지 스텁 | Java + Vue + Python |
| `l4-it/spec05-kafka-area/` | 05 (P5) | Kafka, 토픽·ACL 카탈로그, Kafka 콘솔(K1–K10), `iiot-kafka`, 시험 키트 | Java + Vue |
| `l4-it/hub-services/` | B09 | 허브 C09·C11·C12·C13·C14, `hub-common` | Java |
| `l4-it/hub-stubs/` | — | C16(UNS)·C18(AAS) 자리 stub (허브 서비스 없이 쓰면 C09·C14 자리까지) | Java |
| `integration/` | — | 전체 기동·확인, C15 경로, DinD 엣지 쌍 (`edges.sh`) | bash |
| `build-support/` | — | 공용 Dockerfile(java, vue), 규약 | — |
| `docs/` | — | 현재 문서 `specs-v2.3/`, 이력 `specs-v2.2/`·`specs-v1.0/`, 안내서 `guides/`(개발자 안내서 2종, 전환 절차서, 온보딩, 백업·복구, 문제 해결 색인), 매뉴얼 `manuals/`, 용어집 `glossary.md` (`docs/README.md` 색인) | — |
| `CHANGELOG.md` | — | 버전별 변경 이력 | — |
| `legacy/` | — | v0.2 MVP. 빌드하지 않음 | — |

### 1.2 빌드 규칙

| 항목 | 규칙 |
|---|---|
| Java | 21, Spring Boot 3.3.5. 파트마다 독립 Gradle 빌드, `includeBuild`로 계약 라이브러리 참조. SPI는 `compileOnly("com.myiot:iiot-collector-spi:1.0.0")`·`iiot-cmdlink-spi:1.0.0` |
| 화면 | Vue 3, TypeScript, Vite, vue-router, pinia, Element Plus. 문구는 한국어, API는 상대 경로 `/api/...` |
| Go | 빌드는 `golang:1.23-alpine` 컨테이너에서. 운영 빌드는 `-tags prod`(`--dev` 거부) |
| 빌드 위치 | 호스트에 JDK·Node·Go 불필요. 모두 컨테이너에서 빌드·시험 |
| 시험 명령 | `docker build -f build-support/docker/java.Dockerfile --target test --build-arg SPEC_DIR=<파트> --build-arg MODULE=<모듈> .` (컨텍스트는 저장소 루트). P3는 `docker/edge-java.Dockerfile`(쉼표로 여러 모듈), P2·P1은 파트 `Dockerfile`의 `test` 단계 |
| 직렬화 | `docker build`와 `compose up` 시험은 `flock /tmp/iiot-docker.lock …` 안에서 (개발 PC 8GB 기준) |
| 이미지 이름 | `iiot/<이름>:dev` |
| Compose 프로젝트 | `iiot-sim`, `iiot-agent-kit`, `iiot-edge`, `iiot-site`, `iiot-kafka`, `iiot-hub`, `iiot-hub-stubs` |
| 파트 경계 | 파트는 자기 디렉터리만 고친다. 파트는 `shared/`를 고치지 않는다. 계약에 빠진 것은 자기 모듈에 두고 "계약에 올릴 후보"로 보고 |
| 문자열 | 토픽·키·헤더·저장소 이름은 계약 라이브러리로만 만든다: `Topics`, `KafkaTopics`, `KafkaHeaderNames`, `SysMetrics`, `CommandArea`, `BundleSpec`, `EdgeConfig`, `BundlePolicy`, `ConnectionPackage`, `CommandJws` |
| 같은 규칙 두 언어 | Java(계약)와 Go(C15)가 같이 쓰는 규칙(엣지 설정 구조·공통 검사, v1→v2 변환, 커넥터 스키마, `driver.yaml`·`cmdlink.yaml`, 정책 R1–R13)은 같은 문구를 내고 공용 시험 벡터 `schemas/test-vectors`를 통과해야 한다 |
| 주석 | 한국어로 짧게, 근거 스펙 절 표기 |

### 1.3 호스트 포트 (개발)

| 파트 | 포트 |
|---|---|
| P1 시뮬레이터 | 8090 (화면·API), 4840–4859 (OPC UA), 1502–1521 → 502–521 (Modbus), demo 프로토콜 서버 7000부터 (컨테이너 안. `params.demo.port`로 켤 때만 열리고, 통합 스택에서는 호스트에 게시하지 않는다) |
| P2 시험 키트 | 5001 (레지스트리), 8444 (모의 EST) |
| P3 개발 모드 | 18883 (사이트 스텁 브로커), 8181 uplink · 8182 health · 8183 cmd · 8184 collector-opcua · 8185 사이트 스텁 |
| P4 | 8883·8885 (EMQX), 8443 (C20), 5000 (레지스트리), 3001 (사이트 콘솔). 개발 설치(`--dev`)에서만: 8884 (EMQX bridge 리스너), 18083 (EMQX 대시보드) |
| P5 | 9093 (Kafka mTLS), 19092 (개발 PLAINTEXT, 기본 꺼짐), 3002 (Kafka 콘솔) |
| 허브 stub | 3003 |
| 허브 서비스 | 3004 C13 · 3005 C09 · 3006 C11 · 3007 C12 · 3008 C14 |
| 엣지 쌍 (`edges.sh`) | 시뮬레이터 화면 `8190 + n` (쌍 번호 n) |

- 컨테이너 내부 공통: 서비스 HTTP 8080(브리지 관리 8081, 어댑터 8082), 헬스 `/actuator/health`, 지표 `/actuator/prometheus`.

### 1.4 DNS 이름과 예시 값

| 대상 | DNS |
|---|---|
| 시뮬레이터 | `plc-sim` (네트워크 `edge-ot`). 엣지 쌍 안에서는 IP(`10.211.{n}.10`) |
| 사이트 브로커 | `mqtt.p03.local` |
| C20 | `est.p03.local:8443` |
| 레지스트리 | `harbor.p03.local:5000` |
| Kafka | `kafka-d01.hhi.local:9093` (네트워크 `iiot-it`) |
| 허브 C13 (허브 망 안) | `c13-registry:8080` |

- 예시 값: 사이트 `HHI-D01-P03`, 엣지 `WELD-EDGE-012`(직접 실행)·`WELD-EDGE-013`(엣지 쌍), 장치 `PLC-03`, 자산 `AST-000731`.

### 1.5 개발 PKI (`shared/dev-pki/out`)

- 생성: `docker compose -f shared/dev-pki/compose.yaml run --rm pki-init` (멱등). 키는 PKCS#8 PEM.

| 경로 | 주체 |
|---|---|
| `ca.crt`, `ca.key` | 개발 CA |
| `broker/server` | SAN `mqtt.p03.local`, `site-broker`, `localhost` |
| `est/server` | SAN `est.p03.local`, `est-proxy`, `localhost` |
| `bridge/client` | CN `bridge-HHI-D01-P03`, OU `HHI-D01-P03` (브로커·Kafka 공용) |
| `site-console/client`, `ext-adapter/client` | CN `site-console-HHI-D01-P03`, `ext-adapter-HHI-D01-P03` |
| `edges/WELD-EDGE-012/client` | CN `WELD-EDGE-012`, SAN URI `urn:iiot:HHI-D01-P03:WELD-EDGE-012` (직접 실행용. 엣지 쌍은 C20에서 발급) |
| `kafka/server` | SAN `kafka-d01.hhi.local`, `kafka`, `kafka-1..3`, `localhost` |
| `kafka-clients/{…}/client` | `iiot-kafka-admin`, `kafka-console`, `kafka-console-maint`, `c09-ingest`, `c10-command`, `c11-registry`, `c12-state`, `c13-registry`, `c14-sink`, `dev-test` |
| `cmd-sign/cmd-sign-2026q4.{key,pub}` | 명령 서명 Ed25519 |
| `cosign/cosign.{key,pub}` | 번들 서명 ECDSA P-256 (공통 배포 번들, 엣지 설정 번들) |
| `driver-sign/driver-sign-2027.{key,pub}` | **드라이버 서명** ECDSA P-256 — 수집 드라이버 팩과 명령 링크 팩 공용(D-7), 번들 키와 별도 |
| `trust/` | `cmd-sign-2026q4.pub`, `cosign.pub`, `driver-sign-2027.pub`, `ca-roots.pem` → 엣지 `/etc/iiot/trust` |

| 키 | 누가 신뢰 | 번들로 교체 가능? |
|---|---|---|
| `cosign.pub` | C15 (번들·설정 서명) | 아니오 (골든 이미지·OS 패키지) |
| `ca-roots.pem` | C15 (C20·`raCaSha256`), C03 | 아니오 |
| `cmd-sign-*.pub` | C04 (명령 JWS) | 예 — 번들 `trust/`의 것만 복사, 없는 것은 삭제 |
| `driver-sign-*.pub` | C15·콘솔 D11·CI (팩 2종) | 예 — 번들 `trust/` (현재 + 다음, 최대 2개) |

### 1.6 버전 표 (계약 2.0 기준)

| 대상 | 버전 |
|---|---|
| 계약 | `2.0` |
| 공통 배포 번들 | `3.1.0` (`contractVer: "2.0"`, `minAgentVer: 2.1.0`). 3.0.0과의 차이는 로컬 버스 계정뿐이다 (§2.3) |
| C15 `iiot-agent` | `2.1.0` (3.0.0 번들도 받는다) |
| 수집 호스트 `iiot/collector-host` | `3.0.0` (수집 SPI `"2"`만) |
| C04 `iiot/cmd-agent` | `3.0.0` (명령 링크 SPI `"1"`) |
| 공식 수집 드라이버 팩 `opcua`·`modbus`·`lora`·`demo` | `2.0.1` (`minHostVer: 3.0.0`). 2.0.0과 코드는 같고 재현 가능 빌드로 다시 낸 판 |
| 공식 명령 링크 팩 `opcua`·`modbus`·`demo` | `2.0.1` (`minCmdVer: 3.0.0`) |
| 다른 엣지 서비스 `agentVersion` (`EdgeVersion`) | `1.0.0` (그대로) |
| P4 사이트 스택 모듈 (브리지, C20, C08, 콘솔) | `2.0.0` (콘솔 D1 구성요소 버전은 빌드 정보에서 읽는다) |
| 라이브러리 Maven 좌표 `com.myiot:iiot-contract`·`iiot-collector-spi`·`iiot-cmdlink-spi` | `1.0.0` (고정) |

- Maven 좌표의 `1.0.0`은 `includeBuild`로 묶기 위한 빌드 내부 좌표다. 외부 저장소에 게시하지 않으므로 올리지 않았고, **계약 버전(2.0)·SPI 버전(`"2"`, `"1"`)과 무관하다**. 호환성은 `ContractVersion.CURRENT`, 팩 매니페스트의 `spiVersion`, 번들의 `contractVer`·`minAgentVer`로만 판단한다. 라이브러리를 저장소 밖에 게시하게 되면 좌표를 계약 버전에 맞춘다 (2부 B06).
- 올리는 순서 (MUST): 에이전트 2.1.0 → 번들 3.1.0. 3.1.0 번들은 2.0.0 에이전트가 `minAgentVer`로 거부한다 (종료 20).

---

## 2. 계약 2.0 (스펙 00, `shared/spec00-contract`)

### 2.1 인터페이스 목록

| IF | 구간 | 내용 | v1.0 대비 |
|---|---|---|---|
| IF-1 | P1 ↔ P3 | 설비 주소 모델, 타입·품질 대응, 명령 영역 | 그대로 (주소는 `addr` 문자열로 일반화) |
| IF-2 | P3 내부 | 로컬 버스 토픽·페이로드·계정 | 드라이버 계정 `c01-{이름}`, 쓰기 대행 토픽 제거 |
| IF-3 | P3 ↔ P4 | Sparkplug B, `iiot/v1` 확장 (F1) | `data/ack`, User Property `jid`·`tier`, 헬스 이름 추가 |
| IF-4 | P4 ↔ P5 ↔ 허브 | Kafka 토픽·키·헤더, 접속 패키지 (F4), `StdRecord` | 헤더 `jid`·`tier`, 리더 토픽, `iiot.std` Protobuf |
| IF-5 | P2 ↔ P4 | EST 인증서 등록 (F11), 등록 코드, 등록 정보 | 갱신 횟수 제한, 등록 코드 교환(2027-01-01). 사람이 옮기는 꾸러미·토큰 직접 입력은 2027-01-02에 없앰 |
| IF-6 | P2 ↔ P3·P4 | 번들·엣지 설정·팩 2종의 형식·서명 (F3) | 엣지 설정 v2, 드라이버 팩, 명령 링크 팩, 커넥터 스키마 |
| IF-7 | P2 ↔ P3 | 호스트 ↔ 컨테이너 경로, `.env`, 지표·상태 파일, 렌더링 파일 | `edge-status.json`, `render/*` 추가 |
| IF-8 | 전 파트 | 운영 지표, 콘솔 인증·감사 | 그대로 |

### 2.2 IF-1 설비 ↔ 엣지

타입 대응

| PLC | OPC UA | 로컬 JSON `type` | Sparkplug datatype |
|---|---|---|---|
| BOOL | Boolean | Boolean | Boolean (11) |
| INT, DINT | Int16, Int32 | Int32 | Int32 (3) |
| REAL | Float | Float | Float (9) |
| LREAL | Double | Double | Double (10) |
| STRING | String | String | String (12) |

- 품질: OPC UA StatusCode 상위 2비트 `00` → `GOOD`, `01` → `UNCERTAIN`, `10` → `BAD`. Sparkplug property `Quality`는 Int32 192·64·0.
- Modbus REAL은 2워드 big-endian. 태그 `params.words` 기본값: Boolean 1, Int32 2(1이면 16비트 INT), Float 2, Int64·Double 4.

명령 영역 (기준 주소 `command.base`에서의 오프셋, `CommandArea`)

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

- 예: PLC-03은 OPC UA `ns=3;s="DB20"."Cmd"`, Modbus HR 2000부터. "기준 + 오프셋 → 프로토콜 주소" 계산은 명령 링크가 한다 (C04는 필드 이름만 안다).

### 2.3 IF-2 로컬 버스 (Mosquitto, `edge-internal`, QoS 1)

| 토픽 | 발행 | 구독 | 페이로드 |
|---|---|---|---|
| `local/v1/raw/{deviceId}` | C01 (`c01-{이름}`) | C03, C04(사전조건) | 배열 `[{tag, ts, value, quality}]` (변경분만) |
| `local/v1/birth/{deviceId}` | C01 | C03 | `{deviceId, connector, tags:[{tag, type, engUnit}]}` |
| `local/v1/conn/{deviceId}` | C01 (수집 서비스가 응답하지 않으면 C05가 `connected=false`를 대신 발행) | C03, C05 | `{deviceId, connected, ts, reason}` |
| `local/v1/sys` | C05 | C03 | `{ts, metrics:{…}}` |
| `local/v1/cmd/req` | C03 | C04 | `cmd/req` 원문 (JWS) |
| `local/v1/cmd/ack` | C04 | C03 | ACK JSON |
| `local/v1/shadow/desired` | C03 | C05 | `shadow/desired` 원문 |
| `local/v1/shadow/reported` | C05 | C03 | `shadow/reported` |

- 계정 (번들 3.1.0, 에이전트 2.1.0): `c03`(uplink), `c04`(cmd), `c05`(health)와 드라이버마다 `c01-{이름}`. **번들에는 계정 파일이 없다.** C15가 엣지마다 무작위 비밀번호를 처음 한 번 만들어 `/var/lib/iiot/agent/localbus/{계정}`(0600)에 보관하고, 적용 때마다 `render/localbus/credentials/{계정}`(0644, 컨테이너 uid 1001이 읽음)으로 쓴다. 고정 계정 `c01`은 없앴다 (MUST, 아키텍처 §11.5).
- `localbus-render`는 `/etc/iiot-localbus-render/credentials/`의 파일만 계정으로 등록한다. 허용 이름은 `c03`, `c04`, `c05`, `c01-{name}`뿐이다.
- 3.0.0 번들(고정 계정 파일 `config/localbus/credentials/c01`·`c03`–`c05`가 번들에 있음)은 에이전트 2.1.0에서도 그대로 돈다. 서비스가 번들의 파일을 쓰고, 에이전트는 렌더링만 더 한다.
- 개발 모드(C15 없음)는 `dev/render/localbus/credentials/`의 개발용 고정 파일(`c03`·`c04`·`c05`·`c01-opcua` 등)과 `acl.drivers`를 같은 경로로 붙인다.
- 드라이버 ACL (`render/localbus/acl.drivers`, C15 렌더링, 쓰기 줄 없음 — MUST):

```
user c01-{name}
topic write local/v1/raw/{deviceId}       # 그 드라이버의 장치마다
topic write local/v1/birth/{deviceId}
topic write local/v1/conn/{deviceId}
```

- 기본 ACL(로컬 버스 이미지 안, `c03`·`c04`·`c05` 블록만): `c04`는 `read local/v1/cmd/req`, `write local/v1/cmd/ack`, `read local/v1/raw/+`. `c05`는 `write local/v1/sys`·`shadow/reported`, `read conn/+`·`shadow/desired`에 더해 `write local/v1/conn/+`(대리 발행용). v2.2의 `cmd/write`·`cmd/result`·`cmd/alive`는 계약 2.0에서 없앴다.
- `conn`의 끊김 보장: 수집 호스트는 종료 훅에서 모든 장치에 `connected=false, reason="collector stopped"`를 발행한다. 강제 종료처럼 훅이 돌지 못한 경우에는 C05가 그 수집 서비스의 `/internal/stats` 무응답 3회(15초)를 보고 그 드라이버의 장치를 `connected=false, reason="collector unreachable"`로 발행한다. 로컬 버스 Will은 계정 하나에 하나뿐이라 장치별로 쓰지 못한다.
- 로컬 버스 이미지는 `localbus-render`로 passwd·acl을 만들고, SIGHUP을 받으면 다시 만든 뒤 Mosquitto에 SIGHUP을 넘긴다 (재시작 없음, B16-7). `localbus-render`는 `acl.drivers`의 허용 줄만 붙인다 (와일드카드·`pattern`·`cmd/*` 줄은 버림).
- 큐 한도 10,000건. C03은 영속 세션(3,600초)으로 구독하고 PUBACK을 저널 커밋 뒤에 보낸다 (manual ack, Receive Maximum 1,000).

### 2.4 IF-3 엣지 ↔ 사이트 브로커 (MQTT 5, TLS 1.2 이상)

```
spBv1.0/{group_id}/{message_type}/{edge_node_id}[/{device_id}]
iiot/v1/{group_id}/{edge_node_id}/{channel}
```

| 메시지 | QoS | retain | 발행 |
|---|---|---|---|
| `NBIRTH`, `DBIRTH`, `NDATA`, `DDATA`, `DDEATH` | 0 | no | C03 (client id `edge-{E}`) |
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
| `data/ack` (계약 1.1~) | 1 | no | 브리지 → 엣지 | `DataAck` JSON |

DDATA의 MQTT 5 User Property (B02)

| 이름 | 값 | 규칙 |
|---|---|---|
| `jid` | 범위 문자열 (`JidRanges.format`, 예 `1001-1050,1063`) | DDATA에만. 256KB 분할 조각마다 같은 값. 샘플링으로 일부만 실시간으로 보낼 때는 생략 |
| `tier` | `live` · `backfill` | DDATA에만 |

`data/ack` 페이로드 (`DataAck`)

```json
{ "v": 1, "edgeNodeId": "WELD-EDGE-012", "ranges": [[1001, 1850], [1901, 1950]],
  "bridgeTs": 1795400006120, "backfill": { "allowed": true, "maxKBps": 256 } }
```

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

ACK: `commandId`, `stage`, `reasonCode`, `readbackValue`, `edgeTs`, `plcTs`, `agentVersion`, (구현 추가) `plcReason`

| `stage` | 발행 시점 |
|---|---|
| `RECEIVED` | 수신 즉시 |
| `REJECTED` | G4 또는 PLC 거부 |
| `EXECUTED` | 핸드셰이크가 `CMD_DONE`까지 끝난 뒤 (ACK만 받은 시점이 아니다). `readbackValue`에 `CMD_RESULT`를 싣는다. 그다음이 재읽기다 |
| `VERIFIED` | 재읽기 값과 `CMD_RESULT`가 허용오차 이내 |
| `EXPIRED` | TTL 경과 |

- 핸드셰이크 결과 규칙: 앞 요청의 `ACK`·`NAK`·`DONE`이 `ackTimeout` 안에 내려가지 않으면 새 요청을 쓰지 않고 `E_PLC_TIMEOUT`으로 끝낸다 (PLC 미실행 확정). 끝난 뒤 `CMD_REQ`를 내리다 난 오류는 이미 얻은 결과(`DONE`·`NAK`)를 바꾸지 않고 경고만 남긴다.
- `reasonCode`: `E_SIG`, `E_TARGET`, `E_EXPIRED`, `E_DUP`, `E_WHITELIST`, `E_PRECONDITION`, `E_LOCAL_DISABLED`, `E_PLC_REJECT`, `E_PLC_TIMEOUT`, `E_READBACK`

헬스 메트릭 (`NDATA _sys/*`, 60초, `SysMetrics`)

| 묶음 | 이름 |
|---|---|
| 호스트 | `cpu_pct`, `mem_pct`, `disk_pct`, `clock_offset_ms`, `docker_ver` |
| 저널 | `buffer_bytes`(미송신 + 미확인 바이트), `buffer_remain_h`, `buffer_oldest_age_s`, `buffer_dropped_total`, `replay_rate`, `journal_state`(`LIVE`·`HOLD`·`REPLAY`·`CONGESTED`) |
| 업링크 (B02) | `uplink_mode`, `sampling_divisor`, `journal_unacked`, `journal_unsent`, `journal_complete_until_ts`, `journal_resent`, `ack_rtt_p95_ms`, `localbus_dropped`, `buffer_full_warn` |
| 수집 | `plc_conn/{deviceId}`, `last_collect_ts/{deviceId}`, `collect_err_cnt` |
| 버전 | `agent_ver`, `connector_ver`(`{name}@{version}` 쉼표 목록), `contract_ver`, `deploy_rev`, `deployer_ver`, `image_ver` |
| 컨테이너 | `unhealthy_cnt`, `container_restarts` |
| 보안·운영 | `cert_days_left`, `cmd_local_enabled`, `last_local_op` |

### 2.5 IF-4 브리지 ↔ Kafka ↔ 허브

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
| 브리지 내부 | 리더 선출 | `iiot.bridge.leader.{site}` (파티션 1, 보존 1시간) | — | `ACQUIRED` 기록 (관찰용) |
| 허브 | C09 | `iiot.std.{site}` | `asset_id` | Protobuf `hd.iiot.std.v1.StdRecord` |
| 허브 | C12 | `iiot.device.state` (compact) | `{site}/{edgeNodeId}[/{deviceId}]` | JSON `StateRecord` (`kind`, `state`, `baseState`, `reason`, `bdSeq`, `maintenance`, `since`, …) |

- 공통 헤더 9종: `site`, `groupId`, `edgeNodeId`, `deviceId`, `msgType`, `seq`, `brokerRecvTs`, `bridgeId`, `contractVer`. B02 헤더 `jid`·`tier`는 `iiot.raw`의 DDATA에만.
- `iiot.std` 헤더: `contentType=application/x-protobuf;type=hd.iiot.std.v1.StdRecord`, `site`, `edgeNodeId`, `deviceId`, `contractVer` (+ 재처리분 `reprocessed=true`). 헤더가 없으면 1차 JSON `StdRecord`로 읽는다.
- `iiot.unmapped` 헤더: `unmappedReason`(`NO_BINDING`·`NO_BIRTH`), `unmappedMetrics`, `sourceTopic/Partition/Offset`. `iiot.dlq` 헤더: `dlqReason`, `dlqDetail`, `dlqTs`, `source*`, (메트릭 단위) `sourceMetric`.
- 프로듀서: `acks=all`, idempotence, lz4. 하향 컨슈머 그룹 `bridge-{site}`, 리더 그룹 `bridge-{site}-leader`.

`StdRecord` (`proto/std_record.proto`)

```protobuf
syntax = "proto3";
package hd.iiot.std.v1;
message StdRecord {
  string asset_id = 1;  string metric_id = 2;  int64 ts_ms = 3;
  oneof value { double d = 4; int64 i = 5; bool b = 6; string s = 7; }
  string quality = 8;   string unit = 9;       bool is_historical = 10;
  string site = 11;     string edge_node_id = 12;  string device_id = 13;
  string source_metric = 14;  string contract_ver = 15;
}
```

접속 패키지 (P5 → P4, `kafka-connection-{site}.json`, 스키마 `connection-package.schema.json`)

```json
{
  "site": "HHI-D01-P03",
  "bootstrapServers": "kafka-d01.hhi.local:9093",
  "principal": "bridge-HHI-D01-P03",
  "auth": "mtls",
  "topics": {
    "write": ["iiot.raw.HHI-D01-P03", "iiot.device.birth.HHI-D01-P03", "iiot.device.lifecycle",
              "iiot.device.health", "iiot.cmd.result", "iiot.device.shadow.reported",
              "iiot.bridge.leader.HHI-D01-P03"],
    "read": ["iiot.cmd.request.HHI-D01-P03", "iiot.device.shadow.desired.HHI-D01-P03",
             "iiot.bridge.leader.HHI-D01-P03", "iiot.device.birth.HHI-D01-P03"]
  },
  "caCert": "-----BEGIN CERTIFICATE-----…",
  "contractVer": "2.0"
}
```

- Kafka 콘솔이 내보내는 패키지에는 계약 목록(`ConnectionPackage.bridgeTopics`: 쓰기 6, 읽기 2)에 더해 리더 토픽 `iiot.bridge.leader.{site}`(쓰기·읽기)와 스탠바이 BIRTH 캐시용 `iiot.device.birth.{site}`(읽기)가 **들어 있다** (P5 `ConnectionPackages.bridgeTopics`). 브리지와 사이트 콘솔은 이 둘이 없는 옛 패키지를 "쓰기 토픽 없음"·"읽기 토픽 없음"으로 거부한다. 계약 라이브러리의 목록에 올리는 것은 남은 후보다 (2부 B06).

### 2.6 IF-5 인증서 (EST, RFC 7030), 등록 정보, 등록 코드

| 항목 | 값 |
|---|---|
| 경로 | `/.well-known/est/cacerts`, `simpleenroll`(Bearer 1회용 토큰), `simplereenroll`(기존 인증서 mTLS) |
| Subject | `CN={edge_node_id}, OU={group_id}` (C15의 최초 CSR은 CN만, C20이 OU·SAN을 등록값으로 채움) |
| SAN | `URI:urn:iiot:{group_id}:{edge_node_id}` |
| 키 | ECDSA P-256, clientAuth |
| 유효기간 | 365일, 만료 30일 전 갱신 시도 |
| 오류 | 401 토큰, 403 ID 불일치·폐기된 인증서·접속 금지 중인 엣지의 갱신, 409 유효 인증서 있음, 429 갱신 횟수 초과(1시간 3회, `Retry-After`), 503 PKI 불가(`Retry-After: 300`, 토큰 미소모) |

등록 정보 (`EnrollPack`, 스키마 `enroll-pack.schema.json`) — 엣지가 등록 코드를 내고 C20 `POST /.well-known/iiot/enroll-pack`에서 받는 응답이다. 사람이 이 JSON을 꾸러미 파일로 옮기는 방식과 토큰 직접 입력은 2027-01-02에 없앴고, 등록 코드가 유일한 등록 방법이다.

```json
{
  "v": 1, "edgeNodeId": "WELD-EDGE-013", "groupId": "HHI-D01-P03",
  "registry": "harbor.p03.local:5000", "ra": "https://est.p03.local:8443",
  "raCaSha256": "9f2c…", "hosts": { "mqtt.p03.local": "10.30.1.10" },
  "token": "…", "expiresAt": 1798600000000
}
```

| 규칙 | 수준 | 구현 |
|---|---|---|
| 등록 정보는 C15가 등록 코드를 내고 C20에서만 받는다. 메모리에서만 쓰고, 파일·표준 입력·명령 인자·환경변수로 받는 길은 없다 | MUST | C15 [구현] |
| 코드·토큰은 디스크·로그·감사 기록에 남기지 않음 (`--code` 값은 `***`) | MUST | [구현] |
| `raCaSha256`이 `/etc/iiot/trust/ca-roots.pem`의 CA DER SHA-256과 다르면 토큰을 쓰기 전에 중단 (종료 30) | MUST | [구현] |
| `hosts`는 있을 때만, `/etc/hosts`의 `# BEGIN iiot-agent` … `# END iiot-agent` 구역에만 | MAY | [구현] |
| 토큰은 엣지가 코드를 낼 때 C20이 만든다 (24시간, 1회). 새로 만들면 그 엣지의 이전 미사용 토큰은 무효 | MUST | C20 [구현] |

### 2.7 IF-6 번들·엣지 설정·팩

OCI 형식 공통

| 아티팩트 | 저장소 | artifactType / layer | 서명 키 |
|---|---|---|---|
| 공통 배포 번들 | `iiot/edge-bundle:{v<버전>\|ring}` | `application/vnd.iiot.edge.bundle.v1` / `…bundle.layer.v1.tar+gzip` | `cosign` |
| 엣지 설정 번들 | `iiot/edge-config/{엣지 소문자}:current` (`BundleSpec.configRepo()`) | `application/vnd.iiot.edge.config.v1` / `…config.layer.v1+yaml` | `cosign` |
| 수집 드라이버 팩 | `iiot/edge-driver/{name}:{version\|ring}` | `application/vnd.iiot.edge.driver.v1` / `…driver.layer.v1.tar+gzip` | `driver-sign` |
| 명령 링크 팩 | `iiot/edge-cmdlink/{name}:{version\|ring}` | `application/vnd.iiot.edge.cmdlink.v1` / `…cmdlink.layer.v1.tar+gzip` | `driver-sign` |

- 서명: 같은 저장소의 `sha256-<hex>.sig` 태그, layer `application/vnd.dev.cosign.simplesigning.v1+json`, annotation `dev.cosignproject.cosign/signature` = base64(ECDSA P-256 / SHA-256 DER). payload의 digest가 대상과 같고 키로 서명이 맞으면 통과. 서명 layer가 여럿이면 하나만 통과해도 됨 (키 교체). payload의 `docker-reference`는 보지 않는다 (미러 주소가 다를 수 있음).
- 종류 경계 (같은 드라이버 키로 서명하므로 MUST): 드라이버 저장소에 명령 링크 artifactType·layer·`cmdlink.yaml`·`kind: EdgeCommandLink`가 있거나 그 반대면 거부.

`bundle.yaml` (3.1.0)

```yaml
apiVersion: iiot/v2
kind: EdgeBundle
version: 3.1.0
contractVer: "2.0"
minAgentVer: 2.1.0                                  # 로컬 버스 계정을 C15가 만든다 (3.0.0 은 2.0.0)
services: [localbus, uplink, health, cmd]          # 정적 서비스만. collector-* 는 C15가 드라이버마다 만든다
collectorHost:
  image: ${IIOT_REGISTRY}/iiot/collector-host@sha256:<CI가 채움>
  version: 3.0.0
cmd:
  version: 3.0.0                                   # cmdlink.yaml minCmdVer 검사용
driverTemplate: config/driver-service.tmpl.yaml
cmdLinkTemplate: config/cmd-links.tmpl.yaml
```

- 번들 디렉터리: `bundle.yaml`, `compose.yaml`(정적 4개, 이미지 다이제스트 고정), `config/`(`driver-service.tmpl.yaml`, `cmd-links.tmpl.yaml`, `driver-denylist.yaml` — 3.1.0부터 `localbus/credentials/` 없음, 번들에 비밀값 없음), `trust/`(`cmd-sign-*.pub`, `driver-sign-*.pub` 각각 최대 2개).
- 드라이버 템플릿 (Go `text/template`, 변수 `Name Version Digest HostImage Cpus Memory`)이 만드는 서비스 (R12): 이미지 `{{.HostImage}}`, `networks: [edge-internal, edge-ot-{{.Name}}]`, `read_only: true`, `tmpfs: [/tmp]`, `user: "1001:1001"`, `oom_score_adj: 0`, `cpus`/`mem_limit` = 팩 값, 환경 `COLLECTOR_DRIVER`, `COLLECTOR_DRIVER_DIR=/opt/iiot/driver`, `COLLECTOR_CONFIG_DIR`, `LOCAL_BUS_USER=c01-{{.Name}}`, 볼륨 3개만(드라이버 디렉터리 ro, 커넥터 설정 ro, 비밀번호 파일 ro), 헬스체크·`depends_on: localbus`.
- 정적 서비스의 계정 파일 마운트 (3.1.0): `uplink` ← `/opt/iiot/current/render/localbus/credentials/c03:/etc/iiot-localbus/c03:ro`, `cmd` ← `c04`, `health` ← `c05`. `localbus`는 `/opt/iiot/current/render/localbus:/etc/iiot-localbus-render:ro`만 붙인다.
- 명령 링크 템플릿 (변수 `.Links = [{Name, Version, Digest}]`): 링크가 있으면 `cmd` 서비스의 `environment.CMD_LINKS`와 `volumes`(`/opt/iiot/cmdlinks/{name}/{hex}:/opt/iiot/cmdlinks/{name}:ro`)만 덧씌우고, 없으면 `services: {}` (R13).

`edge-config.yaml` (`iiot/v2`, 스키마 `edge-config.schema.json`)

```yaml
apiVersion: iiot/v2
kind: EdgeConfig
edgeNodeId: WELD-EDGE-012          # 인증서 CN과 같아야 함
groupId: HHI-D01-P03
ring: ring-25
brokerUrl: mqtts://mqtt.p03.local:8883
profiles: [core, cmd]              # core, cmd (+ 상용 SW용 vendor-*). conn-* 는 거부
journal: { retainHours: 72, replayFactor: 5, rewindSeconds: 10, commitMs: 1000 }   # commitMs → .env IIOT_JOURNAL_COMMIT_MS
drivers:      [ { name: opcua } ]  # version 을 비우면 엣지 ring 태그
commandLinks: [ { name: opcua } ]
uplink: { subscribeCmd: true, tagGroups: [] }   # 선택 (B02)
devices:
  - deviceId: PLC-03
    connector: opcua               # drivers 의 이름 또는 vendor
    endpoint: opc.tcp://10.20.3.13:4840
    scanIntervalMs: 1000
    params: { security: none }     # 프로토콜 고유 값은 params 에만 (팩 스키마가 정함)
    tags:
      - { tag: weld/current,    type: Float, engUnit: A, addr: 'ns=3;s="DB10"."Weld"."Current"' }
      - { tag: weld/current_sp, type: Float, engUnit: A, addr: 'ns=3;s="DB10"."Weld"."CurrentSp"' }
    command:
      link: opcua                  # commandLinks 의 이름. 기본값 없음
      base: 'ns=3;s="DB20"."Cmd"'
      params: {}                   # ackTimeoutMs, 재읽기 허용오차 등 (링크 스키마)
      whitelist:
        - { commandCode: 1201, tag: weld/current_sp, min: 80.0, max: 320.0 }
```

검사 3단계 (`EdgeConfigValidator`, Go `internal/edgeconfig`)

| 단계 | 내용 | 실패 시 |
|---|---|---|
| 구조 `structure` | `iiot/v1`, 1.x 필드(`nodeId`, `address`, `words`, `field`, `allowWrite`…), 알 수 없는 필드, `conn-*` 프로파일 | 필드별 사유 (예 `field nodeId is not allowed in iiot/v2; use addr`), 변환 안내 |
| 공통 `check` | ID·중복·태그 이름·`type`, `connector` ∈ `drivers` ∪ {`vendor`}, `command.link` ∈ `commandLinks`, `command.base` 필수, 화이트리스트(항목마다 `commandCode`·`tag`·`min`·`max` 필수 — 스키마 `required`에도 있음), 프로파일 ∈ {`core`, `cmd`} ∪ `vendor-*`, `commandLinks`는 `cmd` 프로파일과 명령 있는 장치 필요. **프로토콜 이름을 모른다** | 거부 |
| 팩 스키마 `validate(c, edge, catalog)` | 장치(`command` 제외) → 드라이버 팩 스키마, `{endpoint, base, params, deviceParams}` → 링크 팩 스키마 | 장치·경로별 사유 (`devices[PLC-07]` / `params.unitId`) |

- 검사 지점: 콘솔 게시·검증(3단계 모두, catalog = D11이 미러에서 읽은 팩), C15 동기화(팩을 푼 뒤 3단계), `bundlectl push-config`(1·2단계), `driver-tck`·`cmdlink-tck`(예시 장치), `bundlectl push-driver`·`push-cmdlink`(스키마 존재·프로파일).
- v1 → v2 변환: 계약 `EdgeConfigMigrator.v1ToV2`(Java), `bundlectl migrate-config`(Go), 콘솔 `POST /api/edges/{edge}/config/migrate`. 같은 벡터 `test-vectors/migrate`(001: 문제 0, 002: 문제 2). 링크가 있던 connector 목록(`LINKABLE`)만 변환기에 남은 유일한 프로토콜 이름이다.

커넥터 스키마 프로파일 v1 (`schemas/connector-schema-profile-v1.md`, `ConnectorSchema`·Go `internal/connschema`)

- 팩의 `schema/connector.schema.json`은 **필수**(D-4)이고 JSON Schema의 한정된 부분집합만 쓴다. 프로파일 밖 키워드(`$ref`, `$defs`, `if`, 비불리언 `additionalProperties` 등)가 있으면 스키마 자체를 거부한다. 공식 팩은 `additionalProperties: false`로 장치·`params`·태그를 닫는다.
- 공용 벡터 `test-vectors/connector-schema/*.json` 4개를 Java·Go가 같은 오류 경로 집합으로 통과한다.

`driver.yaml` (v2, `DriverManifest`)

| 키 | 규칙 |
|---|---|
| `apiVersion: iiot/v2`, `kind: EdgeDriver`, `name`(`^[a-z][a-z0-9]{1,15}$`, 저장소 이름과 같음), `version` | 필수 |
| `spiVersion: "2"`, `minHostVer` ≤ 번들 `collectorHost.version` | 필수 |
| `resources` cpus ≤ 1.0, memory ≤ 1g | MUST |
| `native: false` | MUST (예외 기준 미정, O-23) |
| `review.id`, `review.reviewers ≥ 1` | 필수 |
| `egress` (목적지 포트) | 선언만. 강제하지 않음 (2부 G1) |
| `capabilities`, `allowWrite`, `review.level` | 없음 (있으면 거부) |

`cmdlink.yaml` (`CommandLinkManifest`)

| 키 | 규칙 |
|---|---|
| `apiVersion: iiot/v2`, `kind: EdgeCommandLink`, `name`, `version` | 필수 |
| `spiVersion: "1"`, `minCmdVer` ≤ 번들 `cmd.version` | 필수 |
| `review.reviewers ≥ 2` | MUST (C15·콘솔·`bundlectl` 강제) |
| `native: false`, 스키마 필수 | MUST |

- 팩 압축: `driver.tar.gz` = `driver.yaml`, `lib/*.jar`(SPI 제외), `schema/connector.schema.json`, `sbom.cdx.json`. `cmdlink.tar.gz` = `cmdlink.yaml`, `lib/*.jar`, `schema/connector.schema.json`, `sbom.cdx.json`.
- 거부 목록 `config/driver-denylist.yaml` (`digests: [sha256:…]`)은 수집 드라이버와 명령 링크 다이제스트에 같이 적용한다.

### 2.8 IF-7 호스트 ↔ 컨테이너

| 경로 | 용도 | 쓰는 쪽 → 읽는 쪽 |
|---|---|---|
| `/etc/iiot/certs/` | 엣지 인증서·키(개발 PEM) | C15 → `uplink`(ro), `cmd`(인증서만) |
| `/etc/iiot/trust/` | `cmd-sign-*.pub`, `cosign.pub`, `driver-sign-*.pub`, `ca-roots.pem` | 골든 이미지·C15 → `cmd`(ro), C15 |
| `/etc/iiot/local/cmd-switch` | 로컬 명령 스위치 (`enabled`일 때만 켜짐). 설치물(deb, 골든 이미지)은 `disabled`로 만들고 이미 있으면 건드리지 않는다 | 현장 조작(`iiot-agent local cmd-switch`) → `cmd`(ro) |
| `/opt/iiot/releases/{번들 다이제스트}/`, `/opt/iiot/current` | 풀린 번들 + `render/` | C15 |
| `/opt/iiot/current/render/connectors/{deviceId}.yaml` | 장치별 커넥터 설정 (= `devices[]` 원소 그대로) | C15 → `collector-*`, `cmd`(ro) |
| `/opt/iiot/current/render/uplink.yaml` | 엣지 설정 `uplink` 블록 원문 (없으면 `{}`) | C15 → `uplink`(ro) |
| `/opt/iiot/current/render/compose.drivers.yaml`, `compose.cmd.yaml` | 드라이버 서비스, cmd 덧씌움 | C15 → compose |
| `/opt/iiot/current/render/localbus/{acl.drivers, credentials/{c03,c04,c05,c01-*}}` | 로컬 버스 계정(0644)·드라이버 ACL | C15 → `localbus`(디렉터리 ro), `uplink`·`cmd`·`health`·`collector-*`(자기 계정 파일 하나만 ro) |
| `/opt/iiot/drivers/{name}/{hex}/`, `/opt/iiot/cmdlinks/{name}/{hex}/` | 풀린 팩 (드라이버별 현재·직전, 링크별 최근 2개) | C15 → `collector-{name}`, `cmd`(ro) |
| `/var/lib/iiot/buffer/` | 업링크 저널 | `uplink` |
| `/var/lib/iiot/cmd/` | 명령 이력 (24시간) | `cmd` |
| `/var/lib/iiot/agent/` | `state.json`, 로컬 버스 계정 보관소 `localbus/{계정}`(0600, 엣지마다 다른 값) | C15 |
| `/run/iiot/host-metrics.json` | 호스트·컨테이너 지표 (헬스 주기 20초) | C15 → `health`(ro) |
| `/run/iiot/status/edge-status.json` | 수집·업링크·명령 상태 (5초) | `health` → C15(`ui`, `status`) |
| `/run/iiot/agent.lock` | 동기화·적용·갱신 잠금 (flock) | C15 데몬·CLI |
| `/var/log/iiot-agent-audit.log` | 로컬 변경 감사 기록 (JSON 한 줄 `{ts, user, op, args, result}`) | C15 |
| `/dev/tpmrm0` | TPM | `uplink`만 (compose에서 주석 처리, 미구현) |

- `.env` 키는 8개뿐이다 (`BundleSpec.ENV_KEYS`): `IIOT_REGISTRY`, `IIOT_BROKER_URL`, `COMPOSE_PROFILES`, `IIOT_JOURNAL_RETAIN_HOURS`, `IIOT_JOURNAL_REPLAY_FACTOR`, `IIOT_JOURNAL_REWIND_SECONDS`, `IIOT_JOURNAL_COMMIT_MS`(엣지 설정 `journal.commitMs`, 번들이 `uplink` 환경변수로 넘김), `IIOT_CONTRACT_VER`.
- `host-metrics.json` 필드 (`HostMetrics`, 스키마 `host-metrics.schema.json`): `ts`, `cpuPct`, `memPct`, `disk{rootPct, bufferPct}`, `clockOffsetMs`, `dockerVer`, `deployRev`, `configRev`, `certDaysLeft`, `unhealthy`, `restarts`, `containers[{name, state, health, restarts}]`, `lastLocalOp`, `deployerVer`, `imageVer`.
- `edge-status.json` (`EdgeStatus`, 스키마 `edge-status.schema.json`): `ts`, `edgeNodeId`, `uplink{brokerConnected, hostStateOnline, journalState, backlogRows, …B02 필드}`, `collectors[{service, driver, driverVer, devices[{deviceId, connected, reason, lastCollectTs, tags, tagsGood, ratePerSec, errCnt}]}]`, `cmd{localEnabled, received, verified, rejected, last}`, `health{lastSysTs, shadowVersion}`. `ts`가 15초보다 오래되면 C15는 "상태 정보 지연"을 표시한다 (MUST).
- 서비스 간 HTTP (`edge-internal`, 호스트 게시 없음): `GET /internal/stats`(C05가 C03·C01·C04에서 수집), `POST /internal/settings`(섀도 적용). 수집 호스트 응답 `CollectorApi.Stats`, C04 응답 `CmdStatus`(+ `last`, 링크별 상태).

### 2.9 IF-8 운영 지표·콘솔

- Prometheus 텍스트, `/actuator/prometheus`, 공통 라벨 `site`·`component`·`instance`, 이름 `iiot_{component}_{대상}_{단위}`.
- 콘솔 인증은 운영 OIDC(Keycloak), 개발은 설정 파일 사용자(`admin`·`operator`·`viewer`). 역할 `viewer` < `operator` < `admin`. 변경 동작은 누가·언제·무엇을 감사 기록한다. (MUST) 사이트 콘솔의 범위와 예외는 §6.6.

### 2.10 계약 라이브러리 구성

| 모듈·폴더 | 내용 |
|---|---|
| `iiot-contract` | `ContractVersion`, `Topics`(Local·Sparkplug·Iiot), `KafkaTopics`, `KafkaHeaderNames`, `SysMetrics`, `CommandArea`, `BundleSpec`, `IdRules`, `MsgType`, `bundle/BundlePolicy`(R0–R7, R10–R13), `edgeconfig/`(`EdgeConfig`, `EdgeConfigValidator`, `EdgeConfigMigrator`, `PackCatalog`), `connector/ConnectorSchema`, `driver/`, `cmdlink/`, `jws/CommandJws`, `payload/`(`CmdAck`, `DataAck`, `JidRanges`, `EnrollPack`, `EdgeStatus`, `HostMetrics`, `ConnectionPackage`, `StdRecord`, `DeviceState` 등), `sparkplug/SparkplugCodec`(Tahu `sparkplug_b.proto` 생성 클래스 사용), `tls/` |
| `iiot-collector-spi` | 수집 SPI `"2"` (읽기 전용): `CollectorDriverFactory`, `DriverContext(deviceId, endpoint, scanIntervalMs, params, tags, workDir, log)`, `TagConfig(tag, type, engUnit, addr, params)`, `Params`, `poll()`/`subscribe(sink)` |
| `iiot-cmdlink-spi` | 명령 링크 SPI `"1"`: `CommandLinkFactory`, `CommandLink.write/read/readTag`, `CommandField`, `LinkContext`(`params` = `command.params`, `deviceParams` = 장치 `params` 읽기 전용) |
| `schemas/` | `edge-config`, `driver-manifest`, `cmdlink-manifest`, `enroll-pack`, `data-ack`, `edge-status`, `host-metrics`, `connection-package` 스키마, `connector-schema-profile-v1.md`, `test-vectors/{connector-schema, migrate}` |

- 단위 시험 `ContractV20Test`가 공용 벡터를 통과한다. Go 쪽은 `internal/edgeconfig`·`internal/connschema`가 같은 벡터를 통과한다 (S0-20·S0-21).
- 계약에서 없앤 것: `Topics.Local`의 쓰기 대행 토픽, `CmdWrite`·`CmdWriteResult`·`CmdAlive`, `BUILTIN_DRIVERS`, `allowWrite`, `effectiveDrivers()`.

### 2.11 스텁과 적합성 시험

| # | 스텁·도구 | 제공 | 쓰는 파트 |
|---|---|---|---|
| 1 | 설비 시뮬레이터 (opcua·modbus·demo 프로토콜 서버) | P1 | P3, 엣지 쌍 |
| 2 | 사이트 스텁 (브로커 1개, STATE 발행, NCMD, `data-ack` 켜고 끄기) | P3 시험 키트 | P3 |
| 3 | 엣지 스텁 (Sparkplug 엣지 N대, `jid`·`tier`·`data/ack`, 부하·폭주 생성) | P4 시험 키트 | P4, P5 |
| 4 | 개발 Kafka (스텁 Kafka) | P4 `--stubs`, P5 | P4 |
| 5 | raw 생성기, 명령 시험 발행기, 카탈로그 검사기, `jid-check` | P5 시험 키트 | P5, 통합 |
| 6 | 개발 EST (C20 dev 모드), 모의 EST | P4, P2 | P2 |
| 7 | 개발 레지스트리 + `hello`·`hello2` 번들, 흉내 localbus·cmd, 팩 변형 생성 | P2 시험 키트 | P2 |
| 8 | 명령 시험 서명기, 저널 검사기(`journal-inspect`, jid 목록), 번들 정책 검사, 가짜 PLC | P3 시험 키트 | P3, P4 |
| 9 | `driver-tck`, `cmdlink-tck` (핸드셰이크 5종, 가짜 PLC) | P3 SDK | 드라이버·링크 제작자 |

| 적합성 대상 | 기준 | 현재 |
|---|---|---|
| 엣지 (P3) | Sparkplug TCK edge profile + 사내 확장 | 미실행 |
| 브리지 (P4) | Sparkplug TCK host profile + 라우팅·헤더 | 라우팅·헤더만 |
| 시뮬레이터 (P1) | IF-1 주소·타입·핸드셰이크 | 통과 |
| 번들 (P2, P3) | R1–R13 위반 0, 서명 검증 | 통과 |
| 수집 드라이버 팩 | `driver-tck` T1–T9 + TS(스키마) | 공식 4종 PASS (의존 jar 금지 API는 경고) |
| 명령 링크 팩 | `cmdlink-tck` L1–L8 + 핸드셰이크 5종 | 공식 3종 PASS |
| Kafka (P5) | 토픽 카탈로그 차이 0 | 통과 |

---

## 3. P1 설비 시뮬레이터 (스펙 01)

> 개발·시험 전용. 인증이 없고 컨테이너가 root로 돈다. 운영 망에 두지 않는다.

### 3.1 구조 (`com.myiot.sim`)

| 패키지 | 클래스 | 역할 |
|---|---|---|
| (루트) | `SimRuntime` | 설정 읽기, 100ms 틱, PLC별 프로토콜 서버 열기·닫기 (프로토콜 이름을 모름) |
| `config` | `SimConfig` | `sim/v1` 설정, 템플릿 풀기, PLC별 `protocol: [opcua, modbus, demo]` |
| `engine` | `SignalEngine`, `VirtualPlc`, `Tag`, `Model` | 신호 모델 8종 |
| `expr` | `Expr` | formula 모델·인터록 수식 |
| `command` | `CommandProcessor`, `CmdField`, `CommandDriver` | 핸드셰이크·인터록, 시험용 가상 엣지 |
| `fault` | `Fault`, `FaultService` | 장애 10종 |
| `protocol` | `ProtocolServerFactory`, `ProtocolServer`, `ProtocolRegistry`, `ProtocolHost`, `ProtocolFaults` | **프로토콜 서버 SPI** (B16-9). ServiceLoader 발견, `/opt/sim/plugins` 외부 jar 적재 |
| `opcua` | `PlcOpcUaServer`, `PlcNamespace` | Eclipse Milo 0.6.14 (SPI 구현) |
| `modbus` | `ModbusTcpServer`, `WordCodec` | 직접 구현. 기능 코드 03·04·06·16 (SPI 구현) |
| `protocol/demo` | `DemoTextServer` | 한 줄 텍스트 프로토콜 예제 (SPI 구현) |
| `scenario` | `ScenarioService` | YAML 시간표 실행 |
| `mqtt` | `MqttModules` | 일반 MQTT 장치·LoRa LNS 흉내 (기본 꺼짐) |
| `api` | `ApiController` | REST |

### 3.2 가상 PLC

| 템플릿 | 태그 수 | 예 |
|---|---|---|
| `weld-robot` | 12 | PLC-03. OPC UA 4842, Modbus 1504 → 504 |
| `pump` | 8 | PUMP-01. OPC UA 4841, Modbus 1503 → 503 |
| `generic` | 1–1000 (기본 100) | 부하용 `sim-load-20x250.yaml` |

- 신호 모델: `constant`, `sine`, `ramp`, `randomWalk`, `step`, `counter`, `csvReplay`, `formula`. 값은 seed·태그 이름·틱 번호로만 정해진다.
- PLC-03 주요 태그: `Current`(sine 180–260 A, HR 100), `Voltage`(HR 102), `CurrentSp`(명령 1201, HR 104), `VoltageSp`(명령 1202, HR 106), `Run.State`(step 0 → 1 → 2, HR 110).

### 3.3 명령 처리

- `CMD_REQ`가 0 → 1로 바뀌는 순간의 SEQ·CODE·VALUE로 판정. 수락: 150ms 뒤 ACK, 600ms 뒤 값 적용·RESULT·DONE.
- 판정 순서: ① `HB_EDGE` 5초 정지 → 사유 9, ② `cmdReject` 장애, ③ 허용되지 않은 CODE → 사유 5, ④ 인터록(PLC-03: State ≠ 1 → 3, 값 범위 밖 → 4).
- 같은 `CMD_SEQ`는 다시 실행하지 않고 직전 결과를 돌려준다. 프로토콜 서버마다 명령 영역 어댑터가 같은 `CommandProcessor`를 부른다 (R 필드 쓰기는 거부).

### 3.4 장애 주입 (`POST /api/faults`)

`disconnect`, `quality`, `freeze`, `clockSkew`, `slow`, `burst`, `cmdTimeout`, `cmdReject`, `readbackDrift`, `noResponse`(B16-9, 접속은 두고 무응답 — 모든 프로토콜 서버). `disconnect`·`slow`·`noResponse`는 `ProtocolFaults`로 각 서버에 전달된다.

### 3.5 API

| 묶음 | 경로 |
|---|---|
| PLC·태그 | `GET /api/plcs`(`protocols[]` 포함), `GET /api/plcs/{deviceId}/tags[/{name}[/trend]]`, `PUT …/model`, `PUT`·`DELETE …/value` |
| 명령 | `GET /api/plcs/{deviceId}/command`, `POST …/command/test`, `GET /api/commands` |
| 장애 | `GET`·`POST /api/faults`, `DELETE /api/faults/{id}` |
| 시나리오 | `GET /api/scenarios`, `POST /api/scenarios/{name}/run?speed=`, `GET`·`DELETE /api/scenarios/runs[/{id}]` |
| 정보 | `GET /api/info`(`protocolServers`), `GET /api/templates` |

### 3.6 수용 기준

| ID | 항목 | 확인 | 근거 |
|---|---|---|---|
| S1-01 | OPC UA 클라이언트 접속·탐색·구독 | 부분 | Milo 클라이언트 단위 시험. 타 제품(UaExpert 등) 미확인 |
| S1-02 | 주소·타입 검사 | 확인 | 단위 |
| S1-03 | 20대 × 250개, 1초, 지터 p95 100ms, 1시간 | 부분 | 약 80초, p95 0.28ms. 1시간 미실행 |
| S1-04 | 같은 seed → 같은 값 열 | 확인 | 단위 |
| S1-05–07 | 명령 수락·거부·무응답·재읽기 불일치·SEQ 재전송 | 확인 | 단위·스택 (ACK +152ms, DONE +610ms) |
| S1-08 | `disconnect` 10분 후 복귀 | 부분 | 60배속 |
| S1-09 | Modbus REAL = OPC UA 값 | 확인 | 단위·스택 |
| S1-10 | 시나리오 7종 | 확인 | 스택 (54단계) |
| S1-11 | `demo` 프로토콜 서버 플러그인 (B16-9) | 확인 | 단위 37건, 시나리오 7종, demo 명령 수락(DONE 624ms)·noResponse·disconnect, 외부 jar(`ext-demo`) 적재 |

- 시험: `flock … docker build -f l1-equipment/spec01-equipment-simulator/Dockerfile --target test .` (단위 37건), `deploy/smoke-test.sh`(스택).
- 하지 않은 것: coil·discrete input, OPC UA 보안(None·익명만), 화면 5종의 브라우저 확인, REST로 바꾼 값의 저장, LNS·일반 MQTT 모듈의 실제 브로커 실행.

---

## 4. P2 엣지 배포 에이전트 C15 (스펙 02, `iiot-agent` 2.1.0)

### 4.1 패키지

| 패키지 | 역할 |
|---|---|
| `cmd/iiot-agent` | CLI·데몬. `dev_allowed.go`/`dev_prod.go` (`-tags prod`는 `--dev` 거부) |
| `cmd/bundlectl` | 번들·설정·팩 게시·검증·변환 도구 |
| `internal/agent` | enroll(등록 코드), preflight, sync·apply·rollback, renew, 팩 공통(`packs.go`), 수집 드라이버(`drivers.go`), 명령 링크(`cmdlinks.go`), 로컬 버스 SIGHUP(`localbus.go`), 잠금·감사(`audit.go`), endpoint·cmd-switch·unenroll·reenroll(`onboard.go`), status·diag·inspect, run 루프 |
| `internal/driverpack`, `internal/cmdlinkpack` | `driver.yaml` v2·`cmdlink.yaml` 검사 (Java와 같은 규칙·문구) |
| `internal/connschema` | 커넥터 스키마 프로파일 v1 검증기 |
| `internal/edgeconfig` | 엣지 설정 v2 구조·공통·팩 스키마 검사, v1 → v2 변환(`migrate.go`) |
| `internal/policy` | R1–R13, compose 파일 합치기, cmd 덧씌움 합치기 |
| `internal/render` | `.env`, 커넥터 파일, `uplink.yaml`, `compose.drivers.yaml`, `compose.cmd.yaml`, `localbus/`, 신뢰 키 |
| `internal/oci`, `internal/est`, `internal/estmock`, `internal/keys`, `internal/state`, `internal/tui`, `internal/dockerx`, `internal/testvectors` | OCI 클라이언트·서명, EST 클라이언트·모의 서버, 키 공급자(TPM 자리 + PEM), 상태 기계, 대시보드, docker 실행, 공용 벡터 찾기 |
| `packaging/` | systemd 유닛, deb(`build-deb.sh` — 버전 기본값은 코드의 `version.Version`), 골든 이미지 레시피(`build-golden-image.sh`, `daemon.json`, `nftables.conf` — 실행하지 않음). 설치물은 로컬 명령 스위치를 `disabled`로 만든다 |
| `testkit/` | 프로젝트 `iiot-agent-kit`: registry(5001), mock-est(8444), edge-host(DinD), `kit.sh`(이미지 태그는 `KIT_TAG`, 기본 `dev`), 번들 `hello`·`hello2`, 설정 v2·v1, `tests/acceptance.sh` |

### 4.2 CLI

등록 코드 (2027-01-01 추가, 2027-01-02부터 유일한 등록 방법): 사람이 전하는 것은 이 짧은 임시 번호뿐이다

| 항목 | 값 |
|---|---|
| 발급 | 콘솔 `POST /api/edges/{edge}/code` (operator) → `{id, edgeNodeId, code:"K7QF-2M9P", site, command, reenrollCommand, expiresAt}`. 글자 31종(0·O·1·I·L 제외) 8자. 엣지당 유효 1개, 유효기간 = 토큰(24시간). 무효화 `DELETE /api/edges/{edge}/codes/{id}`. 재발급 `POST /api/edges/{edge}/reissue`도 유효 인증서를 폐기한 뒤 같은 응답(+ `revoked`, 헤더 `X-Revoked-Serials`)으로 새 코드를 낸다 |
| 저장 | `enroll_code`(콘솔 DB V3): 정규화한 코드(영숫자만, 대문자)의 SHA-256, **토큰이 빠진 등록 정보**, 교환 횟수·마지막 출발지 |
| 교환 | C20 `POST /.well-known/iiot/enroll-pack`, 본문 `{"code":"…"}` → 200 `EnrollPack` (토큰은 이때 새로 만들고 그 엣지의 이전 미사용 토큰은 무효). 클라이언트 인증서 없음 |
| 오류 | 401 틀림·만료·사용됨·무효·교환 상한(5회), 403 엣지 없음·비활성, 409 유효 인증서 있음, 429 틀린 코드 10분 10회(출발지 주소별, `Retry-After`), 503 콘솔 DB 불가 |
| 닫힘 | `simpleenroll`로 그 엣지의 인증서가 발급되면 `used_at`. 교환은 `cert_event`에 `action=code` |
| C15 | `enroll [--site 주소] [--code 코드]`, `reenroll [--site 주소] [--code 코드]`(재발급으로 받은 새 코드). 주소는 `/etc/iiot/site`(한 줄)가 있으면 생략, 코드는 비우면 묻는다. 401·403 → 10, 409·불통·인증서 → 12, 429 → 24 |

| 규칙 | 수준 | 구현 |
|---|---|---|
| 코드를 내기 전에 서버 인증서가 `ca-roots.pem`으로 이어지는 serverAuth 인증서인지 TLS 연결에서 확인 (아니면 코드를 보내지 않음). 이름은 받은 등록 정보의 RA 이름으로 확인 (이때는 `hosts`가 없어 IP로 붙는다) | MUST | C15 [구현] |
| 받은 등록 정보는 메모리에서만 쓰고, `raCaSha256` 대조(토큰을 쓰기 전, 30) → `hosts` → 사전 점검(30)을 거친 뒤에 인증서를 요청 | MUST | [구현] |
| 코드 원문은 저장하지 않음. 감사 기록의 `--code` 값은 `***` | MUST | 콘솔·C15 [구현] |

```
iiot-agent [--root DIR] [--dev] <명령>
등록   enroll [--site 주소] [--code 코드] [--plain-http] [--health-gate 120|240s] [간격 옵션] [--keep-releases N] [--no-sync]
                                     등록 코드로 (유일한 등록 방법. 비우면 묻는다)   0/10/11/12/20/21/24/30
       reenroll [--site 주소] [--code 코드]   콘솔 재발급의 새 코드로. 같은 ID, 새 키·새 인증서 (저널·릴리스 유지)   10/11/12/24
       preflight [--json]            단독 진단용 (enroll 이 같은 점검을 스스로 한다)   30 = FAIL 항목 있음
       (2027-01-02 에 없앰: enroll --pack, enroll --edge … --registry … --ra … [--token], reenroll --pack, preflight --pack, preflight --registry/--ra)
       unenroll [--purge] [--yes]    33 = 확인 문구 불일치. --purge: 인증서·상태·릴리스·저널에 더해 /opt/iiot/drivers·cmdlinks, /var/lib/iiot/cmd, 로컬 버스 계정 보관소, iiot-edge 프로젝트의 이름 있는 볼륨을 지우고 cmd-switch 를 disabled 로
조회   status [--json] [--watch] | ui [--once] | cert show | config show [--rendered] | logs [서비스] [-f]
       driver ls|show NAME | cmdlink ls|show NAME | diag --out FILE | version
변경   sync [--check] [--retry-failed] [--json]   0/20/21/23 (--check: 0 변경 없음, 1 변경 있음)
       rollback | renew [--if-due] [--rekey] (24 = EST 429) | endpoint set [--registry] [--ra] (31)
       local cmd-switch on|off|show (32 = 원격 세션: SSH 환경변수, 부모 프로세스 사슬의 sshd, logind REMOTE=1) | driver rollback NAME | cmdlink rollback NAME
       driver install --file PACK --dev | cmdlink install --file PACK --dev   (개발 빌드 전용)
       run                           데몬 (systemd)
```

| 종료 코드 | 뜻 |
|---|---|
| 1 | `status`: RUNNING이 아니거나 unhealthy. `sync --check`: 바뀔 것이 있음 |
| 10 / 11 / 12 | 등록 코드(틀림·만료·사용됨·무효) / ID 불일치 / 사이트 불통·PKI 불가 (409이고 로컬 인증서도 없음 포함) |
| 20 | 번들·설정·팩 거부 (서명, R1–R13, `minAgentVer`, `contractVer ≠ 2.0`, CONFIG_INVALID, 팩 서명·종류·매니페스트·스키마·거부 목록·`minHostVer`/`minCmdVer`, 이전 실패 조합, pull 실패) |
| 21 | 헬스 게이트 미통과 → 롤백 (팩만 실패면 그 팩만, `lastApply.result=partial`) |
| 22 | 롤백 불가 |
| 23 | 다른 작업 진행 중 (잠금 30초) |
| 24 | 인증서 갱신 횟수 제한 (EST 429), 틀린 등록 코드 횟수 제한 (C20 429) |
| 30–33 | 사전 점검 실패(`raCaSha256` 불일치 포함) / endpoint 검증 실패 / 원격 세션 / 확인 문구 불일치 |

- 사전 점검은 `enroll`이 인증서를 받기 직전에 스스로 한다 (등록 전에 `preflight`를 따로 실행하는 단계는 없다). 단독 `preflight [--json]`은 진단용이고, 등록 전에는 사이트 주소를 모르므로 `dns`·`ra`·`clock`·`registry`가 SKIP, 등록 뒤에는 `agent.yaml`의 주소로 본다.
- 사전 점검 항목: `tpm`, `docker`(24+), `compose`(v2.20+), `buffer`(20GiB 권장, 1GiB 미만 실패), `trust`, `dns`, `ra`, `clock`(RA `Date` 대비 60초 초과 실패, 2초 초과 WARN), `registry`, `nic`(IPv4 NIC 2개+), `inbound`(nftables input drop 또는 LISTEN 포트). `--dev`에서는 `tpm` SKIP, `nic`·`inbound`·`buffer`는 WARN.
- 잠금: 동기화·적용·롤백·갱신·endpoint·reenroll·unenroll·팩 롤백은 `/run/iiot/agent.lock`을 데몬과 같이 쓴다. 다음 자동 동기화 = 마지막 동기화(수동 포함) 종료 + 간격.
- 감사: 모든 변경 명령을 `/var/log/iiot-agent-audit.log`에 남기고(`SUDO_USER` 우선), 마지막 변경 요약을 `host-metrics.json`의 `lastLocalOp`로 → C05 `_sys/last_local_op`.

### 4.3 경로·상태

- `/etc/iiot/agent.yaml`(레지스트리, RA, 간격, `dev`), `/var/lib/iiot/agent/state.json`(상태 `UNENROLLED`(등록 전·해제 뒤)·`ENROLLED`·`SYNCING`·`RUNNING`·`DEGRADED`·`ROLLED_BACK`·`CONFIG_INVALID`(받은 엣지 설정이 검사에 걸려 기존 조합으로 도는 중), 적용 조합 `(deployRev, configRev, drivers{}, cmdlinks{})`, `pending`, `failed`, `rejected`, `rejectedDrivers`, `rejectedCmdLinks`, `failedDrivers`, `failedCmdLinks`, `renewHistory`, `lastSyncEndTs`).
- `--root DIR`(`IIOT_ROOT`)는 모든 절대 경로 앞에 붙는 시험용 접두어다.

### 4.4 동기화·적용

| 단계 | 내용 |
|---|---|
| 1 설정 수신 | `iiot/edge-config/{소문자}:current` → 서명(`cosign.pub`) → 구조·공통 검사, `edgeNodeId` = 인증서 CN |
| 2 번들 | `iiot/edge-bundle:{ring}` → 서명 → (메모리에서) R1–R13, `iiot/v2`·`contractVer 2.0`, `minAgentVer` → `/opt/iiot/releases/{digest}/` |
| 3 수집 드라이버 팩 | `drivers` → `version` 또는 `ring` 태그 → 다이제스트 → 번들 `trust/driver-sign-*.pub`로만 서명 검증 → 종류 → `driver.yaml` v2 → 스키마 필수 → 거부 목록 → `/opt/iiot/drivers/{name}/{hex}/` |
| 4 명령 링크 팩 | `commandLinks`(cmd 프로파일일 때만) → 같은 순서, `cmdlink.yaml`(`reviewers ≥ 2`, `minCmdVer`) → `/opt/iiot/cmdlinks/{name}/{hex}/` |
| 5 팩 스키마 검사 | 풀린 팩의 스키마로 엣지 설정 3단계 검사. 위반이면 20, 기존 조합 유지 (S3-33) |
| 6 렌더링 | `.env`(8개 키), 커넥터 파일, `uplink.yaml`, `compose.drivers.yaml`, `compose.cmd.yaml`, `localbus/`(계정 `c03`·`c04`·`c05`·`c01-{이름}`을 보관소에서 읽거나 새로 만들어 `credentials/`에, `acl.drivers`), 신뢰 키 |
| 7 정책 | 합친 결과(`compose.yaml` + 두 덧씌움)에 R1–R13. 같은 서비스가 두 파일에 있으면 거부 |
| 8 로컬 버스 | `render/localbus`가 바뀌었으면 **`up` 전에** `docker kill -s HUP` → 10초 안에 새 계정으로 `mosquitto_sub` 접속 확인(27·0 성공) → 실패 때만 `restart localbus` + 경고. 재시작으로도 안 되면 헬스 게이트 실패와 같이 다룬다: 실패 기록(`lastApply`, `failed`)을 남기고 직전 조합으로 롤백 (`ROLLED_BACK`, 종료 21). 되돌릴 조합이 없으면 `DEGRADED` + 종료 21 |
| 9 기동 | 이미지 레지스트리 고정 확인 → `current` 링크 교체(`up` 직전, 실패 시 되돌림) → `pull` → `up -d --wait --wait-timeout {gate} --remove-orphans` (`-f compose.yaml -f render/compose.drivers.yaml -f render/compose.cmd.yaml`) → 꺼진 프로파일 컨테이너 삭제 → `/opt/iiot` 마운트 컨테이너 중 바뀐 것 재시작 |
| 10 헬스 게이트 | 실패한 컨테이너가 바뀐 드라이버 서비스뿐이면 그 드라이버만, `cmd`뿐이고 링크가 바뀌었으면 바뀐 링크만 직전 다이제스트로 (21). 그 밖은 직전 릴리스로 롤백 |

- 실패 조합은 다시 시도하지 않는다 (`sync --retry-failed`로만). 지금 돌고 있는 다이제스트는 실패로 보지 않는다 (B16 통합에서 고친 결함).
- 전원 차단: 적용 전에 `pending`을 적고, 다음 실행이 링크를 되돌리고 반쯤 푼 릴리스를 지운 뒤 처음부터 한다.
- 헬스 감시: 20초마다, 2회 연속 unhealthy면 `docker restart` (스펙 02 v1.0의 30초·3회를 바꿈, 실측 74초). unhealthy·정지 컨테이너가 있거나 인증서 잔여 7일 이하면 `DEGRADED`.
- 인증서: 데몬은 24시간마다 잔여 30일 이하이면 `simplereenroll` → 파일 교체 → `uplink` 재시작. 503이면 5분 뒤 재시도. CLI `renew`는 즉시.
- 설정만 바뀌었을 때: 바뀐 장치의 `collector-{connector}`, 명령이 걸린 장치면 `cmd`, `uplink.yaml`이 바뀌면 `uplink`. ACL·계정 변경은 SIGHUP.

### 4.5 `bundlectl`

| 명령 | 동작 |
|---|---|
| `push-bundle --dir --ref --key [--no-policy]` | 정책 검사 뒤 서명 게시 |
| `push-config --file --ref --key [--no-validate]` | 구조·공통 검사 뒤 서명 게시 |
| `push-driver (--dir\|--file) --registry --key [--ring]` / `verify-driver --ref --pub [--host-ver]` | `driver.yaml` v2 + 스키마 필수 + `cmdlink.yaml` 없음 |
| `push-cmdlink …` / `verify-cmdlink --ref --pub [--cmd-ver]` | `cmdlink.yaml`(reviewers ≥ 2 — `--no-validate`로도 1인 검수 링크는 게시할 수 없다) + 스키마 필수 + `driver.yaml` 없음 |
| `migrate-config --file [-o]` | `iiot/v1` → `iiot/v2`. 0 문제 없음 / 3 고칠 곳 있음 / 1 오류 |
| `policy`, `verify` | 정책 검사, 서명 검증 |

### 4.6 관리 화면(대시보드) `iiot-agent ui`

2027-01-01에 화면을 새로 짰다 (에이전트 2.1.0 소스, 버전 번호는 그대로).

- 홈을 2초마다 다시 그린다: 머리줄, 에이전트(상태, 데몬, 릴리스·설정·링, 인증서, 동기화, 마지막 적용, 저널, 레지스트리·RA), 호스트(CPU·메모리·디스크·저널 파티션, 시각 차이, Docker, 지표 나이), 컨테이너 표(상태·헬스·재시작·설비), 이벤트, 키 막대. 80×24에서 잘리지 않는다(키 막대는 두 줄로 접힌다).
- 화면: 컨테이너 상세(이미지, 헬스 이력, CPU·메모리 추이, 지표, 수집 컨테이너의 설비, 최근 로그), 동기화(현재 조합·명령 링크·직전 릴리스·실패·거부·최근 10회), 인증서, 저널·업링크, 명령(로컬 스위치, 처리 현황, 명령 링크), 로그, 도움말.
- 이벤트: 화면이 떠 있는 동안만 기억한다(200건). 화면에서 한 조작의 시작·결과와 그 에이전트 로그, 그리고 2초마다 비교해 찾은 변화(상태, 데몬, 컨테이너, 동기화, 적용, 인증서, 상태 파일 지연, 저널, 브로커, 설비 연결, 명령 스위치, 최근 명령).
- 값의 출처: `state.json`, `host-metrics.json`, `edge-status.json`, Docker(`inspect`, `stats`), 인증서 파일, `/proc`(데몬). 상태는 색과 함께 글자로도 쓴다.
- 키: ↑↓ Enter Esc `s`(동기화 화면 → `s` 지금 동기화, `b` 롤백) `b`(롤백) `n`(인증서 화면 → `r` 지금 갱신) `r`(컨테이너 재시작) `l` `u`(저널) `c`(명령 화면 → `t` 스위치 전환) `a`(에이전트 로그) `d` `L`(한국어/English) `?` `q`. 변경 키는 root(euid 0)에서만 보이고 동작하며 감사 기록(`ui sync`·`ui rollback`·`ui renew`·`ui restart`·`ui cmd-switch`)에 남는다. 스위치 전환은 CLI와 같이 원격 세션에서 거부된다.
- `--lang ko|en`(또는 `IIOT_UI_LANG`)으로 언어를 고른다. 터미널이 아니거나 `--once`면 한 번 출력하고 0 (컨테이너가 많으면 줄을 늘려 모두 보인다).

### 4.7 수용 기준 (`testkit/tests/acceptance.sh`, **PASS 202 / FAIL 0**, 2026-12-31, 에이전트 2.1.0)

확인 환경: DinD 엣지 호스트, 시험 키트 `hello`·`hello2` 번들(busybox 흉내 localbus·cmd), 간격 단축(health 5초, 게이트 30초). 운영 기본값(120초 게이트, 5분 동기화) 장시간 시험은 아님.

| # | 시험 | 확인 | 근거 |
|---|---|---|---|
| S2-01 | 새 PC에서 `enroll` 1회 | 확인 | 종료 0, RUNNING, 8초 (hello 번들) |
| S2-02 | 만료·없는 등록 코드 (예전: 만료·재사용 토큰) | 확인 | 종료 10 |
| S2-03 | 등록값과 다른 ID | 확인 | 종료 11 |
| S2-04 | 서명 없는 번들 | 확인 | 종료 20, 디스크에 풀지 않음 |
| S2-05 | 포트 게시 번들 | 확인 | 종료 20 `R2` |
| S2-06 | 헬스 미통과 번들 | 확인 (게이트 30초) | 21, ROLLED_BACK |
| S2-07 | 컨테이너 hang | 확인 (운영 기본값) | 74초에 재시작 (기준 90초) |
| S2-08 | 레지스트리 중단 | 확인 | 20, 컨테이너 유지 |
| S2-09 | 컨테이너 수동 삭제 | 확인 (sync 10초) | 주기 동기화가 복구 |
| S2-10 | 프로파일 변경 | 확인 | 그 컨테이너만 |
| S2-11 | 다른 엣지 설정 | 확인 | 20 CONFIG_INVALID |
| S2-12 | 잔여 30일 인증서 | 부분 | 갱신·uplink 재시작. "데이터 유실 없음"은 hello 번들로 볼 수 없음 |
| S2-13 | 적용 중 전원 차단 | 부분 | `kill -9`로 대신 |
| S2-14 | 지표 파일 | 확인 | |
| S2-15 | 골든 이미지 실제 PC에서 등록 코드로 enroll (사전 점검 포함. 예전: preflight → enroll --pack) | 부분 | DinD 개발 경로만. 골든 이미지·TPM 없음 |
| S2-16 | TPM 없는 PC | 부분 | 단위 (`FAIL tpm`, 30) |
| S2-17 | 시각 오차 5분 | 부분 | 단위 (`FAIL clock`) |
| S2-18 | `raCaSha256` 변조 (등록 코드로 받은 등록 정보) | 확인 | 30, 토큰 미소모 (발급 기록 없음) |
| S2-19 | 코드·토큰 검색 0건 | 확인 | 디스크·로그·감사 |
| S2-20 | 디스크 교체 뒤 reissue → enroll | 부분 | 단위 (`TestReenroll`). 옛 인증서 접속 거부는 P4 |
| S2-21 | `unenroll --purge` | 확인 | TPM 키 삭제는 없음 (PEM만) |
| S2-22 | SSH 세션 cmd-switch on | 확인 | 32 (환경변수로 판별) |
| S2-23 | `endpoint set` 잘못된 주소 | 확인 | 31 |
| S2-24 | 전원 재투입 | 미확인 | systemd 실기 없음 |
| S2-25–S2-34 | `ui` 홈·상세·지연 표시, 수동 동기화, 잠금, `renew`·429, `sync --check`, `--once`, 일반 계정 | 확인 (S2-26·S2-28은 단위) | `TestNavigation`, `TestStale`, `TestLockBusy`, `TestSyncCheck` 등 |
| S3-19 | 새 드라이버 팩 → 그 서비스만, localbus SIGHUP | 확인 | 키트 + 엣지 쌍(S6-07) |
| S3-20 | 무서명·번들 키 서명 팩 | 확인 | 20 |
| S3-21 | `spiVersion`·`minHostVer` | 부분 | 단위 |
| S3-22 | 드라이버 갱신 헬스 실패 → 그 드라이버만 | 확인 | 키트 + 엣지 쌍 |
| S3-23 | 다른 장치 토픽 → ACL | 부분 | 렌더링은 단위, 거부는 P3 localbus 이미지 시험 |
| S3-24 | 자원 상한·native | 부분 | 단위 |
| S3-30 | 거부 목록 | 부분 | 단위 |
| S0-20 / S0-21 | 변환·커넥터 스키마 공용 벡터 (Go) | 확인 | `TestMigrateVectors`, `connschema.TestVectors` |
| S0-22 | `iiot/v1`·옛 필드·알 수 없는 필드 | 확인 | 단위 + 키트 |
| S3-33 | 스키마 위반 설정 직접 게시 | 확인 | 키트 + 엣지 쌍 (20, 기존 수집 유지) |
| S3-34 | SPI 1 팩, 스키마 없는 팩 | 확인 | 게시 거부, 직접 올린 것도 20 |
| S3-36 | 프로토콜 이름 검색 | 확인 | `migrate.go` 1곳뿐 |
| S3-38 | 번들 키 링크·종류 불일치·1인 검수 | 확인 | 20 |
| S3-39 | 링크 갱신 헬스 실패 → 그 링크만 | 확인 | 키트 |

- 하지 않은 것: TPM·PKCS#11 키 공급자(운영 빌드로는 등록 불가), 골든 이미지 빌드, deb 설치·rpm, Harbor Bearer 인증, cosign keyless, 실제 전원 차단, egress 규칙(DOCKER-USER), TPM 키 증명·삭제, 실제 SSH 로그인 판별.

---

## 5. P3 엣지 런타임 (스펙 03)

### 5.1 모듈과 서비스

| 모듈 | 산출물 | 하는 일 |
|---|---|---|
| `edge-common` | 공용 jar | `LocalBus`, `ConnectorFiles`, `ModbusCodec`, `InternalApi`, `CollectorApi`, `driver/`(`DriverLoader` 격리 로더, `DeviceContext`) |
| `localbus` | `iiot/mosquitto` | C02. 계정·ACL, `localbus-render`, SIGHUP 재적재 진입점 |
| `collector-host` | `iiot/collector-host` 3.0.0 | C01. 프로토콜 코드 없음. 수집 SPI `"2"` 팩 하나를 격리 클래스 로더(부모 = SPI + JDK만)로 올림 |
| `drivers/{opcua,modbus,lora}` | 공식 수집 팩 2.0.1 | 각각 `build/driver/driver.tar.gz` (스키마 포함) |
| `driver-sdk/` | `example-driver`(`demo`), `driver-tck`, `driver-pack.gradle.kts`, `pack.sh` | 드라이버 제작 도구. 안내서 `docs/guides/driver-developer-guide.md` |
| `uplink` | `iiot/uplink-agent` | C03. 저널, Sparkplug, B02 |
| `cmd-agent` | `iiot/cmd-agent` 3.0.0 | C04. G4, 명령 링크 적재, 핸드셰이크(`cmdlink-host`), 이력 |
| `cmdlinks/{opcua,modbus,demo}` | 공식 명령 링크 팩 2.0.1 | 필드 I/O만 |
| `cmdlink-sdk/` | `cmdlink-host`(로더·`LinkHandshake`·`Readback`), `cmdlink-tck`(L1–L8, 핸드셰이크 5종, 가짜 PLC), 포장 도구 | 링크 제작 도구. 안내서 `docs/guides/cmdlink-developer-guide.md` |
| `health-agent` | `iiot/health-agent` | C05. `_sys/*`, 섀도, `edge-status.json` |
| `testkit` | `iiot/edge-testkit` | 사이트 스텁, 명령 서명기, 저널 검사기, 정책 검사, 가짜 PLC |
| `bundle/` | 공통 배포 번들 3.1.0 원본, `ci/build-bundle.sh` | §2.7 |
| `dev/` | `compose.dev.yaml`, `up.sh`, `smoke.sh`, 커넥터 예, `render/localbus/`(개발용 고정 계정·`acl.drivers`) | C15 없이 실행 (개발 프로파일 `conn-opcua`·`conn-modbus`·`conn-lora`·`conn-demo`, `dev-sim`·`dev-fakeplc`·`dev-stub`) |

| 서비스 | 프로파일 | 네트워크 | 자원 (운영 번들) | `oom_score_adj` | `read_only` |
|---|---|---|---|---|---|
| `localbus` | `core` | `edge-internal` | 0.5 / 256m | −300 | 예 |
| `uplink` | `core` | `edge-internal`, `edge-uplink` | 1.0 / 2g | −300 | **아니오** (2부 G6) |
| `health` | `core` | `edge-internal` | 0.5 / 512m | 0 | 예 |
| `cmd` | `cmd` | `edge-internal`, `edge-ot` | 1.0 / 1g | −500 | 예 |
| `collector-{이름}` | (템플릿) | `edge-internal`, `edge-ot-{이름}` | 팩 값 (≤ 1.0 / 1g) | 0 | 예 (R12) |

### 5.2 C01 수집 호스트와 드라이버 팩

- 기동 검사: `COLLECTOR_DRIVER_DIR`(`/opt/iiot/driver`)의 `driver.yaml`(apiVersion `iiot/v2`, 이름, spiVersion `"2"`, minHostVer ≤ 3.0.0, native, 자원) — 실패하면 기동하지 않는다 (C15 검사의 2차 방어). SPI 1 팩토리도 거부.
- 커넥터 파일 중 `connector == COLLECTOR_DRIVER`인 장치만, 장치마다 전용 스레드. 기동·재연결 때 `birth` → `conn(true)`, 주기마다 **변경된 태그만** `raw` 1건, 끊기면 `conn(false, reason)` 뒤 1–30초 지수 백오프. 종료 훅에서 모든 장치에 `conn(false, "collector stopped")`를 발행한다. `ts`는 엣지 수신 시각(LoRa는 LNS 수신 시각). 1.x 필드·알 수 없는 필드가 있는 커넥터 파일은 읽지 않는다.
- 호스트가 맡는 것: 로컬 버스 토픽·계약 JSON, 주기·백오프, 변경분 판정, 선언 타입 변환, 구독형 드라이버 값의 주기 묶음. 드라이버는 `poll()` 또는 `subscribe(sink)`로 프로토콜만 다룬다. 드라이버 예외(LinkageError 포함)는 그 장치만 재연결한다.
- 공식 팩: `opcua`(구독형, 1g, `addr` = NodeId, `params.security ∈ [none]`), `modbus`(폴링형, 512m, `addr` = 레지스터 번호 문자열, `params.words`, `endpoint tcp://host:port` 또는 `params.host`·`port`·`unitId`), `lora`(구독형, 512m, `addr` = JSON 필드 경로, `params.brokerUrl`·`topicFilter`·`devEui`·`expectedIntervalSec`·`missFactor`), `demo`(SDK 예제, `addr` = sine·counter·toggle).
- `/internal/stats` = `CollectorApi.Stats`(service, driver, driverVer, hostVer, devices[…], errCount).

### 5.3 C03 업링크

| 항목 | 구현 |
|---|---|
| ID | 인증서 SAN에서 `{G}`·`{E}` |
| 저널 | `seg-YYYYMMDDHH.db` + `cursor.db`. WAL, NORMAL, `commitMs`(기본 1초, `IIOT_JOURNAL_COMMIT_MS` → `uplink.journal.commit-ms`) 또는 500건마다 커밋. PUBACK이 기다리고 있으면 50건 또는 `commitMs / 10`(기본 100ms)마다. 행 id = `jid`(10,000 단위 예약, FULL). 행 상태 0–3 |
| 상태 | `LIVE`, `HOLD`(연결 끊김·STATE offline), `REPLAY`, `CONGESTED`(ack 방식에서 S1 이상 또는 윈도우 포화) |
| Sparkplug | NBIRTH(seq 0, bdSeq, Rebirth, `_sys/*` 정의) → DBIRTH(alias, engUnit, Quality) → DDATA(alias, 256KB 초과 분할) → DDEATH. NCMD Rebirth면 전부 재발행. Will = NDEATH(QoS 1), 재접속 1–60초 + 지터 ±20%. NBIRTH에 없는 `_sys/*`가 나오면 BIRTH 재발행 |
| ack / 커서 방식 | `data/ack`를 한 번이라도 받으면 ack 방식(meta에 저장). 아니면 커서 방식(되감기 `rewindSeconds`). ack 대상 송신 뒤 10분 무응답이면 커서 방식 |
| 재전송 | `ackTimeout = min(300초, max(30초, p95 × 3))`. ack 방식 재접속 때 미확인 전부 즉시 재전송 |
| 윈도우·샘플링 | 미확인 2,000건 또는 8MB, 백필 80%까지. S0 1/1 → S1 1/5(미확인 1,000 또는 p95 2초) → S2 1/10(1,500 또는 5초) → S3 1/60(포화 10초). 상향 즉시, 하향 30초마다 한 단계 |
| 백필 속도 | 허가 `maxKBps`(`allowed=false`면 멈춤), 없으면 유입률 × `replayFactor`(하한 1건/초) |
| `is_historical` | 백필은 늘 true, 실시간은 `현재 − 메트릭 시각 > 5초`면 true |
| 태그 그룹 | `UPLINK_SETTINGS_FILE`(`render/uplink.yaml`) 기동 때 한 번. `subscribeCmd=false`면 `cmd/req` 미구독 |
| 지표 | `_sys/*` B02 이름을 C03이 직접 채움, `/internal/stats`, Prometheus `iiot_uplink_*` |

### 5.4 C04 명령 에이전트 3.0.0과 명령 링크

- 시작 때 `CMD_LINKS`의 각 이름에 대해 `/opt/iiot/cmdlinks/{name}/lib/*.jar`를 전용 클래스 로더(부모 = 명령 링크 SPI + JDK)로 올리고 `ServiceLoader<CommandLinkFactory>`에서 같은 이름 하나를 찾는다. `cmdlink.yaml`을 다시 검사한다. 못 올리면 헬스 DOWN (C15가 그 링크만 롤백).
- 처리: `RECEIVED` → G4(1 서명·kid, 2 대상, 3 만료, 4 중복, 5 로컬 스위치, 6 화이트리스트, 7 사전조건) → 프로토콜 중립 핸드셰이크(`CMD_REQ=false` 정리 — 앞 요청의 `ACK`·`NAK`·`DONE`이 내려갈 때까지 기다리고, `ackTimeoutMs` 안에 안 내려가면 쓰지 않고 `E_PLC_TIMEOUT` → `CMD_SEQ`·`CODE`·`VALUE` 쓰기 → `CMD_REQ=true` → `ACK`/`NAK` 대기(`ackTimeoutMs`, 기본 2초) → `DONE` 대기(10초) → `CMD_RESULT` 읽기 → `CMD_REQ=false`) → `EXECUTED` 발행 → `readTag` 재읽기 → `VERIFIED`(재읽기와 `CMD_RESULT` 모두 허용오차 이내) 또는 `E_READBACK`.
- 장치마다 직렬 실행기(한 번에 한 명령), 기다리다 TTL이 지나면 `EXPIRED`. HB_EDGE는 명령 영역이 있는 장치마다 1초에 한 번 (C04가 멈추면 멈춘다).
- 사전조건 현재값: 로컬 버스 `raw` 최근값 → 없거나 수집 주기 × 2보다 오래됐거나 BAD·비수치면 링크 `readTag`로 PLC에서 읽음 (B16 D-9).
- 중복 기록: 검사 1–3을 통과한 `commandId`를 바로 이력에 남긴다 (5–7에서 거부된 것을 같은 ID로 다시 보내면 `E_DUP`). 이력 24시간 (`/var/lib/iiot/cmd`).
- 공식 링크: `opcua`(NodeId 계산), `modbus`(`command.base` = 레지스터 번호 문자열), `demo`. 모두 `cmdlink-tck` 핸드셰이크 5종(수락·거부·무응답·재읽기 불일치·SEQ 재전송) 통과.

### 5.5 C05 헬스·섀도

- `host-metrics.json` + 각 서비스 `/internal/stats` + `local/v1/conn`을 모아 60초마다 `local/v1/sys`. 수집기 주소는 커넥터 파일의 `connector`마다 `http://collector-{connector}:8080`.
- 수집 서비스의 `/internal/stats`가 3회 연속(15초) 응답하지 않으면 그 드라이버의 장치마다 `local/v1/conn/{deviceId}`에 `connected=false, reason="collector unreachable"`를 발행한다 (계정 `c05`의 `conn/+` 쓰기, §2.3).
- 섀도: `scanIntervalMs`(장치별)와 `logLevel`만 적용, 나머지는 `NOT_ALLOWED`. reported `{version, ts, applied, rejected, agentVersion}`.
- 5초마다 `edge-status.json`을 임시 파일 → rename으로 쓴다.

### 5.6 번들 CI (`bundle/ci/build-bundle.sh`)

| 단계 | 내용 |
|---|---|
| `build` | 이미지 5종 + 시험 키트, 수집 팩 4종(driver-tck PASS 확인), 명령 링크 팩 3종(cmdlink-tck) |
| `push` | `$REGISTRY/iiot/<name>:<version>`, 다이제스트를 `out/digests.env`에 |
| `drivers` / `cmdlinks` | 드라이버 서명 키로 `bundlectl push-driver`·`push-cmdlink --ring $RING`, `verify-*` |
| `assemble` | 다이제스트 고정 `bundle.yaml`·`compose.yaml`, `config/`(계정 파일 없음), `trust/` |
| `check` | `policy-check --final`, `bundlectl policy` |
| `publish` | `iiot/edge-bundle:v3.1.0`·`:ring-5`에 cosign 키로 서명 게시, `verify` |

### 5.7 수용 기준

확인 방법: **단위** = 모듈 단위 시험, **연기** = `dev/smoke.sh`(2026-11-30, B02·B16 이전 코드), **localbus** = localbus 이미지 실행 시험(2026-12-31), **통합** = `integration/check.sh`·엣지 쌍(2026-12-31).

| # | 시험 | 확인 | 근거 |
|---|---|---|---|
| S3-01 | Sparkplug TCK edge profile | 미확인 | TCK 미실행 |
| S3-02 | PLC 20대 × 태그 250, p95 500ms, 1시간 | 미확인 | 성능 시험 안 함 |
| S3-03 | 72시간 중단 | 미확인 | 40초로 경로만 |
| S3-04 | STATE offline → HOLD → REPLAY | 확인 | 연기 + 단위 |
| S3-05 | REPLAY 속도 ≤ 실시간 × 5, 실시간 지연 p95 1초 | 부분 | 속도는 단위, 지연 미측정 |
| S3-06 | 끊김 뒤 10초 재전송, 유실 0 | 확인 | 연기 + 저널 검사기 |
| S3-07 | seq 누락 → NCMD → BIRTH | 부분 | Rebirth 재발행만 |
| S3-08 | `uplink` 재기동 유실 0 | 확인 | 연기 |
| S3-09 | 저널 기록 중 전원 차단 | 미확인 | |
| S3-10 | 저널 가득 참 | 부분 | 단위 |
| S3-11 | PLC 끊김 → DDEATH → DBIRTH | 확인 | 연기 |
| S3-12 | 명령 수락 → VERIFIED | 확인 | 연기(B16 이전) + 통합(`opcua` 링크) |
| S3-13 | 명령 거부 10종, G4 실패분 PLC 쓰기 0 | 확인 | 연기(B16 이전) + 단위 `CommandAgentTest` |
| S3-14 / S3-15 | 만료·중복 / 로컬 스위치 | 확인 | 연기 + 단위 |
| S3-16 | 번들 정책 위반 0 | 확인 | 단위 + CI `check` |
| S3-17 | 시각 오차 → 지표 | 부분 | 단위 |
| S3-18 | LoRa 100개 | 부분 | 단위·TCK만 |
| F12–F20 (B02) | netem, 브리지 정지, `kill -9`, ack 차단, 50대 백필, 저널 100% | 부분 | 단위만 (`uplink` 48건: `JournalTest`, `AckFlowTest`, `FlowTest`, `UplinkEngineTest`). 실행 시험 미실행 |
| S3-31 | 기존 3종을 팩으로, IF-1 재통과 | 부분 | 단위·TCK(collector-host 11, opcua 1, modbus 3, lora 3, driver-tck 9). 개발 모드 연기 미실행 |
| S3-19 (재) | 드라이버 추가 → SIGHUP, 재시작 0 | 확인 | localbus + 통합(S6-07) |
| S3-23 / S3-37 | 다른 장치·`cmd/*` 발행 → ACL 거부, SPI에 쓰기 API 없음 | 확인 | localbus (허용 밖 줄 거부 로그, c03은 raw만 받음) + driver-tck T7 |
| S3-32 | 변환한 v2 설정으로 같은 raw·birth | 부분 | 단위 (`HostSpi2Test`, 팩 시험). 설비 대비 비교 미실행 |
| S3-33 / S3-34 | 스키마 위반 설정·SPI 1·스키마 없는 팩 | 확인 | 단위 (`Contract20FilesTest`, `DriverTckSchemaTest`) + P2 |
| S3-35 | 명령 링크 경로 명령 왕복 (opcua·modbus) | 부분 | `opcua`는 통합·엣지 쌍에서 VERIFIED, 비운전 상태 NAK 3 → `E_PLC_REJECT`. `modbus`는 `cmdlink-tck`만 |
| S3-36 | 수집 호스트·C04 코드에서 프로토콜 이름 0건 | 확인 | grep |
| S3-38 / S3-39 | 링크 팩 거부, 링크만 롤백 | 확인 | P2 |
| S3-40 | C04 강제 종료 → 3초 안 HB_EDGE 정지 | 미확인 | 구조상 C04만 HB_EDGE를 씀. 실측 없음 |
| S3-41 | 로컬 버스 엣지별 계정 (번들 3.1.0): ① 번들 tar에 `credentials/`가 없다 ② 두 엣지의 `c03` 비밀번호가 다르다 ③ 드라이버 컨테이너가 `c01` 또는 남의 `c01-{이름}`으로 접속하면 인증 실패 | 부분 | ① P3 단위(`TestkitTest.assembledBundleHasNoLocalBusCredentials`, `Contract20FilesTest`) + 번들 CI `assemble`·`check`가 credentials를 거부 ② P2 수용 시험: 계정 5개 값이 서로 다른 무작위(hex 48자), 보관 0600·렌더링 0644. 실제 엣지 둘의 값을 비교하지는 않음 ③ localbus 이미지 실행: 금지 이름 `c01` 파일 무시, 남의 계정으로 인증 실패. 번들 3.1.0을 엣지 쌍에 적용한 실기는 미실행 (아키텍처 §11.5) |

- 하지 않은 것: TPM·PKCS#11(C03은 PEM만, `/dev/tpmrm0` 주석), OPC UA 보안(None만), `vendor-*` 어댑터, B02 백필 묶음 전송(행 1개 = DDATA 1건), 섀도 `config.uplink`, 링 승격·자동 롤백, B16 이후 `dev/smoke.sh` 재실행, R9의 `uplink` 적용.
- C04 시험은 `CommandAgentTest`, `CommandLinkPathTest`, `CommandLinkLoaderTest`, 링크 팩 `OpcUaCommandLinkTest`·`ModbusCommandLinkTest`·`DemoCommandLinkTest`, `cmdlink-tck` `HandshakeScenariosTest`다.

---

## 6. P4 DMZ 사이트 스택 (스펙 04 v1.1 + v2.2 + B16)

### 6.1 구성

| 구성요소 | 이미지 | 포트 (호스트) |
|---|---|---|
| C06 사이트 브로커 | `emqx/emqx:5.8.3` | 8883 edge, 8885 ext. 8884 bridge(브리지·콘솔·예외 어댑터가 사이트 안에서 씀)와 18083 관리는 개발 설치(`--dev`)에서만 호스트에 게시 |
| C07 브리지 (`bridge`, 선택 `bridge-b`) | `iiot/bridge:dev` | 8081 관리 (게시 안 함) |
| C20 | `iiot/est-proxy:dev` | 8443 |
| C08 (프로파일 `ext`) | `iiot/ext-adapter:dev` | — |
| 콘솔 API / 화면 / DB | `iiot/site-console-api`, `iiot/site-console-ui`, `postgres:16-alpine` | 3001 (화면) |
| 레지스트리 미러 (운영은 그룹 Harbor의 복제본) | `registry:2` | 5000 |
| 스텁 Kafka·엣지 스텁 (프로파일 `stubs`) | `apache/kafka:3.9.0`, `iiot/edge-stub:dev` | — |

### 6.2 설치 `install/iiot-site`

- `site.yaml`이 설치의 유일한 입력이자 브로커 설정의 원본이다 (`render.py` → `emqx.conf`, `acl.conf`, `.env`). 명령: `install -f site.yaml [--dev] [--stubs] [--no-build]`, `render -f site.yaml [--dev]`(설정만 `.render/`에 만든다), `status`(컨테이너 상태), `logs [서비스]`(최근 200줄), `down [-v]`, `compose …`, `edge …`, `cmdlink …`.
- **운영 설치 거부 규칙** (`--dev` 없는 `install`·`render`, 아키텍처 §11.7): ① 비밀값 `EMQX_DASHBOARD_PASSWORD`·`EMQX_API_SECRET`·`CONSOLE_DB_PASSWORD`·`CONSOLE_INTERNAL_TOKEN`·`BRIDGE_ADMIN_TOKEN`을 `site.yaml`의 `secretsFile`(권한 0600, `KEY=VALUE`, 상대 경로는 `site.yaml` 기준) 또는 같은 이름의 환경변수로 받는다 (파일이 먼저). 없거나 개발 기본값과 같거나 8–128자 ASCII(공백·따옴표·역슬래시 없음)가 아니면 거부 ② 콘솔 사용자 `CONSOLE_USERS`는 `secretsFile`로만(환경변수 불가) `이름:{bcrypt}해시:역할[,…]`. 평문, 개발 계정(`admin:admin` 등), 모르는 역할, admin 없음은 거부 ③ `ra.mode: dev`와 `--stubs` 거부 ④ `ca.key`를 마운트하지 않고 18083·8884를 호스트에 게시하지 않는다 (둘 다 `compose/compose.dev.yaml`에 있고 `--dev`에서만 덧붙임). 거부 사유를 항목별로 stderr에 쓰고 종료 코드 2, `.render/`를 만들거나 고치지 않는다. 통과하면 `.render/.env`를 0600으로 쓴다. 콘솔도 `IIOT_INSTALL_PROFILE=dev`가 아니면 평문·개발 비밀번호 사용자로 기동하지 않는다. 규칙 시험 16건 (실제 운영 설치 기동은 미실행).
- 환경변수: `IIOT_PKI_DIR`, `IIOT_REPO_ROOT`, `IIOT_DOCKER_LOCK`, `HOST_PORT_EDGE`·`EXT`·`EST`·`REGISTRY`·`CONSOLE`(+ `--dev`에서 `HOST_PORT_BRIDGE`·`DASHBOARD`), `IIOT_SITE_SUBNET`, `IIOT_SITE_RENDER_DIR`, 시험용 `CONSOLE_DRIFT_INTERVAL_MS`·`BRIDGE_TRACE_TTL_MS`.
- `bridge.instances: 2` → `BRIDGE_HA_MODE=kafka` + 프로파일 `bridge-ha`(`bridge-b`). `edgeEndpoints.{registry, ra, hosts}` → 엣지가 등록 코드로 받는 등록 정보의 값.
- 마법사 6단계: 사전 점검 → 브로커 적용 → Kafka 연결(접속 패키지) → PKI 연결 → Harbor 미러 → 사후 점검(콘솔 안 스텁 엣지 `CHECK-EDGE-999`로 등록부터 Kafka ack까지).

### 6.3 C07 브리지 (`com.myiot.site.bridge`)

- 8884에 `bridge-{site}`로 접속, Will(offline) → 구독 → STATE online(retain). 라우팅·헤더는 §2.5. NDATA는 NBIRTH alias 표로 `_sys/*` 이름을 되찾아 health JSON.
- Kafka 장애: produce가 `kafkaOfflineAfterMs`(5000) 넘게 성공하지 못하면 STATE offline, 10초 연속 성공하면 online. 실패 레코드는 순서를 지켜 재전송.
- seq 누락 → NCMD Rebirth (엣지별 60초 1회). 하향 대상: 헤더 → JWS `target` → key, 다른 사이트는 버리고 이벤트.
- B02: `jid`·`tier` → Kafka 헤더, `DataAckAggregator`(1초 또는 1,000건, 분할 조각 모두 확인 뒤), `BackfillGovernor`(동시 10대, 256KB/s ~ 1MB/s, 실시간 지연 p95 1초 이상이면 신규 허가 중단), BIRTH 없는 `jid` DDATA는 보내지도 ack하지도 않고 5초 뒤 Rebirth 요청. `jid` 없는 DDATA는 예전처럼.
- B03 (`bridge.ha.mode`): `single`(기본) | `kafka`(`KafkaGroupLeaderElector`, 아키텍처 §7.4) | `k8s`(기동 거부, Lease 구현 없음). 액티브만 MQTT·STATE·하향 그룹. 스탠바이는 `BirthCacheWarmer`.
- 관리 API (`X-Admin-Token`): `GET /admin/status`(`role`, `ha`, `dataAck`, `backfill`), `/admin/edges[/{edge}]`, `POST /admin/edges/{edge}/rebirth[?force=true]`, `POST /admin/failover`(kafka 액티브 202, 그 밖 409), `POST /admin/state/republish`, `GET /admin/events`, `POST·DELETE·GET /admin/edges/{edge}/trace`.
- 지표: `iiot_bridge_mqtt_received_total`, `iiot_bridge_kafka_produced_total`, `iiot_bridge_produce_latency_seconds`, `iiot_bridge_seq_gap_total`, `iiot_bridge_state_online`, `iiot_bridge_data_ack_sent_total`, `iiot_bridge_backfill_granted_edges`, `iiot_bridge_ddata_without_birth_total`, `iiot_bridge_leader`.

### 6.4 C20 (`com.myiot.site.est`)

- 검사 (`simpleenroll`): 토큰(401) → CN = 토큰 엣지(403) → 기존 유효 인증서(409) → 발급. (`simplereenroll`): 제시한 인증서 폐기 여부(403) → **엣지 접속 금지 `edge_ban` 여부(403, `cert_event`에 `BANNED`)** → 갱신 횟수(429, 구르는 1시간 3회, `cert_event`의 reenroll OK로 셈) → 발급. CSR에 OU·SAN이 있으면 등록값과 같아야 함. ECDSA P-256만(아니면 400). PKI 불가 503.
- 토큰 사용 기록: `token_id`, `key_fp`(CSR 공개키 SHA-256), `remote_addr`. 등록·토큰·기록은 콘솔 DB를 직접 읽고 쓴다 (`Registry` 인터페이스).
- `ra.mode: dev` → 개발 CA 서명(365일, `EST_VALIDITY_OVERRIDE`로 단축 가능). `ra.mode: pki` → 가정한 REST 계약 `POST {pkiUrl}/certificates` (미검증).

### 6.5 C08 (`com.myiot.site.extadapter`)

- `ext/v1/#` 영속 구독 → 소스마다 가상 엣지 `EXT-{이름}-01`로 Sparkplug 재발행 (가상 엣지마다 연결, NDEATH Will). 매핑은 콘솔 `GET /api/internal/ext-sources`(15초). 디스크 버퍼는 JSON lines(24시간·용량 한도, fsync 없음).

### 6.6 사이트 콘솔 (`com.myiot.site.console`)

| 묶음 | 기능 |
|---|---|
| 인증·감사 | 설정 파일 사용자·세션 로그인, 역할 3종. `/api/**`의 GET·HEAD·OPTIONS가 아닌 요청을 감사한다 (역할 부족으로 거부된 것도 FAIL로). 로그인·로그아웃은 `LOGIN`·`LOGOUT`으로, CSV 올리기(`config/import-csv`)도 기록한다. 예외: 상태를 바꾸지 않는 `…/config/validate`, 서비스 간 `/api/internal/**` |
| 간이 레지스트리 | 엣지 등록(`^[A-Z0-9]+(-[A-Z0-9]+)*-EDGE-[0-9]{3}$`, 이미 있는 ID면 409), 토큰(1회용·24시간, 해시만), 엣지 설정 편집·검증·게시(`iiot/edge-config/{소문자}:current` + 서명), CSV 올리기(v2 열), JSON 내보내기 |
| 등록·폐기 (v2.2) | `POST /api/edges/{edge}/code`(등록 코드, `Cache-Control: no-store`), `POST …/reissue`(폐기 → 브로커 반영 → 새 등록 코드. 본문 = `/code` 응답 + `revoked`, `X-Revoked-Serials`). `POST …/pack`(꾸러미)과 `POST …/tokens`(토큰 수동 발급)는 2027-01-02에 없앰 — 토큰 이력·무효화(`GET /api/tokens`, `DELETE …/tokens/{id}`)는 남음. `POST …/revoke`, `DELETE /api/edges/{edge}`(admin, 인증서 폐기 후 삭제), `enrollState`(`NONE`·`PENDING`·`EXPIRING`·`USED`·`EXPIRED`·`REVOKED`) |
| 폐기 반영 (개발 대체) | EMQX `DELETE /clients/edge-{E}` + `POST /banned`(clientid·username) + DB `edge_ban`. 3초 주기 점검(sweep)은 금지 뒤에 **토큰 등록(`action = 'enroll'`)으로 발급된** 유효 인증서가 있을 때만 해제한다. 갱신(`reenroll`) 발급은 해제 조건이 아니고, 금지 중에는 C20이 갱신을 403으로 거부한다. 인증서 한 장 폐기(D7, `POST /api/certs/{serial}/revoke`)도 그 엣지에 금지를 건다 (아키텍처 §11.6) |
| 예외 소스 (ext) | 계정 등록·비밀번호 변경(길이 검사를 DB 갱신보다 먼저)·중지·다시 사용. 중지는 계정을 지우지 않고 EMQX `banned`(username)로 막은 뒤 붙어 있는 세션을 끊고 가상 엣지 규칙을 뺀다. 다시 사용하면 금지를 푼다. 삭제도 세션을 끊고 금지 항목을 지운다 |
| 구성요소 버전 (D1·D2) | 빌드 정보에서 읽는다 (P4 2.0.0. 빌드 정보가 없는 옛 이미지는 `-`) |
| 팩 카탈로그 D11 | `GET /api/drivers[/{name}]`, `GET /api/cmdlinks[/{name}]` — 미러를 OCI API로 읽어 종류·서명(`driver-sign-*.pub`)·스키마·쓰는 엣지 수. 캐시 30초 |
| 설정 검증 (B16) | `EdgeConfigValidator.check(yaml, edge, catalog)` + groupId = 사이트. `Validation{valid, errors, needsMigration, issues[scope, path, message]}`. `publish`는 미러를 반드시 다시 읽음 |
| 변환 (B16) | `POST /api/edges/{edge}/config/migrate[?apply=true]` → `{changed, yaml, problems, validation, applied}` |
| 브로커 운영 (v1.1) | 설정 어긋남 검사(5분)·되돌리기, 한도 변경(`site.yaml` 줄 편집), retained 조회·삭제(허용 범위), 세션 큐 비우기, 흐름 추적, 라이선스·접속 수 경보 |
| 화면 D1–D11 | 설치 점검, 엣지, 브로커, 브리지, 인증서, 배포, 미러, 예외 소스, 경보·감사, 팩 카탈로그 |

- `iiot-site edge login [--user U] [--password-stdin]|logout|whoami|add|config put|config get [-o]|config migrate [--apply] [-f] [-o]|validate [-f]|publish|code|list|show|revoke [--reason]|reissue|remove [--yes]`, `iiot-site cmdlink list|show [--json] [--refresh]`, `edge driver list|show` — 콘솔 REST를 감싼 Python(표준 라이브러리) CLI. 콘솔 주소 `IIOT_SITE_CONSOLE`(기본 `http://localhost:3001`), 계정 `IIOT_SITE_USER`·`IIOT_SITE_PASSWORD` 또는 `~/.config/iiot-site/cli.conf`(600), 쿠키 `~/.config/iiot-site/session.cookies`(600). 종료 코드 0 성공 / 1 콘솔 오류(검증 실패 포함) / 2 사용법 / 3 인증·권한.

### 6.7 엣지 스텁 (`testkit/edge-stub`)

- Sparkplug 엣지 N대 × 장치 M × 태그 T × 주기, STATE 대기, 재접속 재전송, `STUB_JID=true`면 `jid`·`tier`와 `data/ack` 구독. 인증서 모드 `ca`·`dir`·`est`. 제어 API: `/stub/status|start|stop|load|storm`, `/stub/edges/{E}/seq-gap`, `/probe?kind=cross-edge|dcmd|foreign-group`.

### 6.8 수용 기준

| 묶음 | 결과 |
|---|---|
| 단독 스모크 `testkit/smoke/smoke.sh` | **PASS 120 / FAIL 0** (2026-12-01, v1.1. v2.2·B16 뒤 전체 재실행 기록 없음) |
| HA 스모크 `testkit/smoke/ha-smoke.sh` | **PASS 19 / FAIL 0** (2026-12-31, 151초) |
| 격리 e2e `testkit/edge-v22/e2e.sh` | **PASS 52 / FAIL 0** (2026-12-31, 점검 반영 후 — 금지 중 갱신 403·`BANNED`, 재발급 뒤 해제, 409, 감사 기록 포함) |
| 단위 | bridge·est-proxy·ext-adapter·console:api 43·est-proxy 13·bridge 64·ext-adapter 20·edge-stub 18건, 설치 도구(`render.py`) 규칙 시험 16건 통과 (2026-12-31 점검 뒤) |

| # | 시험 | 확인 | 근거 |
|---|---|---|---|
| S4-01 | Compose 설치 후 마법사 | 확인 | 44초, 실패 0 |
| S4-02 | TCK host profile, 라우팅·헤더 | 부분 | 라우팅·헤더만 |
| S4-03 / S4-04 | 다른 엣지 토픽 / DCMD 발행 | 확인 | 거부·경보 |
| S4-05 | 브리지 액티브 강제 종료 | 확인 (Compose) | 14.4초 전환, failover 7.7초. K8s Lease 없음 |
| S4-06 | Kafka 차단 | 확인 | 5.9초 offline, 재개 10.6초 |
| S4-07 / S4-08 | seq 누락 / BIRTH 수신 | 확인 | |
| S4-09 / S4-10 | 50대 × 5,000태그 / 50대 폭주 | 미확인 | 도구만 |
| S4-11 / S4-12 | 등록 정상·만료·불일치 / 폐기 인증서 갱신 | 확인 | 200·401·403·409 / 403 |
| S4-13 | 등록 → 토큰 → 게시 → C15 등록 | 확인 | v2.2부터 엣지 쌍에서 실제 C15와 연결 |
| S4-14 / S4-15 | ext 리스너 / 예외 어댑터 | 확인 | |
| S4-16 | 콘솔 역할 | 확인 | |
| S4-17–S4-22 | 어긋남, ACL 직접 추가, 한도 변경, retained, 세션 큐, 흐름 추적 | 확인 | 주기 단축 |
| S4-23 | 라이선스·접속 수 경보 | 부분 | 대체값 |
| S4-24 | `iiot-site edge`만으로 신규 등록 | 확인 | e2e |
| S4-25 | `drivers`에 없는 connector·미러에 없는 팩·번들 키 팩 | 확인 | e2e + 단위 |
| S4-26 | 스키마 위반 설정 게시 | 확인 | e2e + 통합(장치·경로별 4건) |
| S4-27 | "2.0으로 변환" | 확인 | e2e + 통합 |
| (B14 (6)·(9)) | 갱신 제한·토큰 기록·폐기 반영 | 확인 | e2e |

- 하지 않은 것: Helm, K8s Lease, TCK, 성능(S4-09·10, B02 F12–F18), 콘솔의 이중 브리지 대응(`bridge:8081` 하나만), NTP·로그 수집기, PKI 실연동·폐기 전달, CRL·OCSP, `--qr`, OIDC 장치 코드 흐름, 등록 정보 `hosts` 화면 편집, D11 거부 목록 표시, 갱신 제한 다중 인스턴스 경합, 화면 브라우저 조작.

---

## 7. P5 Kafka 영역 (스펙 05 v1.1 + v2.2)

### 7.1 구성

| 구성 | 내용 |
|---|---|
| Kafka | `apache/kafka:3.9.0` KRaft. 단일 노드(RF 1, 기본) 또는 겸용 3노드(RF 3, minISR 2). 리스너 CLIENT 9093·INTERNAL 9092·CONTROLLER 9094 모두 mTLS. StandardAuthorizer, 기본 거부, 자동 생성 끔 |
| 카탈로그 | `catalog/topics.yaml`(공용 8 + 사이트별 8), `acls.yaml`(운영), `acls.dev.yaml`(개발 덧씌움: `dev-test`, stub용 `c09-ingest` 확장. `kafka-area.yaml`의 `devOverlay: true`일 때만 합친다 — 키가 없으면 false이고, 저장소의 개발용 `kafka-area.yaml`·`kafka-area.3node.yaml`은 true로 적어 두었다. 운영은 false), `sites.yaml`(콘솔이 관리, git 제외) |
| 설치 도구 | `install/iiot-kafka install -f kafka-area.yaml [--apply] [--no-build]`, `render -f kafka-area.yaml`(`compose/.env`만), `apply`(카탈로그 적용 = `/api/install/apply`), `onboard {site} -o 파일`, `check`, `status`, `logs [서비스]`, `down [-v]`, `help`, `testkit …`(`raw-gen`, `cmd-pub`, `catalog-check`, `jid-check`). 환경변수 `CONSOLE_URL`, `CONSOLE_USER`·`CONSOLE_PASSWORD`, `IIOT_CATALOG_DIR_HOST`, `IIOT_KAFKA_SUBNET` |
| 콘솔 | Spring Boot + PostgreSQL 16, Vue 3. K1–K10. 계정 분리: 평소 `kafka-console`(읽기 전용), 유지보수 `kafka-console-maint`, 관리자 인증서는 동작 중에만 (`ADMIN_CREDENTIAL_USE` 기록) |

| 주체 | 쓰기 | 읽기 | 그룹 |
|---|---|---|---|
| `bridge-{site}` | raw·birth(사이트), lifecycle, health, cmd.result, shadow.reported, `iiot.bridge.leader.{site}` | cmd.request·shadow.desired(사이트), leader, birth(사이트, assign) | `bridge-{site}`, `bridge-{site}-leader` |
| `c09-ingest` | `iiot.std.*`, `iiot.unmapped.*`, `iiot.dlq.*` | `iiot.raw.*`, `iiot.device.birth.*`, `iiot.registry.change`, `iiot.unmapped.*` | `c09-*` |
| `c10-command` | `iiot.cmd.request.*`(이 주체만), `iiot.cmd.audit` | `iiot.cmd.result`, `iiot.device.state` | `c10-*` |
| `c11-registry` | `iiot.device.shadow.desired.*` | `iiot.device.shadow.reported` | `c11-*` |
| `c12-state` | `iiot.device.state` | lifecycle, health, state | `c12-*` |
| `c13-registry` | `iiot.registry.change` | — | — |
| `c14-sink` | — | `iiot.std.*` | `c14-*` |
| `kafka-console` | — | `iiot.*` (+ describe, cluster DESCRIBE_CONFIGS) | — (assign) |
| `kafka-console-maint` | `iiot.device.birth.*`(빈 값) | — | 삭제 `iiot.dlq.*`, `iiot.unmapped.*` |

### 7.2 콘솔 화면

| # | 화면 | 최소 역할 |
|---|---|---|
| K1 | 설치 점검(마법사), 버전·인증서 만료, 클러스터 기준 되돌리기 | admin |
| K2 | 대시보드 | viewer |
| K3 | 토픽 카탈로그, 크기·7일 추세, 카탈로그 밖 토픽 삭제(승인) | admin |
| K4 | 사이트 온보딩·접속 패키지·중지·재개·폐기 | operator (폐기 admin) |
| K5 | 계정·ACL | admin |
| K6 | 컨슈머 그룹·랙, 오프셋 재설정 | viewer (재설정 admin) |
| K7 | 레코드 뷰어(alias → 이름, `jid`·`tier`·Protobuf std 표시), 키 흐름 추적 | operator |
| K8 | DLQ·미매핑(미매핑은 C09의 `unmappedMetrics` 헤더로 메트릭별 집계 — 한 레코드에 메트릭이 여럿이라 합이 레코드 수를 넘을 수 있다), 레코드 삭제, 폐기 엣지 키 정리 | operator (삭제·키 정리 admin) |
| K9 | 스키마 — "StdRecord (JSON)"·"StdRecord (Protobuf)" 포함, 시험 벡터는 숨김 (Apicurio 선택, 미실행) | viewer |
| K10 | 경보·감사 | viewer (확인 operator) |

### 7.3 시험 키트

- `testkit raw-gen`(브리지 흉내, `--jid`), `testkit cmd-pub --dev`(명령 시험 발행, `dev-test`), `check`·`testkit catalog-check --offline --production`(차이 0 / 1 / 오류 2), `testkit jid-check --site --edge --jids -`(엣지 `journal-inspect` jid 목록과 Kafka `jid` 헤더 대조, 빠진 jid 있으면 1).

### 7.4 수용 기준

- 단위 54건(catalog-core 22, console:api 24, testkit 8) 통과 (2026-12-31 점검 뒤). 연기 `install/test/smoke-test.sh` 173개 확인은 v1.1 기준이고 v2.2 변경 뒤 다시 돌리지 않았다 (기대값만 고침). 3노드 `failover-test.sh`는 v1.0 항목. 화면은 헤드리스 Chromium으로 K1–K10을 열어 봄 (운영 조작 버튼은 누르지 않음).

| # | 시험 | 확인 |
|---|---|---|
| S5-01 | 설치 후 마법사 → 카탈로그 적용, 차이 0 | 확인 (v1.1) |
| S5-02 | 사이트 온보딩 | 확인 (v1.1: 토픽 7·ACL 10. v2.2 리더 토픽 포함 8개는 통합 `up.sh`로만) |
| S5-03 | 접속 패키지로 P4 브리지 "수신 중" | 확인 (통합 `check.sh`) |
| S5-04 | 다른 사이트 토픽 쓰기 거부 | 확인 |
| S5-05 | 카탈로그 밖 토픽 → 차이·경보 | 확인 |
| S5-06 | 브로커 1대 중단 | 부분 (복제 부족 경보 5분 지속 미대기) |
| S5-07 | 12.5MB/초 1시간 | 미확인 |
| S5-08 / S5-09 | 뷰어 alias·지연 / 범위 초과 거부 | 확인 |
| S5-10 | compact 최신 1건 | 부분 |
| S5-11 / S5-12 | viewer 변경 불가 / 운영 카탈로그 규칙 | 확인 |
| S5-13 / S5-15–S5-18 / S5-20–S5-22 | 어긋남·ACL 회수·오프셋 재설정 거부·실행·레코드 삭제·흐름 추적·사이트 폐기·인증서·관리자 사용 경보 | 확인 |
| S5-14 / S5-19 | 정적 설정 어긋남 / 폐기 엣지 키 정리 | 부분 |

- 하지 않은 것: Strimzi·Helm, 컨트롤러·브로커 분리, MirrorMaker 2, Kafka Connect, JMX exporter·Prometheus, Keycloak, 외부 경보 통지, S5-07 부하.

---

## 8. 허브 서비스 (B09, `l4-it/hub-services`)와 허브 stub

### 8.1 구성

| 모듈 | 입력 | 출력 | 저장 | 포트 |
|---|---|---|---|---|
| `hub-common` | — | — | — | Kafka mTLS, `StdCodec`(Protobuf·JSON), `RegistryChange`, 개발용 인증 필터 |
| `c13-registry` | REST | `iiot.registry.change` | PostgreSQL 스키마 `c13` (Flyway) | 3004 |
| `c09-ingest` | `iiot.raw.*`, `iiot.device.birth.*`, `iiot.registry.change`, (재처리) `iiot.unmapped.*` | `iiot.std.{site}`, `iiot.unmapped.{site}`, `iiot.dlq.{site}` | 메모리 | 3005 |
| `c11-registry` | REST, `iiot.device.shadow.reported` | `iiot.device.shadow.desired.{site}` | PostgreSQL `c11` | 3006 |
| `c12-state` | lifecycle, health, (복원) state | `iiot.device.state` | compact 토픽 | 3007 |
| `c14-sink` | `iiot.std.*` | `c14.std_value` | PostgreSQL `c14` (TimescaleDB 선택) | 3008 |

- Compose 프로젝트 `iiot-hub` (`deploy/compose.yaml`, 네트워크 `IT_NETWORK`). JVM 힙 192MB·컨테이너 320MB. 인증(개발): 조회 개방(`HUB_OPEN_READ=true`) 또는 viewer, 변경은 HTTP Basic operator 이상.

### 8.2 처리 규칙

| 서비스 | 규칙 |
|---|---|
| C09 | birth 토픽을 매번 처음부터 읽어 alias 표(최대 30초 대기 뒤 raw 처리 시작). 계약 위반만 DLQ(`E_HEADER`, `E_MSG_TYPE`, `E_CONTRACT_VER`, `E_DECODE`, `E_METRIC_NAME`, `E_NO_TIMESTAMP`, `E_VALUE`, `E_QUALITY`, `E_TYPE`). 바인딩은 메트릭 ts 시점(`valid_from ≤ ts < valid_to`, C13 `/api/bindings/export` 캐시). 미매핑은 `iiot.unmapped`(`NO_BINDING`·`NO_BIRTH`). `iiot.registry.change`의 `metric_binding` UPSERT면 그 원천의 `NO_BINDING`만 재처리(`reprocessed=true`), 늦게 온 DBIRTH면 이 인스턴스가 표시해 둔 그 장치의 `NO_BIRTH` 미매핑을 재처리(표시는 메모리에만, 장치 10,000개·1시간 한도), 수동은 `POST /api/reprocess`. 계약 위반은 **레코드당 DLQ 1건**(헤더 `sourceMetric` = 위반 메트릭 쉼표 목록, `dlqMetricCount`, `dlqReason` = 첫 위반). 헤더 `contractVer`가 없는 레코드는 통과시킨다 (1.x 브리지가 없으므로). birth 토픽과 `iiot.registry.change`는 컨슈머 그룹 없이 전 파티션을 assign해 읽는다 (birth는 처음부터, registry는 끝에서 — 기동과 재접속 때 C13 REST로 전체 적재) — 그룹 `c09-ingest-birth`·`c09-ingest-registry-*`는 더 없다. 다중 인스턴스에서도 alias 표가 온전하고 고아 그룹이 남지 않는다. 값 없는 DBIRTH 메트릭은 std·unmapped 레코드를 만들지 않는다. 지표 `iiot_c09_dlq_metrics_total`, `/api/overview`에 `noBirthDevices`·`noBirthReprocessRuns`. 현재값 캐시는 `is_historical` 제외. 배치 출력 확인 뒤 커밋 |
| C13 | `asset_node`(5단, `AST-6자리`), `std_metric`, `metric_binding`(유효기간, 겹침 거부, `POST /api/bindings/{id}/close`), `uns_policy`, `aas_binding`, `change_log`(아웃박스 → `iiot.registry.change` key `테이블:PK`). 바인딩 0건이면 `C13_SEED_FILE`(stub `bindings.yaml`). `C13_READ_ONLY=true`면 변경 403 |
| C11 | `edge`·`enroll_token`·`cert`·`cert_event`(콘솔과 같은 열), C20 `Registry` 모양 REST, 섀도 desired(`scanIntervalMs`·`logLevel`만, version 증가, 아웃박스), reported 저장·`inSync` |
| C12 | OFFLINE = NDEATH(현재 bdSeq) 또는 180초 무수신, DEGRADED = `plc_conn` false·`unhealthy_cnt` > 0·`CONGESTED`·`buffer_full_warn`·`uplink_mode` ≠ S0·`cert_days_left` < 7, MAINTENANCE = `PUT /api/state/{site}/{edge}/maintenance`. 재기동 시 compact 토픽으로 복원. 레코드 key는 `{site}/{E}` 또는 `{site}/{E}/{D}`. 상태 변경은 발행 ack가 확인된 뒤에 확정한다 (발행 실패 시 다음 주기에 다시 낸다, 지표 `iiot_c12_publish_errors_total`). 헬스가 다시 오면 엣지 사유(DEGRADED 등)와 무관하게 장치의 `HEALTH_TIMEOUT`을 푼다 |
| C14 | `ON CONFLICT DO UPDATE` upsert, 키 `asset_id + metric_id + ts_ms`, 배치 안 중복 합침, `TimeSeriesSink` 인터페이스. `GET /api/series`, `/api/overview` |

REST (모두 `/api` 아래. 조회는 `HUB_OPEN_READ=true`면 열림, 변경은 HTTP Basic operator 이상)

| 서비스 | 조회 | 변경 |
|---|---|---|
| C13 :3004 | `/assets[/{id}]`, `/metrics`, `/bindings[/{id}]`, `/bindings/export`, `/uns-policies`, `/aas-bindings`, **`/changes?after=`**(아웃박스 변경 목록) | `POST·PUT·DELETE /assets`, `/metrics`, `/bindings`, `POST /bindings/{id}/close`, `PUT·DELETE /uns-policies/{metricId}`, `/aas-bindings/{assetId}/{metricId}` |
| C09 :3005 | `/overview`, **`/latest`**(현재값 캐시) | `POST /reprocess`, **`POST /bindings/reload`**(C13에서 바인딩 캐시 다시 읽기) |
| C11 :3006 | `/edges[/{edge}]`, `/edges/{edge}/shadow`, **`/shadows`**, **`/audit?limit=`**, C20용 `/registry/…`(edges, tokens, certs) | `POST·PUT /edges`, `POST /edges/{edge}/tokens`, `PUT /edges/{edge}/shadow/desired`, `POST /certs/{serial}/revoke`, `/registry/…`(tokens claim·release, certs, events) |
| C12 :3007 | `/state` | `PUT /state/{site}/{edge}/maintenance` |
| C14 :3008 | `/overview`, `/series` | — |

- 단독 실행: `deploy/compose.yaml`의 외부 네트워크 기본값은 `IT_NETWORK=iiot-it`다 (Kafka 영역이 만드는 망 이름과 같다). stub `deploy/`도 같다.

### 8.3 허브 stub (`l4-it/hub-stubs`, 3003)

- C16(UNS)·C18(AAS) 자리. `STUB_HUB_SERVICES=true`면 stub의 C09·C14를 끄고 `STUB_C13_URL`에서 UNS 경로·AAS 참조를 30초마다 읽는다. `iiot.std`는 `contentType`으로 Protobuf·JSON을 가린다. `is_historical`은 현재값을 갱신하지 않는다 (첫 값이어도 넣지 않는다). API: `/api/overview`, `/api/std/latest`, `/api/uns`, `/api/aas/shells[/{id}/submodels/OperationalData]`.

### 8.4 수용 기준 (B09)

- 단위 43건(hub-common 5, c09 15, c11 4, c12 9, c13 6, c14 4) 통과 (2026-12-31 점검 뒤), hub-stub 3건. DB·REST 스모크 `deploy/smoke-db.sh` **PASS 30 / FAIL 0** (PostgreSQL 16 + 컨테이너 5개, Kafka 없이). Testcontainers는 쓰지 않는다 (C14 upsert는 H2로 단위 시험).

| 기준 | 확인 | 근거 |
|---|---|---|
| 파일럿 사이트 표준 데이터가 시계열 DB에 적재 | 부분 | 코덱·upsert 단위. Kafka 위 전 구간 실행 미측정 |
| `iiot.raw` → `iiot.std` p95 500ms | 미확인 | 지표만 (`iiot_c09_raw_to_std_latency_seconds`) |
| 바인딩 등록 후 unmapped 자동 재처리 | 부분 | 단위 |
| 같은 구간 재적재 시 중복 행 0 | 부분 | 단위(H2) + DB 스모크(행 100) |
| alias 복원, ts 시점 바인딩, unmapped·DLQ 분기, `is_historical` 제외 | 부분 | 단위 |
| C12 OFFLINE 180초, MAINTENANCE / C11 섀도 / C13 유효기간·변경 이벤트 | 부분 | 단위·DB 스모크 |

- 통합 기동은 허브 서비스를 기본으로 띄우고(`IIOT_HUB_SERVICES=1`), `check.sh`의 UNS·AAS 항목은 `iiot.std`를 거친다. 그러나 위 기준의 측정(적재 건수, p95, 재처리)을 Kafka 위에서 한 기록은 없다.
- 하지 않은 것: 그룹 원본 → 사업부 복제(C13), MirrorMaker 2, C20의 C11 이관, 화면, 다중 인스턴스 재처리 중복 제거.

---

## 9. 통합 실행 (`integration/`)

### 9.1 `up.sh` 6단계

| 단계 | 내용 |
|---|---|
| 1 | 개발 PKI |
| 2 | Kafka 영역 설치 → 카탈로그 적용 → 사이트 `HHI-D01-P03` 온보딩 → 접속 패키지 `.run/bridge-conn.json` |
| 3 | DMZ 사이트 스택 (`.run/site.yaml`, `bridge.instances` = `IIOT_BRIDGE_INSTANCES`(기본 1)). 브리지(`bridge`, `bridge-b`)만 IT망 `iiot-it`에 연결 |
| 4 | 시뮬레이터 + 엣지 런타임 개발 모드(C15 없이, `edge.env`: 계약 2.0, 프로파일 `core,cmd,conn-opcua,dev-sim`, `DEV_CMD_LINKS=opcua`). 브로커를 `iiot-edge_edge-uplink`에 `mqtt.p03.local`로 연결. 로컬 스위치 `enabled` |
| 5 | 허브: `IIOT_HUB_SERVICES=1`(기본)이면 허브 서비스 + stub(`STUB_HUB_SERVICES=true`), 0이면 stub만 |
| 6 | 사이트 콘솔에 `WELD-EDGE-012` 등록 |

- 옵션: `--no-build`, 환경변수 `IIOT_BRIDGE_INSTANCES=2`(브리지 이중화. `up.sh`를 다시 돌릴 때마다 `.run/site.yaml`의 `bridge.instances`만 이 값으로 맞추고 — 주지 않으면 1로 되돌린다 — 콘솔이 바꾼 한도 값은 보존한다), `IIOT_HUB_SERVICES=0`. 콘솔 대기는 `console-api`의 `/actuator/health`로 판정한다.
- `down.sh [-v]`: 허브 stub·허브 서비스·엣지·사이트·Kafka 순서로 내림. 엣지 쌍은 따로 (`edges.sh down`).
- `check.sh [--cmd]`: ① 시뮬레이터, ② 엣지 온라인·브리지 STATE, ③ Kafka 사이트 "수신 중"·카탈로그 차이 0, ④ std·UNS·AAS, ⑤ `--cmd`: `cmd-pub --dev` → `iiot.cmd.result`에서 `VERIFIED`.
- `up-agent.sh`: 직접 실행 런타임을 내리고 `iiot-edge-host` 1대(DinD)에서 C15 `enroll`로 같은 런타임을 올리는 v1 방식 (엣지 쌍 이전의 단일 경로, 유지).

### 9.2 `edges.sh` (DinD 엣지 쌍, B15)

| 명령 | 동작 |
|---|---|
| `up EDGE [--ring] [--org] [--config FILE] [--sim-config PATH] [--no-sim] [--cmd-enabled] [--mem SIZE] [--force-enroll]` | 설비망 `edge-ot-{소문자}`(`10.211.{n}.0/24`) → 설비 호스트(DinD, 시뮬레이터 `.10`, 화면 `8190+n`) → 엣지 호스트(`iiot/edge-host:dev`, `.20`, 볼륨 유지) → 번들·팩이 링에 없으면 번들 CI 실행 → 콘솔 등록·설정(본 `integration/edge-config.yaml`의 ID·링·PLC 주소만 바꿈) 게시 → 등록 코드 → `enroll --dev --plain-http … --site …` (코드는 표준 입력) |
| `up-many 부서 시작 끝` | 여러 쌍 차례로 |
| `ls`, `sh`, `exec -- …`, `ps`, `ui`, `status`, `sync`, `renew`, `cmd-switch on\|off` | 조회·조작 |
| `stop` / `start` | 전원 차단 흉내 (볼륨 유지) |
| `down EDGE [-v]` | 쌍 삭제. `-v`는 볼륨·설비망·콘솔 등록까지 |
| `stop-direct` | `up.sh`의 `WELD-EDGE-012` 직접 실행 런타임을 내림 |

- 환경변수 (`edges.sh`): `IIOT_REBUILD=1`(엣지 호스트·시뮬레이터 이미지를 다시 빌드), `IIOT_EDGE_MEM`(엣지 호스트 메모리 한도, 기본 `2g`. `--mem`과 같음), `IIOT_EQUIP_MEM`(768m)·`IIOT_SIM_MEM`(512m), `IIOT_SIM_UI_BASE`(8190), `IIOT_HEALTH_GATE`(240초), `IIOT_SITE_API`·`IIOT_SITE_USER`·`IIOT_SITE_PASS`, `IIOT_DMZ_SUBNET`·`IIOT_OT_PREFIX`, `IIOT_DOCKER_LOCK`. 시뮬레이터 컨테이너: `SIM_SCENARIOS_DIR`(`/etc/sim/scenarios`), `SIM_CSV_DIR`(`/var/sim/csv`), `SIM_RUNS_DIR`(`/tmp/sim-runs`).
- `integration/edge-config.yaml`(계약 2.0): `profiles: [core, cmd]`, `drivers: [opcua]`, `commandLinks: [opcua]`, PLC-03 태그 4개, 명령 1201.
- 자원 (한도 기준 계산값): 쌍당 약 2.8GB(엣지 2g + 설비 768m), 공용 스택 약 3.5GB. 8GB PC 1쌍, 16GB PC 3–4쌍.

### 9.3 통합 실기 결과 (2026-12-31, 계약 2.0 전환 뒤)

| ID | 시나리오 | 확인 | 결과 |
|---|---|---|---|
| — | `check.sh --cmd` | 확인 | 통과 9 / 실패 0. 명령이 C04 `opcua` 명령 링크로 `VERIFIED` |
| S6-01 | `edges.sh up WELD-EDGE-013` | 확인 | 꾸러미 등록(꾸러미 방식은 2027-01-02에 없앰. 지금은 등록 코드), 번들 3.0.0 + 수집 `opcua` + 링크 `opcua`, `iiot.raw`에 `contractVer 2.0`·`jid` 헤더 |
| S6-02 | `up-many` 3쌍 | 미확인 | |
| S6-03 | `stop` → `start` | 부분 | v2.2에서 동작 확인. 저널 유실 0 판정은 안 함 |
| S6-04 | 한 쌍에만 `disconnect` | 미확인 | 2쌍 이상 필요 |
| S6-05 | `down` 뒤 같은 ID로 `up` | 확인 | v2.2 |
| S6-06 | `ui`·`sync`·`renew`·갱신 제한 | 확인 | v2.2 |
| S6-07 | 쌍에 `demo` 드라이버 추가 | 확인 | `collector-demo`만 생성, 나머지 5개 컨테이너 ID 같음·재시작 0, 수집 2/2 GOOD |
| S3-35 | 쌍에서 명령 링크 왕복 | 확인 (`opcua`) | `RECEIVED → EXECUTED → VERIFIED`, 비운전 상태는 NAK 3 → `E_PLC_REJECT` |
| S3-22 | 실패한 드라이버만 롤백 | 확인 | 나머지 무중단 |
| S4-26 / S3-33 | 스키마 위반 → 콘솔 거부 / 미러 직접 게시 → C15 20 | 확인 | 기존 수집 유지 |
| S4-27 | 콘솔 DB의 v1 설정 → 변환 → 게시 | 확인 | 문제 0 |
| S4-05 | 브리지 이중화 (통합 스택) | 미확인 | 사이트 단독 HA 스모크에서만 확인. 통합 기본값은 1개 |

통합에서 찾아 고친 결함 (B16): ① C15가 `up --wait` 뒤에 SIGHUP을 보내 드라이버 추가가 늘 롤백 → SIGHUP을 `up` 앞으로, ② 재시도로 성공한 드라이버가 이후 동기화를 모두 20으로 → 적용 중 다이제스트는 실패로 보지 않음, ③ 읽기 전용 루트에서 로컬 버스 기동 실패 → tmpfs `/tmp`, ④ Kafka 접속 패키지·카탈로그가 1.1 → `contractVer: "2.0"`.

---

# 2부. 남은 개발

## 10. 백로그 요약

| ID | 항목 | 단계 | 우선 | 변경 파트 | 상태 |
|---|---|---|---|---|---|
| B01 | 장애·성능·TCK (B02 혼잡 시나리오 포함) | 1차 잔여 | 1 | 전체 | 도구만 있음, 미실행 |
| B04 | TPM 키 공급자, 사내 PKI 연동, CRL·OCSP 폐기 확인, Harbor Bearer, OPC UA 보안 | 1.5차 | 1 | P2, P3, P4 | [설계] (폐기는 개발 대체 [부분]) |
| B07 | 운영 설치 (Helm·Strimzi, NTP, 로그, 골든 이미지 빌드, Keycloak, MirrorMaker 2) | 1.5차 | 1 | P2, P4, P5 | [설계] |
| G1 | 엣지 egress 강제 (DOCKER-USER, 팩 `egress` 선언) | 1.5차 | 1 | P2, 골든 이미지 | [설계] |
| G2 | 로컬 버스 SIGHUP과 `current` 링크 위험 해소 | 1.5차 | 2 | P2, P3 | 위험 식별 |
| G3 | K8s 브리지 리더 선출 (Lease) | 1.5차 (B07과 함께) | 2 | P4 | [설계] |
| G4 | 사이트 콘솔의 이중 브리지 대응 | 1.5차 | 2 | P4 | 미구현 |
| G5 | B14 잔여 (골든 이미지 실기, QR, OIDC 장치 코드 흐름, TPM 증명·삭제, hosts 편집 화면, D11 거부 목록 표시) | 1.5차 | 2 | P2, P4 | [설계]·[제안] |
| G6 | 정책 R8·R9 강제와 `uplink` `read_only` | 1.5차 | 2 | 계약, P2, P3 | 일부 |
| G7 | 재검증 (P3 `dev/smoke.sh`, P4 `smoke.sh`, P5 `smoke-test.sh` 재실행, 화면 브라우저 검수). 문서 정리는 점검(2026-12-31)에서 끝냄 | 1.5차 | 2 | P3, P4, P5 | 미실행 |
| G8 | 허브 전 구간 수용과 C11 원본 이관 | 2차 | 1 | 허브, P4 | [부분] |
| B06 | 계약 라이브러리 이관 (남은 후보) | 1.5차 | 3 | 계약, 전 파트 | 후보 목록 |
| B08 | C15 자체 갱신 | 1.5차 | 3 | P2 | [제안] (버전 지표만 [구현]) |
| B10 | C16·C17 UNS, C10 명령 + 제어 보완 | 3차 | — | 신규, P3 | [설계]·[제안] |
| B11 | 실행 유형 D 연계 커넥터 (`amqp` 드라이버 팩) | 4차 (수요 시 앞당김) | — | P3 | [설계] |
| B12 | C18·C19 AAS | 4차 | — | 신규 | [설계] |
| B13 | 고주기 데이터 경로, 엣지 분석 앱 | 수요 확인 후 | — | P3 | [제안] |
| B17 | 추가 수집 드라이버·명령 링크 (LS XGT, CIMON, RTDE, S7, MC) | 1.5차 (O-07) | — | 드라이버 팩 | [제안] |

- 끝난 백로그(1부로 옮김): B02(코드, 실행 시험은 B01), B03(Compose), B05, B09(코드), B14 (2)–(4)·(6)(일부)·(8)–(10), B15, B16.

---

## 11. 항목별 사양

### B01 장애·성능·TCK

| 시험 | 내용 | 도구 | 기준 |
|---|---|---|---|
| F01 | 사이트 브로커 72시간 중단 | `iiot-site`, `journal-inspect`, `jid-check` | 복구 후 유실 0 |
| F02 | 브리지 강제 종료 (통합 스택, `IIOT_BRIDGE_INSTANCES=2`) | `docker kill` | 30초 이내 전환, 엣지 `HOLD` → `REPLAY`, 유실 0 |
| F03 | Kafka 브로커 1대 중단 | `failover-test.sh` | 발행·소비 지속 |
| F04 | DMZ ↔ IT 단절 | 네트워크 분리 | `HOLD` → `REPLAY` → `LIVE` |
| F07 | seq 누락 주입 | `POST /stub/edges/{E}/seq-gap`, `UPLINK_TEST_SEQ_SKIP_EVERY` | Rebirth 60초 1회 이하 |
| F09 | 업링크 재기동 | `docker restart` | 로컬 버스 큐로 유실 0 |
| F10 | 헬스 미통과 번들 (운영 게이트 120초) | `bad-health` | 120초 뒤 직전 릴리스 |
| F12 | 상위 1Mbps·300ms·손실 5% 1시간 | `tc netem` | `jid` 누락 0, 현재값 갱신 지속, 복구 후 확정 시각 정상화 |
| F13 | 브리지 처리 60초 정지 | — | 유실 0 |
| F14 | 커밋 전 C03 `kill -9` (실제 Mosquitto) | — | 재전달, 유실 0 |
| F16 | `data/ack` 5분 차단 | 사이트 스텁 `POST /data-ack?on=false` 또는 ACL | 시간 초과 후 재전송, 중복만 |
| F18 | 50대 동시 72시간분 백필 | 엣지 스텁 + 실제 엣지 | 동시 백필 10대 이하, 실시간 지연 p95 1초 |
| F20 | 저널 실제 파티션 100% | 작은 파티션 | 오래된 것부터 삭제, `buffer_dropped_total`·경보 |
| 전원 | 엣지 전원 차단 (S3-09, S2-13) | 실제 전원 | 저널 무결성, 커밋분 유실 0 |
| 성능 | 엣지 50대 × 태그 5,000 × 1초, 1시간 (S3-02, S4-09, S5-07) | `/stub/load`, `raw-gen` | 수집 → `iiot.raw` p95 1초, 드롭 0 |
| 버스트 | 50대 동시 재접속 + 5배 재전송 (S4-10) | `/stub/storm` | 브로커 큐 드롭 0 |
| 명령 | C04 강제 종료 (S3-40), 명령 왕복 p95 | `docker kill`, `check.sh --cmd` 반복 | HB_EDGE 3초 안 정지, p95 3초 |
| 다중 쌍 | S6-02, S6-04, S6-03 유실 판정 | `edges.sh up-many` (16GB PC) | 엣지 간 침범 0, 그 쌍만 DDEATH, 유실 0 |
| TCK | Sparkplug TCK edge·host profile (User Property·`data/ack` 포함) | Eclipse TCK | 전 항목 통과 |

- 유실 판정은 엣지 `journal-inspect` jid 목록과 `jid-check`로 한다. 레코드 수 비교만으로 판정하지 않는다 (MUST).
- TCK에서 자체 `SparkplugCodec`이 걸리면 Eclipse Tahu로 바꾼다 (X4, I-03).
- 장시간 시험(72시간, 1시간 부하)은 8GB 개발 PC가 아니라 시험 환경 서버(아키텍처 §12.6)에서 한다 (SHOULD).

### B04 TPM·PKI·폐기

| 대상 | 사양 |
|---|---|
| P2 `internal/keys/` | TPM 2.0 키 공급자. 운영 빌드(`prod`)는 TPM이 없으면 종료 12 (현행). `unenroll`이 TPM 키도 삭제 |
| P3 `uplink` | `/dev/tpmrm0` 매핑 주석 해제, PKCS#11로 mTLS 키 사용 (`key.ref`) |
| P4 C20 | `ra.mode: pki`를 실제 PKI API에 맞춤 (장비 인증서 PKI 과제의 RA/EST 게이트웨이). CSR에 TPM 키 증명 (SHOULD, PKI 지원 시) |
| P4 C06 | CRL 또는 OCSP 확인, 폐기 목록 1시간 이내 반영. 개발 대체(EMQX `banned`, 엣지 ID 단위)는 운영 설치에서 끔 |
| P4 콘솔 | 폐기 시 PKI로 폐기 요청 전달 + 브로커 세션 즉시 종료 (후자는 [구현]) |
| P2 레지스트리 인증 | Harbor Bearer 토큰 흐름 |
| P3·P1 OPC UA | Basic256Sha256 + 사용자 인증 (드라이버 팩 `opcua`·명령 링크 `opcua`의 `params.security` 확장, 시뮬레이터 보안 정책) |

- 수용 기준: 폐기 후 1시간 이내 8883 재접속 거부(인증서 단위), TPM 키 반출 불가, S2-12에서 갱신 중 데이터 유실 0 (런타임 번들로), S2-15·S2-16·S2-21(TPM 키 삭제)을 실제 PC에서.
- 선행 결정: O-05 (인증서 도메인, NameConstraints, EST 최초 인증, PKI API).

### B07 운영 설치

| 대상 | 사양 |
|---|---|
| P5 | Strimzi로 컨트롤러 3 + 브로커 3 분리, RF 3·minISR 2. 카탈로그·콘솔은 그대로. JMX exporter |
| P4 | Helm 차트. `site.yaml`을 그대로 값 원본으로. EMQX Enterprise 3노드(엣지 50대 이상) |
| P4 추가 | 사이트 NTP(chrony) 2대, 로그 수집기(Loki 게이트웨이), 레지스트리 미러 복제(F6) |
| P2 | 골든 이미지 실제 빌드(`packaging/golden-image/build-golden-image.sh`), deb·rpm 실제 설치 검증, Fluent Bit·nftables·chrony, `/etc/iiot/image-release` |
| 인증 | 사이트·Kafka 콘솔과 허브 서비스를 Keycloak OIDC로 |
| P5 | MirrorMaker 2 (`iiot.std.*`, `iiot.device.state`만. `iiot.cmd.*` 금지) |

- 개발용 대체물은 설치 프로파일로만 켠다. 사이트 스택(`iiot-site`)은 운영 설치에서 `ra.mode: dev`·개발 비밀값·개발 계정·`ca.key`·18083·8884 게시를 거부한다 [구현] (§6.2). **남은 것**: Kafka 영역(`devOverlay`)과 허브 서비스(`HUB_OPEN_READ`)의 같은 거부 규칙, 개발 ban 대체를 운영에서 끄는 스위치 (B04와 함께).
- 수용 기준: Helm·Strimzi로 같은 통합 확인(`check.sh --cmd` 상당) 통과, 골든 이미지로 S2-15(10분 이내 RUNNING), 운영 설치에서 개발 대체물 거부.
- 선행 결정: O-25 (Compose를 운영으로 인정할지).

### G1 엣지 egress 강제

| 항목 | 사양 |
|---|---|
| 규칙 | 엣지 호스트 nftables `DOCKER-USER`: `edge-ot-{이름}` 네트워크의 출발 → (장치 `endpoint` 주소 ∩ 팩 `driver.yaml` `egress` 포트)만 허용. `cmd`(`edge-ot`) → 명령 링크가 있는 장치 주소 ∩ `cmdlink.yaml` `egress`. `edge-uplink` → 브로커 8883만 |
| 렌더링 | C15가 적용 조합마다 규칙 파일을 만들고 원자적으로 교체 (`nft -f`). 실패하면 적용 실패(21)와 같게 다룬다 |
| 기본 | 규칙이 없을 때 `edge-ot*` 출발은 모두 거부 (MUST) |
| 개발 | DinD 엣지 호스트에서는 `--dev`로 끌 수 있다 |

- 수용 기준: 드라이버 컨테이너에서 선언하지 않은 포트·주소로 접속 실패, 장치 추가 후 동기화만으로 새 주소 허용, 규칙 적용 실패 시 기존 규칙 유지. O-21(명령 링크 남는 위험) 판단의 선행 조건이다.
- 선행 결정: O-28.

### G2 로컬 버스 SIGHUP과 `current` 링크

- 위험: 로컬 버스는 `/opt/iiot/current/render/localbus`를 디렉터리로 마운트하고 bind mount는 컨테이너 시작 시점의 `current` 대상을 잡는다. 번들이 바뀌어 `current`가 새 릴리스를 가리킨 상태에서 드라이버 계정이 바뀌면 SIGHUP은 옛 디렉터리를 읽는다. 드라이버 서비스의 비밀번호 파일 마운트(파일 단위)도 같은 성질이다.
- 사양 (둘 중 하나, SHOULD 앞쪽): ① `render/localbus`를 릴리스 독립 경로(`/var/lib/iiot/agent/localbus-render/`)에 렌더링하고 그 경로를 마운트, ② C15가 릴리스가 바뀐 적용에서는 SIGHUP 대신 localbus를 항상 재생성.
- 수용 기준: 번들 교체와 드라이버 추가를 한 동기화에 겹쳐도 새 계정이 붙고(`mosquitto_sub` 확인), 대체 재시작 경고가 없거나 의도한 재생성 1회뿐. 엣지 쌍에서 확인.

### G3 K8s 브리지 리더 선출

- `LeaderElector`에 Kubernetes Lease 구현을 넣고 `bridge.ha.mode=k8s`를 허용한다. 액티브만 MQTT·STATE·하향 그룹, 리더 상실 시 즉시 MQTT 끊기, 스탠바이 BIRTH 캐시 — Compose 모드와 같은 동작.
- 수용 기준: S4-05를 K8s에서(30초 이내), 이중 액티브 0, `POST /admin/failover` 동작.

### G4 사이트 콘솔의 이중 브리지 대응

- 콘솔 API가 `bridge`·`bridge-b`(설정 목록)의 `/admin/status`를 모두 읽고 `role=active`를 고른다. D6에 두 인스턴스의 역할·전환 횟수·리더 시각을 보인다. 흐름 추적·Rebirth·세션 큐 비우기는 액티브로 보낸다.
- 수용 기준: `bridge.instances: 2`로 `smoke.sh` 전체 통과, 액티브 전환 뒤에도 D6·추적·Rebirth 정상. 통과하면 통합 기본값을 2로 올릴지 정한다 (메모리 여유 조건).

### G5 B14 잔여

| 항목 | 사양 | 상태 |
|---|---|---|
| 골든 이미지 실기 | B07과 함께. 등록 코드로 `enroll --site` 10분 이내 (사전 점검 포함, S2-15), 전원 재투입 (S2-24) | [설계] |
| 등록 코드 QR | `iiot-site edge code --qr`, 콘솔 화면 QR. 시리얼 콘솔 스캐너 입력 (꾸러미 QR `edge pack --qr` 제안을 대신한다. 꾸러미는 2027-01-02에 없앰) | [제안] (O-19) |
| OIDC 장치 코드 흐름 | `iiot-site edge login`을 Keycloak 장치 코드 흐름으로 | [설계] (B07) |
| TPM 키 증명·삭제 | B04 | [설계] |
| hosts 편집 | 등록 정보의 `hosts`를 콘솔 화면에서 편집 (지금은 `site.yaml` `edgeEndpoints.hosts`) | [제안] |
| D11 거부 목록 | `driver-denylist.yaml` 다이제스트를 D11에 표시하고 거부 목록 편집 → 번들 CI 연결 | [제안] |
| SSH 세션 판별 | 환경변수 대신 로그인 세션(loginctl·tty) 기준 | [제안] |
| 거부 목록 롤백 | 거부 목록에 오른 직전 다이제스트로의 `driver rollback`을 막음 | [설계] |

### G6 정책 R8·R9

- 계약 `BundlePolicy`와 Go `internal/policy`에 R8(`oom_score_adj` 기대값: cmd −500, localbus·uplink −300, 상용 SW +300)과 R9(`read_only: true` + 필요한 경로만 볼륨, SHOULD → 경고) 검사를 같은 문구로 넣는다.
- `bundle/compose.yaml`의 `uplink`에 `read_only: true` + tmpfs를 적용한다 (저널·SQLite 임시 경로 확인).
- 스펙 00 본문(이력)과 달리 본 문서가 기준이다. 수용 기준: `policy-check --final` 위반 0, R8·R9 위반 번들 시험 추가(P2 키트 `bad-*`).

### G7 재검증

| 항목 | 내용 |
|---|---|
| P3 `dev/smoke.sh` | B02·B16 이후 코드로 가짜 PLC·시뮬레이터 두 구성 재실행 (S3-04–S3-15, S3-31, S3-32) |
| P4 `smoke.sh` | v2.2·B16 코드로 전체 재실행, `bridge.instances: 2`에서도 (G4 뒤) |
| P5 `smoke-test.sh` | 리더 토픽·허브 주체 ACL·K7 jid·Protobuf std 반영 후 재실행 (기대 8/8·18/18) |
| 화면 검수 | 시뮬레이터 화면 5종, 사이트 콘솔 D1–D11, Kafka 콘솔 운영 조작 버튼을 브라우저로 (I-12) |

### G8 허브 전 구간 수용과 C11 이관

| 항목 | 사양 |
|---|---|
| 전 구간 | 통합 스택에서 `WELD-EDGE-012` 값이 `iiot.std` → `c14.std_value`에 적재되는 것을 건수·키로 확인, `iiot_c09_raw_to_std_latency_seconds` p95 500ms 측정 |
| 재처리 | 엣지 쌍(`WELD-EDGE-013`) 값이 unmapped로 간 뒤 C13에 바인딩 등록 → 자동으로 `iiot.std`, C14 행 증가, 같은 구간 재적재 중복 0 |
| C12 | 엣지 쌍 `stop` → 180초 뒤 OFFLINE, `start` → ONLINE, 시뮬레이터 `disconnect` → 장치 OFFLINE |
| C11 섀도 | `PUT /api/edges/{e}/shadow/desired` → 브리지 → 엣지 C05 적용 → reported `inSync` |
| C11 이관 (O-09) | C20 `Registry` 구현을 C11 REST 호출로 교체, 콘솔 간이 레지스트리의 쓰기 경로를 C11로. 이관 전까지 C11 쓰기는 운영에서 쓰지 않음 (X25) |
| 다중 인스턴스 | C09의 birth·registry 읽기는 그룹 없는 assign으로 바꿨다 (alias 표 분할·고아 그룹 해소). 남은 것: 인스턴스마다 재처리가 돌아 생기는 `iiot.std` 중복 제거(재처리 담당 선출 또는 멱등 키), `NO_BIRTH` 표시가 메모리뿐이라 재기동·다른 인스턴스 몫은 자동 재처리되지 않는 것, 사이트 토픽이 삭제되면 `c09-raw`가 그 배치를 다시 받는 것, C13 겹침 검사를 DB 제약으로 |

- 수용 기준: 위 항목을 `integration/check.sh` 확장(허브 섹션)으로 자동화하고 통과.

### B06 계약 라이브러리 이관 (남은 후보)

| 후보 | 출처 | 이관 위치 |
|---|---|---|
| `CmdField` (명령 영역 이름·타입·방향) | P1, P3 | `CommandArea` 확장 |
| Modbus 워드 규칙 시험 벡터 | P1 `WordCodec`, P3 `ModbusCodec`, 팩 | `schemas/test-vectors/modbus` (X11) |
| `SysTypes`(`_sys/*` 타입 표), `_sys/*` → health JSON | P3, P4 `Routing.health` | `SysMetrics` |
| 섀도 desired·reported 형식, `CmdAck.plcReason` | P3 | `payload/` |
| OCI 미디어 타입·서명 payload 생성·검증 | P4 `OciPublisher`, P2 `internal/oci` | `BundleSpec` + 공용 벡터 |
| 접속 패키지 검증, 리더 토픽·스탠바이 birth 읽기 (지금은 P5 `ConnectionPackages.bridgeTopics`가 계약 목록에 더해서 내보냄) | P4, P5 | `ConnectionPackage` |
| 라이브러리 Maven 좌표를 계약 버전에 맞추기 (지금 `1.0.0` 고정, §1.6) | 계약, 전 파트 | 저장소 밖 게시 때 |
| `ext/v1/` 토픽, DCMD 금지, 토픽 필터 매칭, `is_historical` 판정, Client ID `edge-{E}` | P3, P4 | `Topics` |
| C12 상태 형식 (`StateRecord`), `iiot.registry.change` 값, `iiot.unmapped` 헤더, `contentType` 값 | 허브 | `payload/`, `KafkaHeaderNames` (O-27) |
| C20 `Registry` 인터페이스 | P4, 허브 C11 | 신규 |

### B08 C15 자체 갱신

| 항목 | 사양 |
|---|---|
| 경로 | 사이트 패키지 미러 (플로우 F14 신설) |
| 실행 | systemd timer. C15 자신이 아니라 OS 패키지 관리자가 교체 |
| 검증 | 패키지 GPG 서명 |
| 순서 | 번들의 `minAgentVer`가 올라가면 엣지는 번들을 거부(종료 20, [구현])하고 에이전트 갱신을 기다림 |
| 지표 | `_sys/deployer_ver`, `_sys/image_ver` ([구현]) |
| 신뢰 앵커 | `cosign.pub`·`ca-roots.pem` 교체는 OS 패키지 `iiot-trust`로 |

- 수용 기준: 링 단위로 에이전트 2.0.0 → 2.0.1 갱신 중 수집 무중단, 갱신 실패 시 이전 패키지 유지.

### B10 UNS·명령 (3차)

| 구성 | 사양 |
|---|---|
| C16 | `iiot.std` + C13 `asset_node` 부모 체인 + `std_metric` UNS 조각 → UNS 경로. `iiot.uns.state`에 먼저 쓰고 C17에 발행. 상태형 retain, 10분 재발행, 30분 만료. 지금의 stub REST를 대체 |
| C17 | 읽기 전용 MQTT 브로커. 발행 주체는 C16뿐. 보안 등급은 토픽 루트로 분리 |
| C10 | REST `/iiot/v1/commands` 등. G1(Keycloak scope) → G2(OPA) → G3(KMS/HSM Ed25519 JWS) → `iiot.cmd.request.{site}`. 요청은 자산 키로 받고 C13 역조회로 장비 키·`commandCode`를 얻음. 결과 `iiot.cmd.result` 구독, 감사 `iiot.cmd.audit` |
| 제어 보완 (채택 시) | 종결 상한(`issuedAt` + 20초, `INDETERMINATE`), 기한 분리, 시계 오차 사유 코드, G2 입력은 `is_historical=false`와 상태 나이 상한(C12 `iiot.device.state` 사용), 킬 스위치 효력 상한 |

- 명령 안전 시험 S01–S17(서명 위조, 만료, 중복, 대상 불일치, 범위·변화율·빈도, 킬 스위치, 로컬 스위치, PLC 거부·무응답, 사전조건, 브리지 탈취 가정, DCMD, 본인 승인, AI scope)을 전부 통과해야 한다.
- 이미 확인된 것: 엣지 G4 판정과 명령 링크 핸드셰이크, DCMD 거부, 다른 엣지 토픽 거부.
- 계약 변경이 따르는 항목은 C10 착수 전에 계약에 반영한다.

### B11 실행 유형 D 연계 커넥터

| 항목 | 사양 |
|---|---|
| 위치 | 수집 드라이버 팩 `amqp` (수집 SPI 2 구독형, 읽기 전용). 서비스 `collector-amqp` |
| 번들·설정 | 공통 번들 그대로. 엣지 설정 `profiles: [core]`(cmd 없음), `uplink.subscribeCmd: false` ([구현] 옵션) |
| 네트워크 | `edge-internal` + `edge-ot-amqp`, egress 5671·15671·8086만 (G1 필요) |
| 소비 | manual ack, prefetch 1,000. ack는 로컬 버스 PUBACK 뒤 (C03 PUBACK = 저널 커밋, [구현]). 파싱 실패는 ack 후 격리 저장 |
| 매핑 | `devices[].params`·태그 `addr`로 라우팅 키 토큰 → `device_id`, 필드 → 태그 (팩 스키마로 정의) |
| 장치 상태 | `staleSec`(기본 `max(300초, 수집 주기 × 3)`) 무수신 시 `conn(false)` |
| 결손 보정 | 큐 적재율 95%에서 결손 구간 시작, 80%에서 종료. InfluxDB를 야간에 장치 1대 × 1시간 창으로 조회 |
| 자격 증명 | 번들에 넣지 않음. 엣지 로컬 암호화 저장 (C15 기능 추가 필요) |
| 브로커 ACL | D형 엣지는 `iiot/v1/{G}/{E}/cmd/#` 거부 규칙을 콘솔이 생성 |
| 헬스 | `_sys/src_conn`, `src_rate`, `src_lag_p95_ms`, `src_queue_msgs`, `src_queue_pct`, `src_gap_open`, `src_gap_pending_s`, `src_parse_err`, `src_unmapped`, `src_ts_invalid`, `src_backfill_rows` |

- 수용 기준: D01–D14 (연계 추가 명세 §11). D01(전후 24시간 타 시스템 지표 차이 0), D02(커넥터 2시간 정지 시 큐가 한도에서 버리고 타 시스템 알람 0), D12(큐 정책 검수)는 운영 전환 필수.
- 선행: B01의 F14(PUBACK 실기), G1, 타 시스템 운영 조직과의 연계 협약, O-13.

### B12 AAS (4차)

- C18: `iiot.std` → Submodel Property 갱신. 이력은 Time Series Data의 LinkedSegment로 C14 시계열 DB를 참조. C13 `aas_binding`(Shell·Submodel·idShort·semanticId, [구현])을 쓴다.
- C19: 서버 제품 미정 (O-11). stub의 Shell `urn:hhi:aas:{assetId}` / Submodel `OperationalData` 구조를 초기 모델로.
- 수용 기준: 파일럿 자산의 Shell 조회(AAS 표준 API), `iiot.std` → AAS 10초 이내.

### B13 고주기·엣지 분석 (수요 확인 후)

| 항목 | 사양 방향 |
|---|---|
| 고주기 | 1초분 묶음 행(안 A)을 기본으로 검토. 저널 행 하나에 배열, Sparkplug DataSet 또는 묶음 메트릭 — 계약 변경 필요 (O-08) |
| 엣지 분석 앱 (C21) | 로컬 버스 계정·ACL 추가(`c01-{이름}`과 같은 형식), 결과를 가상 장치의 `raw`·`birth`로 발행. 모델은 서명된 OCI 아티팩트. PLC 쓰기 경로 없음 (MUST) |

### B17 추가 드라이버·명령 링크

- 제작은 `driver-sdk/example-driver`·`cmdlink-sdk` 예제를 복사해 시작하고, 안내서 `docs/guides/driver-developer-guide.md`·`cmdlink-developer-guide.md`를 따른다. 시뮬레이터에 같은 프로토콜 서버를 SPI로 넣어 시험한다 (P1 §11).
- 각 팩의 수용 기준: `driver-tck` 또는 `cmdlink-tck` PASS(명령 링크는 핸드셰이크 5종 + `review.reviewers ≥ 2`), 스키마 프로파일 v1, 엣지 쌍에서 무재시작 추가(S6-07 방식), 명령 링크는 시뮬레이터에서 S3-35.
- 대상과 순서: O-07. 네이티브 라이브러리가 필요한 것(시리얼, 벤더 SDK)은 O-23 결정 전에는 만들지 않는다.

---

## 12. 미결 사항 (구현 관점)

| # | 항목 | 관련 | 결정 주체 | 상태 (v2.4) |
|---|---|---|---|---|
| I-01 | 저널 커밋 NORMAL 1초 vs FULL 100ms | B02 | 플랫폼 개발·운영 조직 | 종결: NORMAL 1초 + 커밋 뒤 PUBACK (정전 시험은 B01) |
| I-02 | Compose를 운영 설치 형태로 인정할지 | B07, G3 | 플랫폼 개발·운영 조직 | 미결 → 아키텍처 O-25 |
| I-03 | 자체 `SparkplugCodec` 유지 여부 | B01 | 플랫폼 개발·운영 조직 | 미결 (TCK 뒤) |
| I-04 | Kafka 콘솔의 슈퍼유저 인증서 사용 방식 | P5 | 정보보안 조직 | 미결 → O-29 |
| I-05 | 사내 PKI API 계약 | B04 | 정보보안 조직 | 미결 |
| I-06 | 추가 드라이버 우선순위, 상용 라이브러리 사용 여부 | B17 | IoT 관리부서, 과제 조직 | 미결 (O-07) |
| I-07 | 기존 3종을 드라이버 팩으로 옮기는 시점 | B05 | — | 종결 (v2.2) |
| I-08 | Spring Boot 상향 (현재 3.3.5) | 전 파트 | 플랫폼 개발·운영 조직 | 미결 |
| I-09 | 시계열 DB 제품과 upsert 방식 | B09 | 데이터표준 담당 조직 | 미결 (upsert 방식은 구현, 제품 미정) |
| I-10 | 태그 그룹·전송 등급 분류 기준, 섀도 `config.uplink` 경로 | B02 | IoT 관리부서, 과제 조직 | 미결 |
| I-11 | MQTT 5 User Property의 TCK 영향·브로커 보존 | B01 | 플랫폼 개발·운영 조직 | 일부: EMQX 5.8.3이 그대로 전달함을 확인. TCK 미확인 |
| I-12 | 화면 브라우저 조작 검수 | G7 | 플랫폼 개발·운영 조직 | 미결 |
| I-13 | 등록 코드 전달 수단과 현장 반입 절차 (꾸러미는 2027-01-02에 없앰) | G5 | 정보보안 조직, 과제 조직 | 미결 (O-19) |
| I-14 | 골든 이미지 공용 여부 | B07 | 플랫폼 개발·운영 조직 | 미결 |
| I-15 | TPM 키 증명을 발급 조건으로 둘지 | B04 | 정보보안 조직 | 미결 |
| I-16 | `renew` 동작과 데몬·CLI 겹침 | B14 | — | 종결: `renew` 즉시, `--if-due`, 잠금 |
| I-17 | 수집기 SPI 이관 순서, `/internal/stats` 형식 | B05 | — | 종결: `CollectorApi.Stats` |
| I-18 | 드라이버 검수 담당·처리 기한, 소스 미제출 벤더 처리 | B17 | 플랫폼 개발·운영 조직, 정보보안 조직 | 미결 (O-20) |
| I-19 | 쓰기 대행의 남는 위험 | — | 현장 안전 담당 | 대체: 명령 링크의 남는 위험 (O-21) |
| I-20 | 네이티브 라이브러리 예외 기준 | B17 | 정보보안 조직 | 미결 (O-23) |
| I-21 | 대시보드 변경 조작 허용 범위 (컨테이너 재시작 `r`, 2027-01-01부터 롤백 `b`·명령 스위치 `t` 포함) | B14 | 플랫폼 개발·운영 조직, 과제 조직 | 구현으로 정함 (root만), 승인 대기 (O-24) |
| I-22 | 콘솔 엣지 삭제가 인증서 폐기까지 하는지 | B15 | — | 종결: 삭제가 폐기 + 브로커 반영 |
| I-23 | 로컬 버스 렌더링 경로를 릴리스 독립으로 옮길지, 릴리스 교체 때 재생성할지 | G2 | 플랫폼 개발·운영 조직 | 미결. 번들 3.1.0에서 서비스 계정 파일도 `current/render/localbus`에서 읽으므로 같은 결정에 걸린다 |
| I-24 | egress 규칙을 C15가 렌더링할지 | G1 | 정보보안 조직, 플랫폼 개발·운영 조직 | 신규 (O-28) |
| I-25 | 통합 기본 브리지 수를 2로 올릴지 (G4 뒤, 메모리 조건) | G4 | 플랫폼 개발·운영 조직 | 신규 |
| I-26 | 백필 허가 판정 기준 승인 | B02 | 플랫폼 개발·운영 조직 | 신규 (O-26) |

---

## 부록 A. 수용 기준 종합

| 파트 | 대상 시험 | 확인 | 부분 | 미확인 | 자동 시험 결과 (마지막 실행) |
|---|---|---|---|---|---|
| P1 시뮬레이터 (S1-01–S1-11) | 11 | 8 | 3 | 0 | 단위 37건, 시나리오 7종 (2026-12-31) |
| P2 C15 (S2-01–S2-34 + P2가 확인하는 S0·S3 15건) | 49 | 38 | 10 | 1 | 수용 시험 PASS 202 / FAIL 0 (2026-12-31, 2.1.0) |
| P3 엣지 런타임 (S3-01–S3-18, B02 F 6건, P3 몫 S3-31·32·35·37·40) | 29 | 10 | 14 | 5 | 단위 (uplink 48, collector-host 11, cmd-agent 21, health-agent 14, testkit 17, cmdlink-host 9, 팩·TCK), localbus 이미지 시험. 연기 `dev/smoke.sh`는 2026-11-30 (B02·B16 이전) |
| P4 사이트 스택 (S4-01–S4-27) | 27 | 23 | 2 | 2 | smoke 120/0 (2026-12-01), HA 19/0 (점검 전), e2e 52/0 (2026-12-31 점검 뒤) |
| P5 Kafka 영역 (S5-01–S5-22) | 22 | 17 | 4 | 1 | 단위 54건 (점검 뒤). smoke 173 (v1.1, v2.2 뒤 미재실행) |
| 허브 서비스 (B09) | 6 | 0 | 5 | 1 | 단위 43건 (점검 뒤), DB 스모크 30/0 (점검 전) |
| 통합 (`check.sh`, S6) | 13 | 9 | 1 | 3 | `check.sh --cmd` 9/0, 엣지 쌍 `WELD-EDGE-013` |

- 같은 시험이 여러 파트에 걸치면(S3-19, S3-33 등) 끝까지 확인한 파트 쪽에 셌다. 숫자는 위 1부 표의 집계이고, 파트 README의 행 단위와 다를 수 있다.
- 미확인·부분의 대부분은 TCK, 성능·장시간, 전원 차단, netem 혼잡, 다중 쌍, 허브 전 구간, TPM·골든 이미지 → B01·B04·B07·G8.

## 부록 B. 변경 이력

| 버전 | 일자 | 내용 |
|---|---|---|
| v1.0 | 2026-11-30 | 스펙 00–05 (파트별 분리 문서) |
| v1.1 | 2026-12-01 | 스펙 04·05에 설정 어긋남 검사, 운영 조작, 흐름 추적 추가 |
| v2.0 | 2026-12-30 | 1차 구현 결과를 한 문서로 통합(1부), 추가 개발 백로그 B01–B13과 수용 기준 정의(2부) |
| v2.1 | 2026-12-30 | 신규 엣지 PC 등록 점검 결과, 온보딩·관리 CLI 보완 사양 B14, 미결 I-13–I-15 |
| v2.2 | 2026-12-31 | B05를 드라이버 팩과 쓰기 대행으로 다시 씀, B14에 대시보드·상태 파일·수동 동기화·갱신, B15 DinD 엣지 쌍, 미결 I-16–I-22 |
| v2.3 | 2026-12-31 | 최종 구현 반영 (`main` `ba12698`). 1부를 계약 2.0 기준으로 다시 씀: 버전 표, 개발 PKI(드라이버 서명 키), IF-1–IF-8(`data/ack`·`jid`·`tier`, 리더 토픽, `StdRecord`, 등록 꾸러미, 엣지 설정 v2, 팩 2종·커넥터 스키마 프로파일, `edge-status.json`, 렌더링 파일), 계약 라이브러리 구성, P1 프로토콜 서버 SPI, P2 2.0.0(PASS 177), P3 수집 호스트·명령 링크·B02, P4 이중화·등록·D11·B16(e2e 46, HA 19), P5 v2.2, 허브 서비스(B09), 통합 `edges.sh`와 실기 결과. 2부를 남은 일로 줄임: B01·B04·B07·B06·B08·B10–B13 갱신, G1–G8·B17 신설. 미결 I-01·I-07·I-16·I-17·I-22 종결, I-23–I-26 추가. 구현 사양서 v2.2·INTERFACES 2종·B16 사양은 이력 |
| v2.4 | 2026-12-31 | 점검 반영 (`AUDIT-2026-12-31.md`). 버전 표: 공통 번들 3.1.0·에이전트 2.1.0·P4 2.0.0, Maven 좌표 설명(§1.6). 로컬 버스 엣지별 계정과 `conn` 끊김 보장(§2.3, §2.7, §2.8, §4.4, §5), `.env` 8개 키(`IIOT_JOURNAL_COMMIT_MS`), 핸드셰이크 결과 규칙과 `EXECUTED` 시점(§2.4, §5.4), 접속 금지 규칙(§6.4, §6.6), 운영 설치 거부 규칙(§6.2), 수용 기준 S3-41. 정정: 스키마 8종, `iiot.device.state` 키, 접속 패키지의 리더·birth 토픽, 감사 범위, 식별자 강제 지점, `vendor-*` 프로파일, K8 키 정리 권한, `devOverlay` 기본값, `B16ConsoleTest` 건수, demo 포트 7000, C15 상태 `UNENROLLED`·`CONFIG_INVALID`. 추가: 허브 REST 표(§8.2), `iiot-site`·`iiot-kafka` 하위 명령, `edges.sh`·시뮬레이터 환경변수. 2부: B07 거부 규칙(사이트 스택 구현), G7 문서 정리·G8 다중 인스턴스 일부 종결 |
