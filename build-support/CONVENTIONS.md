# 개발 공통 규약 (Docker Compose 개발 환경)

모든 파트(P1–P5, 허브 서비스, 허브 stub, 통합)가 따르는 규칙이다. 현재 기준은 **계약 2.0** (아키텍처 v2.5, 구현 사양서 v2.4, `docs/specs-v2.3/`)이다.

- 우선순위: 계약 라이브러리 `shared/spec00-contract`(코드·스키마·시험 벡터) → `docs/specs-v2.3/` → 파트 README → 이 문서 → 이력 문서(`docs/specs-v2.2/`, `docs/specs-v1.0/`).
- 표로 된 값(폴더, 포트, DNS, PKI, 버전)의 원본은 [구현 사양서 §1](../docs/specs-v2.3/iiot-implementation-spec.md#1-저장소와-빌드-규약)이다. 이 문서는 **지켜야 할 규칙**만 적고 값은 그 절을 가리킨다. 두 문서가 다르면 구현 사양서가 맞다.
- 용어는 [용어집](../docs/glossary.md)의 표준 표기를 쓴다. 새로 합류했으면 [온보딩 안내서](../docs/guides/onboarding.md)부터 본다.

## 1. 폴더와 파트 경계

폴더 표는 [구현 사양서 §1.1](../docs/specs-v2.3/iiot-implementation-spec.md#11-폴더)에 있다 (배포 위치 → 스펙 → 모듈 순: `shared/`, `l1-equipment/`, `l2-edge/host`·`containers`, `l35-dmz/`, `l4-it/`, `integration/`, `build-support/`, `docs/`, `legacy/`).

| 규칙 | 수준 |
|---|---|
| 파트는 계약으로만 맞물린다. 다른 파트의 코드를 직접 참조하지 않는다 (Java는 `includeBuild`로 계약 라이브러리만) | MUST |
| 한 변경이 여러 파트에 걸치면 결합점(토픽, 파일 경로, 환경변수, 버전)을 먼저 문서로 합의한다. 예: `docs/specs-v2.2/INTERFACES-v2.3.md`, `docs/specs-v2.3/AUDIT-2026-12-31.md` §5 | MUST |
| 계약(`shared/spec00-contract`)을 바꾸면 Java와 Go(C15) 구현, 공용 시험 벡터 `schemas/test-vectors`, 구현 사양서 §2를 같은 PR에서 맞춘다 | MUST |
| 계약에 올릴지 정하지 못한 것은 자기 모듈에 두고 PR 설명에 "계약에 올릴 후보"로 적는다 (구현 사양서 2부 B06) | SHOULD |
| `legacy/`(v0.2 MVP)는 빌드하지 않는다. 가져다 쓸 때는 복사해서 고치고 원본은 그대로 둔다 | MUST |

## 2. 빌드와 시험

- 언어·버전·시험 명령 표: [구현 사양서 §1.2](../docs/specs-v2.3/iiot-implementation-spec.md#12-빌드-규칙).
- 호스트에 JDK·Gradle·Node·Go를 깔지 않는다. 빌드와 시험은 모두 컨테이너에서 한다 (컨텍스트는 저장소 루트).

```bash
# Java 파트의 모듈 하나 (단위 시험까지)
docker build -f build-support/docker/java.Dockerfile --target test \
  --build-arg SPEC_DIR=l35-dmz/spec04-site-stack --build-arg MODULE=bridge .
```

- compose의 `build:`는 `context: <저장소 루트>`, `dockerfile: build-support/docker/java.Dockerfile`, `target: runtime`, `args: { SPEC_DIR, MODULE }`. 하위 경로 모듈은 `console:api`처럼 쓴다. 화면은 `build-support/docker/vue.Dockerfile`(nginx, `/api/` → `API_UPSTREAM`).
- P1(시뮬레이터), P2(Go), P3(`docker/edge-java.Dockerfile`)는 파트 안의 Dockerfile을 쓴다. 명령은 파트 README에 있다.
- 라이브러리 Maven 좌표(`com.myiot:iiot-contract:1.0.0` 등)는 빌드 내부 좌표라 계약 버전과 따로 간다 ([구현 사양서 §1.6](../docs/specs-v2.3/iiot-implementation-spec.md#16-버전-표-계약-20-기준)).

### 무거운 Docker 작업은 잠금으로 직렬화 (MUST)

개발 PC 메모리가 8GB이고 여러 사람·에이전트가 같은 PC에서 동시에 작업한다. `docker build`와 스택을 올리는 시험(`docker compose up`)은 반드시 아래 잠금을 잡고 한다. 스택 시험은 **올리기 → 확인 → `down -v`**까지 한 번의 잠금 안에서 끝낸다.

```bash
flock /tmp/iiot-docker.lock docker build ...
flock /tmp/iiot-docker.lock bash ./some-smoke-test.sh     # up → 확인 → down 까지
```

- 잠금을 오래 쥐지 않는다 (한 번에 10분 이내를 목표). 코드 작성은 잠금 밖에서 한다.
- 통합 스택(`integration/up.sh`)과 엣지 쌍(`integration/edges.sh`)은 오래 떠 있는 환경이라 잠금 안에 두지 않는다. 대신 떠 있는 동안 다른 스택 시험을 겹쳐 올리지 않는다.

## 3. 이미지·Compose 프로젝트 이름

- 이미지: `iiot/<이름>:dev` (예: `iiot/bridge:dev`, `iiot/uplink-agent:dev`, `iiot/collector-host:dev`).
- Compose 프로젝트: `iiot-sim`, `iiot-agent-kit`, `iiot-edge`, `iiot-site`, `iiot-kafka`, `iiot-hub`, `iiot-hub-stubs`. 엣지 쌍은 compose 프로젝트가 아니라 컨테이너 `iiot-edge-host-{엣지 소문자}`·`iiot-equip-host-{엣지 소문자}`다.
- 파트 단독 compose는 `<파트>/deploy/` 아래 두고 그 파트의 스텁만으로 뜨게 한다 (P3는 `bundle/compose.yaml` + `dev/compose.dev.yaml`).

## 4. 호스트 포트

표: [구현 사양서 §1.3](../docs/specs-v2.3/iiot-implementation-spec.md#13-호스트-포트-개발). 새 포트를 쓰면 그 표에 먼저 넣는다 (서로 겹치지 않게 고정, MUST).
컨테이너 내부 포트: 서비스 HTTP 8080(브리지 관리 8081, 예외 어댑터 8082), 헬스 `/actuator/health`, 지표 `/actuator/prometheus`.

## 5. 네트워크·DNS 이름과 예시 값

표: [구현 사양서 §1.4](../docs/specs-v2.3/iiot-implementation-spec.md#14-dns-이름과-예시-값). 문서·시험의 예시 값은 사이트 `HHI-D01-P03`, 엣지 `WELD-EDGE-012`(직접 실행)·`WELD-EDGE-013`(엣지 쌍), 장치 `PLC-03`으로 통일한다.

## 6. 개발 환경에서 대신하는 것

| 운영 기준 | 개발 환경 |
|---|---|
| Keycloak OIDC | 설정 파일 사용자(`admin`·`operator`·`viewer`)와 세션 로그인. 변경 동작의 감사 기록은 그대로 구현 (MUST) |
| TPM, PKCS#11 | PEM 파일 키 (PKCS#8). C15는 `--dev`(개발 빌드)에서만 허용 |
| 사내 PKI | 개발 CA `shared/dev-pki/out/ca.{crt,key}`, C20 `ra.mode: dev` |
| Harbor | `registry:2` (평문 HTTP) |
| EMQX Enterprise | `emqx/emqx:5.8.3` (오픈소스). Enterprise 전용 기능은 설정 주석으로 남긴다 |
| CRL·OCSP | EMQX 세션 강제 종료 + `banned` (엣지 ID 단위) |
| Kubernetes (Helm, Strimzi, Lease 리더 선출) | Compose. 브리지 이중화는 Kafka 컨슈머 그룹 리더 선출 (`bridge.instances: 2`, 기본 1개) |
| 골든 이미지, 엣지 PC 여러 대 | DinD 엣지 쌍 (`integration/edges.sh`, 개발 전용) |
| 시계열 DB | PostgreSQL (TimescaleDB 선택) |
| Sparkplug TCK, 성능·장시간 시험 | 실행하지 않았다 (구현 사양서 2부 B01) |

- 개발용 대체물은 설치 프로파일(`--dev`)로만 켠다. `iiot-site install`·`render`를 `--dev` 없이 실행하면 개발 기본 비밀값·개발 계정·`ca.key` 마운트·18083·8884 게시를 거부한다 (아키텍처 §11.7).
- 전체 표는 아키텍처 §12.5에 있다.

## 7. 개발 PKI

- 생성: `docker compose -f shared/dev-pki/compose.yaml run --rm pki-init` (멱등). 결과는 `shared/dev-pki/out/`(git 제외)이고 읽기 전용으로만 마운트한다.
- 경로·주체·서명 키 표: [구현 사양서 §1.5](../docs/specs-v2.3/iiot-implementation-spec.md#15-개발-pki-shareddev-pkiout). 서명 키는 3종이다: 명령(`cmd-sign`), 번들·엣지 설정(`cosign`), 수집 드라이버 팩·명령 링크 팩(`driver-sign`).
- `out/`을 지우고 다시 만들면 CA가 바뀐다. 떠 있는 스택과 엣지 쌍의 인증서·서명이 모두 맞지 않게 되므로 스택을 데이터까지 내린 뒤에만 한다 ([백업·복구 안내서](../docs/guides/backup-restore.md)).

## 8. 번들·팩 아티팩트와 서명 형식

- 아티팩트 4종(공통 배포 번들, 엣지 설정 번들, 수집 드라이버 팩, 명령 링크 팩)의 저장소 이름·미디어 타입·서명 형식·`bundle.yaml`·`edge-config.yaml`·`driver.yaml`·`cmdlink.yaml`: [구현 사양서 §2.7](../docs/specs-v2.3/iiot-implementation-spec.md#27-if-6-번들엣지-설정팩).
- 도구 `bundlectl`(P2 시험 키트, 이미지 `iiot/bundlectl:dev`)의 하위 명령: [구현 사양서 §4.5](../docs/specs-v2.3/iiot-implementation-spec.md#45-bundlectl).

| 규칙 | 수준 |
|---|---|
| 서명 검증에 실패한 번들·팩은 디스크에 풀지 않는다 | MUST |
| 번들 서명 키(`cosign`)와 드라이버 서명 키(`driver-sign`)를 섞어 쓰지 않는다 | MUST |
| 번들은 Compose 정책 R1–R13을 통과해야 서명한다 (`bundlectl policy`, CI `policy-check --final`). C15도 적용 전에 같은 검사를 한다 | MUST |
| 번들에 비밀값을 넣지 않는다. 로컬 버스 계정 비밀번호는 C15가 엣지마다 만든다 (번들 3.1.0, 아키텍처 §11.5) | MUST |
| 번들·에이전트·수집 호스트·C04·팩 버전을 올리면 구현 사양서 §1.6 표와 `CHANGELOG.md`를 같이 고친다 | MUST |

## 9. Compose 작성 규칙

- 자체 개발 서비스에는 `healthcheck`(`curl -fs http://localhost:<port>/actuator/health`), `restart: unless-stopped`, `mem_limit`을 둔다. JVM 서비스는 256–512MB 안에서 돌게 한다.
- 개발용 compose에는 개발 비밀값을 직접 적어도 된다 (`dev-` 접두어). 엣지에 배포되는 번들과 운영 설치 경로(`--dev` 없는 `iiot-site`)에는 적지 않는다 (MUST).
- 다른 파트의 서비스에 의존하는 곳은 환경변수로 주소를 받는다 (기본값은 5장의 DNS 이름). 외부 네트워크 이름의 기본값은 실제 이름과 같아야 한다 (Kafka 망은 `iiot-it`).
- 각 파트 루트에 `README.md`를 둔다: 구성, 단독 실행 방법, 시험 방법, 수용 기준 표(구현·확인 여부), 하지 않은 것. 첫머리의 "기준 문서"는 현재 문서(`docs/specs-v2.3/`)를 가리킨다.

## 10. 코드·문서 스타일

- 주석과 로그 설명은 한국어로 짧게, 근거 절을 적는다 (예: `(구현 사양서 §5.3)`, `(B16-4)`).
- 토픽·키·헤더·저장소 이름은 계약 라이브러리로만 만든다 (`Topics`, `KafkaTopics`, `KafkaHeaderNames`, `SysMetrics`, `CommandArea`, `BundleSpec`, `EdgeConfig`, `BundlePolicy`, `ConnectionPackage`, `CommandJws`).
- Java와 Go가 같이 쓰는 규칙(엣지 설정 검사, v1 → v2 변환, 커넥터 스키마, 팩 매니페스트, 정책 R1–R13)은 같은 문구를 내고 공용 시험 벡터를 통과해야 한다.
- 단위 시험은 핵심 규칙(상태 기계, 검증, 라우팅, 정책 검사)에 둔다.
- 문서는 표와 짧은 문장으로 쓴다. 규범 문장에는 MUST·SHOULD·MAY, 구현 여부에는 [구현]·[부분]·[설계]·[제안]을 붙인다 (아키텍처 §0).
- 코드와 문서가 어긋나면 고치거나 아키텍처 §15에 행을 추가한다. "나중에 맞춘다"로 남기지 않는다.

## 11. Git 작업 방식

| 규칙 | 수준 |
|---|---|
| `main`에 직접 커밋·푸시하지 않는다. 기능 브랜치(`feature/…`, `docs/…`, `fix/…`)에서 작업하고 PR로 합친다 | MUST |
| PR 하나는 한 주제다. 여러 파트에 걸친 변경은 결합점 문서(1장)를 PR에 포함한다 | SHOULD |
| PR 설명에 돌린 시험과 결과(통과·실패 건수), 돌리지 못한 것을 적는다. 수용 기준 표의 "확인"은 실제로 돌린 것만 올린다 | MUST |
| 커밋 메시지는 영어 명령형 한 줄 제목 + 필요하면 본문 (기존 이력과 같은 형식) | SHOULD |
| 비밀값·생성물은 커밋하지 않는다: `shared/dev-pki/out/`, `integration/.run/`, 빌드 산출물, 실제 운영 인증서·토큰 | MUST |
| 사용자에게 보이는 동작·버전이 바뀌면 `CHANGELOG.md`의 "Unreleased"에 한 줄 적는다 | MUST |
| 매뉴얼(`docs/manuals/*.md`)을 고치면 PDF를 다시 만든다 (`docs/manuals/README.md`) | MUST |

합치기 전 확인 목록은 [온보딩 안내서 §7](../docs/guides/onboarding.md#7-pr-규칙)에 있다.
