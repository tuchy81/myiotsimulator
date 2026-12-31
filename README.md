# myiotsimulator — 표준 IIoT 플랫폼 (가칭 IREX) 개발 저장소

설비(L0–L1)에서 사업부 Kafka(L4)와 허브 서비스까지의 메시지 경로를 파트별로 구현하고, Docker Compose로 한 PC에서 재현한다.
현재 기준은 **계약 2.0** (아키텍처 v2.5, 구현 사양서 v2.4)이다: 1차(v1.0) → 1.5차(v2.2: 업링크 신뢰성, 브리지 이중화, 수집 드라이버 팩, 온보딩 CLI·대시보드, DinD 엣지 쌍) + 2차 허브 서비스(B09) → B16(수집 드라이버 읽기 전용, PLC 쓰기는 명령 링크) → 2026-12-31 점검 반영(로컬 버스 엣지별 계정: 번들 3.1.0·에이전트 2.1.0, 접속 금지 규칙, 운영 설치 거부 규칙). 버전별 변경은 [CHANGELOG.md](CHANGELOG.md).
문서 색인은 [docs/README.md](docs/README.md), 현재 문서는 [아키텍처 v2.5](docs/specs-v2.3/iiot-platform-architecture.md)와 [구현 사양서 v2.4](docs/specs-v2.3/iiot-implementation-spec.md)이다. 새로 합류했으면 [온보딩 안내서](docs/guides/onboarding.md)부터 본다. 운영 환경(Kubernetes, 사내 PKI, TPM, Keycloak 등)은 아직 다루지 않는다.

```
plc-sim ─▶ C01 수집 호스트+드라이버 팩 ─▶ C02 로컬 버스 ◀─ C03 업링크·저널 ──F1──▶ C06 EMQX ◀── C07 브리지 ──F4──▶ Kafka ──▶ 허브 C09·C11–C14
 스펙 01        C04 명령 에이전트+명령 링크 팩 (스펙 03, C15 = 스펙 02가 설치)        스펙 04 (data/ack)        스펙 05      + stub C16·C18
```

## 빠른 실행

```bash
integration/up.sh            # 전체 기동 (최초는 이미지 빌드로 20분 넘게 걸린다). 허브 서비스 포함
integration/check.sh --cmd   # 값 흐름과 명령 왕복(C04 opcua 명령 링크) 확인 → 통과 9 / 실패 0
integration/down.sh          # 내리기 (-v: 데이터까지)

# C15 배포 에이전트로 엣지 PC + 설비 호스트 한 쌍 올리기 (DinD, 개발 전용)
integration/edges.sh stop-direct            # up.sh 가 직접 띄운 WELD-EDGE-012 를 먼저 내림 (8GB PC 권장)
integration/edges.sh up WELD-EDGE-013       # 콘솔 등록 → 등록 꾸러미 → iiot-agent enroll --pack -
integration/edges.sh ui WELD-EDGE-013       # 엣지 대시보드
```

화면: 시뮬레이터 http://localhost:8090 · 사이트 콘솔 http://localhost:3001 · Kafka 콘솔 http://localhost:3002 · 허브 stub(UNS·AAS) http://localhost:3003 · 허브 서비스 REST 3004–3008 (콘솔 계정 admin/admin, operator/operator, viewer/viewer).
옵션(브리지 이중화 `IIOT_BRIDGE_INSTANCES=2`, 허브 서비스 끄기 `IIOT_HUB_SERVICES=0`)과 엣지 쌍 사용법은 [integration/README.md](integration/README.md)에 있다.

## 폴더 구조 (배포 위치 → 스펙 → 모듈)

| 디렉터리 | 배포 위치 | 내용 | 문서 |
|---|---|---|---|
| `shared/spec00-contract/` | 빌드 산출물 | 계약 2.0 라이브러리 `iiot-contract`(토픽, ID, 페이로드, Sparkplug 코덱, 명령 JWS, 엣지 설정 v2 검증·v1 변환, 커넥터 스키마 프로파일, 팩 매니페스트, 번들 정책 R1–R13), 수집 SPI 2, 명령 링크 SPI 1, JSON 스키마, 공용 시험 벡터 | 구현 사양서 §2 |
| `shared/dev-pki/` | 개발 전용 | 개발 CA, 모든 파트의 인증서, 명령·번들·드라이버 서명 키 | 구현 사양서 §1.5 |
| `l1-equipment/spec01-equipment-simulator/` | L0–L1 설비 대역 | 가상 PLC, 프로토콜 서버 SPI(OPC UA·Modbus·demo), 명령 영역, 장애 주입, 시나리오, 조작 화면 | [README](l1-equipment/spec01-equipment-simulator/README.md) |
| `l2-edge/host/spec02-deploy-agent/` | L2 엣지 호스트 | C15 배포 에이전트 `iiot-agent` 2.1.0 (Go: 등록 꾸러미, preflight, 팩 검증·렌더링·롤백, 로컬 버스 엣지별 계정, 대시보드 `ui`), `bundlectl`, 시험 키트 | [README](l2-edge/host/spec02-deploy-agent/README.md) |
| `l2-edge/containers/spec03-edge-runtime/` | L2 엣지 컨테이너 | C01 수집 호스트 3.0.0 + 수집 드라이버 팩, C02 로컬 버스, C03 업링크·저널, C04 명령 에이전트 3.0.0 + 명령 링크 팩, C05 헬스·섀도, 드라이버·명령 링크 SDK, 공통 배포 번들 3.1.0 | [README](l2-edge/containers/spec03-edge-runtime/README.md) |
| `l35-dmz/spec04-site-stack/` | L3.5 DMZ | C06 브로커 설정, C07 브리지(이중화 선택), C20 인증서 등록 프록시, C08 예외 어댑터, 사이트 콘솔 D1–D11, `iiot-site edge`, 엣지 스텁 | [README](l35-dmz/spec04-site-stack/README.md) |
| `l4-it/spec05-kafka-area/` | L4 사업부 IT | Kafka(KRaft), 토픽·ACL 카탈로그, Kafka 콘솔 K1–K10, 시험 키트(`jid-check` 포함) | [README](l4-it/spec05-kafka-area/README.md) |
| `l4-it/hub-services/` | L4 사업부 IT | 허브 C09 수집·C11 레지스트리·섀도·C12 상태·C13 자산 레지스트리·C14 시계열 싱크 (B09) | [README](l4-it/hub-services/README.md) |
| `l4-it/hub-stubs/` | L4 사업부 IT | C16 UNS·C18 AAS 자리 stub (허브 서비스 없이 쓰면 C09·C14 자리까지) | [README](l4-it/hub-stubs/README.md) |
| `integration/` | — | 전체 기동·확인, C15 경로, DinD 엣지 쌍 `edges.sh` | [README](integration/README.md) |
| `docs/` | — | 아키텍처·구현 사양서(현재·이력), 점검 보고서, 안내서(개발자 2종, 전환, 온보딩, 백업·복구, 문제 해결 색인), 매뉴얼 3종, 용어집 | [색인](docs/README.md) |
| `build-support/` | — | 공용 Dockerfile(Java, Vue), [개발 공통 규약](build-support/CONVENTIONS.md) | — |
| `legacy/` | — | v0.2 MVP. 빌드하지 않는다 | — |

- 파트는 서로 독립된 빌드다. Java 파트는 `includeBuild`로 계약 라이브러리만 공유하고, 파트끼리는 계약으로만 맞물린다. Go(C15)는 같은 규칙을 다시 구현하고 공용 시험 벡터로 맞춘다.
- 각 파트는 자기 스텁으로 단독 실행할 수 있다. 방법과 수용 기준별 확인 여부는 파트 README에 있다.
- 새 수집 드라이버·명령 링크 만들기: [driver-developer-guide](docs/guides/driver-developer-guide.md), [cmdlink-developer-guide](docs/guides/cmdlink-developer-guide.md).

## 문서 바로 가기

| 하려는 일 | 문서 |
|---|---|
| 처음 합류해서 저장소를 익힌다, PR 규칙 | [온보딩 안내서](docs/guides/onboarding.md), [개발 공통 규약](build-support/CONVENTIONS.md) |
| 용어를 찾는다 (수집 드라이버 팩, 레지스트리 미러, 간이 레지스트리 등) | [용어집](docs/glossary.md) |
| 구조와 현재 구현을 본다 | [아키텍처 v2.5](docs/specs-v2.3/iiot-platform-architecture.md), [구현 사양서 v2.4](docs/specs-v2.3/iiot-implementation-spec.md) |
| 운영한다 (엣지, 사이트 브로커, Kafka 영역) | [매뉴얼 3종](docs/manuals/README.md) |
| 계약 1.x 환경을 2.0으로 올린다, 번들 3.0.0 → 3.1.0 | [계약 1.x → 2.0 전환 절차서](docs/guides/migration-1x-to-2.0.md) |
| 개발·시험 환경을 백업하고 되살린다 | [백업·복구 안내서](docs/guides/backup-restore.md) |
| 증상으로 원인을 찾는다 | [문제 해결 통합 색인](docs/guides/troubleshooting-index.md) |
| 무엇이 언제 바뀌었나 | [CHANGELOG.md](CHANGELOG.md), [점검 보고서 2026-12-31](docs/specs-v2.3/AUDIT-2026-12-31.md) |

## 현재 상태 (2026-12-31)

| 범위 | 상태 | 확인 |
|---|---|---|
| 1차 P1–P5 (값 흐름, 명령 왕복) | 구현 | `check.sh --cmd` 9/0 (계약 2.0) |
| 계약 2.0, 드라이버 팩, 명령 링크 (B05·B16) | 구현 | C15 수용 시험 202/0 (2.1.0), 엣지 쌍에서 무재시작 드라이버 추가·스키마 위반 거부·명령 링크 VERIFIED |
| 온보딩·관리 CLI·대시보드 (B14), DinD 엣지 쌍 (B15) | 구현 (골든 이미지·TPM 제외) | 엣지 쌍 `WELD-EDGE-013`, 콘솔 e2e 52/0 |
| 브리지 이중화 (B03) | Compose 방식 구현, 기본 꺼짐 | HA 스모크 19/0 (전환 14.4초) |
| 업링크 신뢰성 (B02: jid, data/ack, 샘플링, 백필) | 코드 있음 | 단위 시험만 (netem·장애 시험 미실행) |
| 허브 서비스 C09·C11–C14 (B09) | 코드 있음 | 단위 43건, DB 스모크 30/0(점검 전). Kafka 위 전 구간 수용 미측정 |
| 점검 반영 (2026-12-31): 로컬 버스 엣지별 계정(번들 3.1.0·에이전트 2.1.0), 접속 금지 규칙, 운영 설치 거부 규칙, 기능 결함 수정 | 구현 | [점검 보고서](docs/specs-v2.3/AUDIT-2026-12-31.md) §6. 단위·수용·격리 e2e로 확인. 통합 스택(`check.sh`)·엣지 쌍·연기 스크립트는 점검 뒤 다시 돌리지 않았다 |
| 장애·성능·TCK (B01), TPM·PKI·CRL (B04), 운영 설치·골든 이미지 (B07), egress 강제 | 남음 | 구현 사양서 2부 |

## 개발 환경에서 대신한 것

Keycloak → 설정 파일 사용자, TPM → 파일 키(`--dev`), 사내 PKI → 개발 CA, Harbor → `registry:2`, EMQX Enterprise → 오픈소스 5.8.3, CRL·OCSP → EMQX `banned`, 시계열 DB → PostgreSQL(TimescaleDB 선택), 엣지 PC 여러 대 → DinD 쌍. Helm·Strimzi 설치, K8s 리더 선출, 골든 이미지 빌드, Sparkplug TCK, 성능·장시간 시험은 하지 않았다. 개발 대체물은 `--dev`로만 켠다 (사이트 스택의 운영 설치는 개발 비밀값·계정을 거부한다, 아키텍처 §11.7). 전체 목록은 [CONVENTIONS §6](build-support/CONVENTIONS.md), 아키텍처 §12.5와 파트 README의 "하지 않은 것"을 본다.

## 테스트

빌드와 테스트는 컨테이너에서 한다 (호스트에 JDK·Gradle·Go 불필요). 무거운 작업은 `flock /tmp/iiot-docker.lock`으로 직렬화한다.

```bash
docker build -f build-support/docker/java.Dockerfile --target test \
  --build-arg SPEC_DIR=l35-dmz/spec04-site-stack --build-arg MODULE=bridge .
flock /tmp/iiot-docker.lock l2-edge/host/spec02-deploy-agent/testkit/tests/acceptance.sh     # C15 수용 시험
```
