# myiotsimulator — 표준 IIoT 플랫폼 1차 개발 (v1.0)

설비(L0–L1)에서 사업부 Kafka(L4)까지의 메시지 경로를 아키텍처 v1.0의 다섯 파트로 나눠 구현하고, Docker Compose로 한 PC에서 재현한다.
기준 문서는 [docs/specs-v1.0](docs/specs-v1.0/iiot-architecture-v1.0.md)이다 (스펙 04·05는 v1.1, 나머지는 v1.0). 운영 환경(Kubernetes, 사내 PKI, TPM, Keycloak 등)은 아직 다루지 않는다.

```
plc-sim ─▶ C01 수집 ─▶ C02 로컬 버스 ◀─ C03 업링크 ──F1──▶ C06 EMQX ◀── C07 브리지 ──F4──▶ Kafka ◀── 허브 stub
 스펙 01            스펙 03 (C15 = 스펙 02가 설치)              스펙 04                    스펙 05      (C09·UNS·AAS 자리)
```

## 빠른 실행

```bash
integration/up.sh            # 전체 기동 (최초는 이미지 빌드로 오래 걸린다)
integration/check.sh --cmd   # 값 흐름과 명령 왕복 확인
integration/down.sh          # 내리기
```

화면: 시뮬레이터 http://localhost:8090 · 사이트 콘솔 http://localhost:3001 · Kafka 콘솔 http://localhost:3002 · 허브 stub http://localhost:3003 (콘솔 계정 admin/admin, operator/operator, viewer/viewer).
자세한 내용과 C15 배포 에이전트로 엣지를 올리는 방법은 [integration/README.md](integration/README.md)에 있다.

## 폴더 구조 (배포 위치 → 스펙 → 모듈)

| 디렉터리 | 배포 위치 | 내용 | 문서 |
|---|---|---|---|
| `shared/spec00-contract/` | 빌드 산출물 | 스펙 00 공통 계약 라이브러리 `iiot-contract` (토픽, ID, 페이로드, Sparkplug 코덱, 명령 JWS, 엣지 설정 검증, 번들 정책 R1–R11), JSON 스키마 | 스펙 00 |
| `shared/dev-pki/` | 개발 전용 | 개발 CA, 모든 파트의 인증서, 명령·번들 서명 키 | — |
| `l1-equipment/spec01-equipment-simulator/` | L0–L1 설비 대역 | 가상 PLC (OPC UA, Modbus), 명령 영역, 장애 주입, 시나리오, 조작 화면 | [README](l1-equipment/spec01-equipment-simulator/README.md) |
| `l2-edge/host/spec02-deploy-agent/` | L2 엣지 호스트 | C15 `iiot-agent` (Go), `bundlectl`, 시험 키트(엣지 호스트 흉내) | [README](l2-edge/host/spec02-deploy-agent/README.md) |
| `l2-edge/containers/spec03-edge-runtime/` | L2 엣지 컨테이너 | C01 수집, C02 로컬 버스, C03 업링크·저널, C04 명령, C05 헬스·섀도, 공통 배포 번들, 시험 키트 | [README](l2-edge/containers/spec03-edge-runtime/README.md) |
| `l35-dmz/spec04-site-stack/` | L3.5 DMZ | C06 브로커 설정, C07 브리지, C20 인증서 등록 프록시, C08 예외 어댑터, 사이트 콘솔, 엣지 스텁 | [README](l35-dmz/spec04-site-stack/README.md) |
| `l4-it/spec05-kafka-area/` | L4 사업부 IT | Kafka(KRaft), 토픽·ACL 카탈로그, Kafka 콘솔, 시험 키트 | [README](l4-it/spec05-kafka-area/README.md) |
| `l4-it/hub-stubs/` | L4 사업부 IT | C09 수집·UNS·AAS 자리의 stub (2차 범위) | [README](l4-it/hub-stubs/README.md) |
| `integration/` | — | 전체를 묶어 올리는 스크립트 | [README](integration/README.md) |
| `build-support/` | — | 공용 Dockerfile(Java, Vue), [개발 공통 규약](build-support/CONVENTIONS.md) | — |
| `legacy/` | — | v0.2 MVP (허브 서비스, React 콘솔, 옛 compose·스펙). 빌드하지 않는다 | — |

- 파트는 서로 독립된 빌드다. Java 파트는 `includeBuild`로 계약 라이브러리만 공유하고, 파트끼리는 스펙 00의 계약으로만 맞물린다.
- 각 파트는 자기 스텁으로 단독 실행할 수 있다. 방법과 수용 기준별 확인 여부는 파트 README에 있다.

## 개발 환경에서 대신한 것

Keycloak → 설정 파일 사용자, TPM → 파일 키(`--dev`), 사내 PKI → 개발 CA, Harbor → `registry:2`, EMQX Enterprise → 오픈소스 5.8.3. Helm·Strimzi 설치, 브리지 이중화, 골든 이미지 빌드, Sparkplug TCK, 성능 시험은 하지 않았다. 전체 목록은 [CONVENTIONS §6](build-support/CONVENTIONS.md)과 파트 README의 "하지 않은 것"을 본다.

## 테스트

빌드와 테스트는 컨테이너에서 한다 (호스트에 JDK·Gradle 불필요).

```bash
docker build -f build-support/docker/java.Dockerfile --target test \
  --build-arg SPEC_DIR=l35-dmz/spec04-site-stack --build-arg MODULE=bridge .
```
