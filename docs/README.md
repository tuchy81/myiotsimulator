# 문서 색인

저장소의 설계·구현·운영 문서를 한곳에 모았다. **현재 기준은 `specs-v2.3/`** (계약 2.0, 아키텍처 v2.5, 구현 사양서 v2.4 — 2026-12-31 점검 반영)이고, 나머지 사양 폴더는 이력이다.
파트별 실행 방법과 수용 기준 결과는 각 파트 `README.md`(루트 [README](../README.md)의 폴더 표)에 있다.

처음이면 이 순서로 읽는다: [온보딩 안내서](guides/onboarding.md) → [용어집](glossary.md) → 아키텍처 §1–§5 → 맡은 파트의 README.

## 폴더와 문서 버전 대응표

폴더 이름은 **만든 때의 사양 묶음**이고, 안에 든 문서의 버전과 다를 수 있다.

| 폴더 | 안의 문서 | 문서 버전 | 계약 | 상태 |
|---|---|---|---|---|
| `specs-v2.3/` | `iiot-platform-architecture.md` | 아키텍처 **v2.5** | 2.0 | **현재** |
| `specs-v2.3/` | `iiot-implementation-spec.md` | 구현 사양서 **v2.4** | 2.0 | **현재** |
| `specs-v2.3/` | `AUDIT-2026-12-31.md` | 점검 보고서 (2026-12-31) | 2.0 | 현재 (조치 기록) |
| `specs-v2.2/` | `iiot-platform-architecture.md`, `iiot-implementation-spec.md` | 아키텍처 v2.2 초안, 구현 사양서 v2.2 초안 | 1.0 → 1.1 | 이력 |
| `specs-v2.2/` | `INTERFACES-v2.2.md` | 파트 간 결합점 v2.2 | 1.1 | 이력 (§0·§1은 v2.3이 대체) |
| `specs-v2.2/` | `B16-collector-generalization.md`, `INTERFACES-v2.3.md` | B16 사양·결합점 v2.3 | 1.1 → 2.0 | 이력 (결정 기록으로 유효) |
| `specs-v1.0/` | 아키텍처 v1.0, 스펙 00–03 v1.0, 스펙 04·05 v1.0·v1.1 | v1.0 / v1.1 | 1.0 | 이력 |
| `guides/` | 개발자 안내서, 전환 절차서, 온보딩, 백업·복구, 문제 해결 색인 | — | 2.0 | 현재 |
| `manuals/` | 엣지·사이트 브로커·Kafka 영역 운영 매뉴얼 | — | 2.0 | 현재 |

| 구성요소 | 현재 버전 |
|---|---|
| 계약 | 2.0 |
| 공통 배포 번들 / C15 `iiot-agent` | 3.1.0 / 2.1.0 |
| 수집 호스트 / C04 | 3.0.0 / 3.0.0 |
| 공식 수집 드라이버 팩·명령 링크 팩 | 2.0.0 |

전체 버전 표는 구현 사양서 §1.6, 버전별 변경은 [CHANGELOG.md](../CHANGELOG.md)에 있다.

## 현재 문서 (`specs-v2.3/`)

| 문서 | 내용 |
|---|---|
| [iiot-platform-architecture.md](specs-v2.3/iiot-platform-architecture.md) | 아키텍처 v2.5 — 원칙, 계층·컴포넌트, 식별자, 데이터·제어·관리 평면, 엣지·사이트·사업부 IT, 흐름 보장, 보안(로컬 버스 계정, 접속 금지 규칙, 운영 설치 거부 규칙), 배포·운영, 이행 순서, 코드↔문서 차이표, 미결 항목. 상태 표기 [구현]·[부분]·[설계]·[제안] |
| [iiot-implementation-spec.md](specs-v2.3/iiot-implementation-spec.md) | 구현 사양서 v2.4 — 1부 현재 구현(저장소·빌드·포트·PKI·버전 표, 계약 2.0 IF-1–IF-8, 파트 P1–P5·허브 서비스·통합별 모듈·CLI·API·수용 기준), 2부 남은 개발(B01·B04·B07·G1–G8 등) |
| [AUDIT-2026-12-31.md](specs-v2.3/AUDIT-2026-12-31.md) | 문서–구현 점검 보고서 — 보안·기능 결함(A·B), 문서 불일치(C), 없던 문서(D), 여러 파트가 함께 바뀌는 수정 설계, 조치 결과 |
| [glossary.md](glossary.md) | 용어집 — 표준 표기와 쓰지 않는 표기, 컴포넌트 번호, 약어 |
| [CHANGELOG.md](../CHANGELOG.md) | 변경 이력 — v1.0 → v2.2 → 계약 2.0 → 문서·매뉴얼 → 점검 반영(Unreleased) |

## 안내서 (`guides/`)

| 문서 | 대상 | 내용 |
|---|---|---|
| [onboarding.md](guides/onboarding.md) | 새로 합류한 개발자 | 저장소 둘러보기, 파트 하나 빌드·시험, 잠금 규칙, 스택과 엣지 쌍 올리기, 문서 위치, PR 규칙 체크리스트 |
| [driver-developer-guide.md](guides/driver-developer-guide.md) | 수집 드라이버 팩 제작자 | 수집 SPI 2, `driver.yaml`, `connector.schema.json`, `driver-tck`, 엣지 쌍에서 확인 |
| [cmdlink-developer-guide.md](guides/cmdlink-developer-guide.md) | 명령 링크 팩 제작자 | 명령 링크 SPI 1, `cmdlink.yaml`, `cmdlink-tck` 핸드셰이크 5종, 2인 검수 |
| [migration-1x-to-2.0.md](guides/migration-1x-to-2.0.md) | 운영자, 통합 담당 | 계약 1.x → 2.0 일괄 전환 절차 (설정 변환, 번들·팩 게시, Kafka 접속 패키지 재발급, 엣지 재등록, 확인, 되돌리기) |
| [backup-restore.md](guides/backup-restore.md) | 개발·시험 환경 관리자 | 상태가 있는 곳(볼륨, `.run/`, 개발 PKI, 레지스트리, 엣지 쌍), 스냅숏·복구, 다른 식별자로 복구하면 안 되는 것 |
| [troubleshooting-index.md](guides/troubleshooting-index.md) | 전원 | 증상 → 문서·절 색인 (매뉴얼 3종과 안내서 전체) |

SDK 설명은 [driver-sdk/README.md](../l2-edge/containers/spec03-edge-runtime/driver-sdk/README.md), [cmdlink-sdk/README.md](../l2-edge/containers/spec03-edge-runtime/cmdlink-sdk/README.md)에도 있다.

## 매뉴얼 (`manuals/`)

세 매뉴얼 모두 계약 2.0 화면·출력 기준으로 완성돼 있다 (2026-12-31 통합 스택과 엣지 쌍에서 찍음). 다시 만드는 방법은 [manuals/README.md](manuals/README.md).

| 문서 | 대상 | PDF |
|---|---|---|
| [edge-manual.md](manuals/edge-manual.md) | 엣지 (C15 `iiot-agent` 설치·등록·대시보드·운영, 드라이버·명령 링크, 명령 스위치, DinD 엣지 쌍) | [pdf/edge-manual.pdf](manuals/pdf/edge-manual.pdf) |
| [site-broker-manual.md](manuals/site-broker-manual.md) | 사이트 브로커·DMZ 사이트 스택 운영 (사이트 콘솔 D1–D11, `iiot-site`, 역할 viewer·operator·admin) | [pdf/site-broker-manual.pdf](manuals/pdf/site-broker-manual.pdf) |
| [kafka-manual.md](manuals/kafka-manual.md) | 사업부 Kafka 영역 운영 (Kafka 콘솔 K1–K10, 허브 서비스 C09–C14, `iiot-kafka`, `jid-check`) | [pdf/kafka-manual.pdf](manuals/pdf/kafka-manual.pdf) |
| [manuals/README.md](manuals/README.md) | 매뉴얼 색인, 캡처·PDF 다시 만들기 | — |

## 이력 문서

각 파일 첫머리에 "이력 문서" 표시가 있다. 현재 문서와 어긋나면 현재 문서가 맞다.

| 폴더 | 내용 | 비고 |
|---|---|---|
| [specs-v2.2/](specs-v2.2/) | 아키텍처 v2.2 초안, 구현 사양서 v2.2 초안(1부 v1 구현, 2부 백로그 B01–B15), [B16-collector-generalization.md](specs-v2.2/B16-collector-generalization.md)(계약 2.0 결정 D-1–D-9와 §8 구현 결과), [INTERFACES-v2.2.md](specs-v2.2/INTERFACES-v2.2.md)·[INTERFACES-v2.3.md](specs-v2.2/INTERFACES-v2.3.md)(파트 간 결합점 합의) | 1.5차·B09·B16 개발 때의 기준. 내용은 `specs-v2.3/`에 흡수했다 |
| [specs-v1.0/](specs-v1.0/) | 아키텍처 v1.0, 스펙 00–05 v1.0 (04·05는 v1.1도) | 1차 개발 기준 |

- 문서 간 우선순위: 계약 라이브러리 `shared/spec00-contract`(코드·스키마·시험 벡터) → `specs-v2.3/` → 파트 README → `build-support/CONVENTIONS.md` → 이력 문서.
- 개발 공통 규약: [build-support/CONVENTIONS.md](../build-support/CONVENTIONS.md).
- 문서를 고칠 때: 코드와 어긋난 것을 찾으면 고치거나 아키텍처 §15에 행을 추가한다. 매뉴얼을 고치면 PDF를 다시 만든다. 사용자에게 보이는 변경은 `CHANGELOG.md`에 적는다.
