# 문서 색인

저장소의 설계·구현 문서를 한곳에 모았다. **현재 기준은 `specs-v2.3/`** (계약 2.0, 2026-12-31 최종 구현 반영)이고, 나머지 사양 폴더는 이력이다.
파트별 실행 방법과 수용 기준 결과는 각 파트 `README.md`(루트 [README](../README.md)의 폴더 표)에 있다.

## 현재 문서 (`specs-v2.3/`)

| 문서 | 내용 |
|---|---|
| [iiot-platform-architecture.md](specs-v2.3/iiot-platform-architecture.md) | 아키텍처 v2.4 — 원칙, 계층·컴포넌트, 식별자, 데이터·제어·관리 평면, 엣지·사이트·사업부 IT, 흐름 보장, 보안, 배포·운영, 이행 순서, 코드↔문서 차이표, 미결 항목. 상태 표기 [구현]·[부분]·[설계]·[제안] |
| [iiot-implementation-spec.md](specs-v2.3/iiot-implementation-spec.md) | 구현 사양서 v2.3 — 1부 현재 구현(저장소·빌드·포트·PKI, 계약 2.0 IF-1–IF-8, 파트 P1–P5·허브 서비스·통합별 모듈·CLI·API·수용 기준), 2부 남은 개발(B01·B04·B07·G1–G8 등) |

## 안내서 (`guides/`)

| 문서 | 대상 |
|---|---|
| [driver-developer-guide.md](guides/driver-developer-guide.md) | 수집 드라이버 팩 제작 (수집 SPI 2, `driver.yaml`, `connector.schema.json`, `driver-tck`, 엣지 쌍에서 확인) |
| [cmdlink-developer-guide.md](guides/cmdlink-developer-guide.md) | 명령 링크 팩 제작 (명령 링크 SPI 1, `cmdlink.yaml`, `cmdlink-tck` 핸드셰이크 5종, 2인 검수) |

SDK 설명은 [driver-sdk/README.md](../l2-edge/containers/spec03-edge-runtime/driver-sdk/README.md), [cmdlink-sdk/README.md](../l2-edge/containers/spec03-edge-runtime/cmdlink-sdk/README.md)에도 있다.

## 매뉴얼 (`manuals/`)

| 문서 | 대상 | PDF |
|---|---|---|
| [edge-manual.md](manuals/edge-manual.md) | 엣지 (C15 `iiot-agent` 설치·등록·대시보드·운영) | [pdf/edge-manual.pdf](manuals/pdf/edge-manual.pdf) |
| [site-broker-manual.md](manuals/site-broker-manual.md) | 사이트 브로커·DMZ 사이트 스택 운영 | [pdf/site-broker-manual.pdf](manuals/pdf/site-broker-manual.pdf) |
| [kafka-manual.md](manuals/kafka-manual.md) | 사업부 Kafka 영역 운영 | [pdf/kafka-manual.pdf](manuals/pdf/kafka-manual.pdf) |
| [manuals/README.md](manuals/README.md) | 콘솔 역할별 매뉴얼 (사이트 콘솔·Kafka 콘솔 × viewer·operator·admin, 2026-12-01 v1.1 화면 기준) | — |

> 위 세 매뉴얼(`edge-manual`, `site-broker-manual`, `kafka-manual`)은 작성 중이다. 경로는 확정이다.

## 이력 문서

| 폴더 | 내용 | 비고 |
|---|---|---|
| [specs-v2.2/](specs-v2.2/) | 아키텍처 v2.2(같은 폴더의 사본), 구현 사양서 v2.2(1부 v1 구현, 2부 백로그 B01–B15), [B16-collector-generalization.md](specs-v2.2/B16-collector-generalization.md)(계약 2.0 결정 D-1–D-9와 §8 구현 결과), [INTERFACES-v2.2.md](specs-v2.2/INTERFACES-v2.2.md)·[INTERFACES-v2.3.md](specs-v2.2/INTERFACES-v2.3.md)(파트 간 결합점 합의) | 1.5차·B09·B16 개발 때의 기준. 내용은 `specs-v2.3/`에 흡수했다 |
| [specs-v1.0/](specs-v1.0/) | 아키텍처 v1.0, 스펙 00–05 v1.0 (04·05는 v1.1도) | 1차 개발 기준. 파트 README가 "기준 문서"로 가리키는 곳 |

- 문서 간 우선순위: 계약 라이브러리 `shared/spec00-contract`(코드·스키마·시험 벡터) → `specs-v2.3/` → 파트 README → `build-support/CONVENTIONS.md` → 이력 문서.
- 개발 공통 규약: [build-support/CONVENTIONS.md](../build-support/CONVENTIONS.md).
