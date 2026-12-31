# 신규 팀원 온보딩 안내서와 기여 규칙

새로 합류한 개발자가 첫 주에 할 일을 순서대로 적었다. 끝까지 하면 저장소 구조를 알고, 파트 하나를 빌드·시험하고, 전체 스택과 엣지 쌍을 올려 값과 명령이 흐르는 것을 본 상태가 된다.
기준: 계약 2.0 (아키텍처 v2.5, 구현 사양서 v2.4). 규칙의 원본은 [개발 공통 규약](../../build-support/CONVENTIONS.md)이고, 이 문서는 그 규칙을 따라 해 보는 순서다.

| 준비물 | 값 |
|---|---|
| PC | Linux 또는 WSL2, 메모리 8GB 이상 (엣지 쌍 2개 이상은 16GB) |
| 설치할 것 | Docker Engine 24+, Docker Compose v2.20+, python3, curl, git. JDK·Gradle·Node·Go는 **깔지 않는다** (빌드는 컨테이너 안) |
| 비어 있어야 하는 포트 | 8090, 3001–3008, 8181–8184, 8883–8885, 8443, 5000, 9093, 18083 (구현 사양서 §1.3) |
| 계정 | GitHub 저장소 `tuchy81/myiotsimulator` 쓰기 권한 (PR용) |

---

## 1. 체크리스트

| ☐ | 할 일 | 절 | 걸리는 시간 |
|---|---|---|---|
| ☐ | 저장소를 받고 폴더 구조를 훑는다 | 2 | 30분 |
| ☐ | 문서 3개를 읽는다 (용어집, 아키텍처 §1–§5, 맡은 파트 README) | 3 | 반나절 |
| ☐ | 잠금 규칙을 외운다 | 4 | 5분 |
| ☐ | 파트 하나를 빌드하고 단위 시험을 돌린다 | 5 | 10–20분 |
| ☐ | 전체 스택을 올리고 `check.sh --cmd` 9/0을 본다 | 6.1 | 30분 (첫 빌드 20분 이상) |
| ☐ | 엣지 쌍을 올리고 대시보드를 본다 | 6.2 | 15분 |
| ☐ | 콘솔 세 곳에 로그인해 값이 흐르는 것을 화면으로 본다 | 6.3 | 20분 |
| ☐ | 스택을 내린다 | 6.4 | 5분 |
| ☐ | PR 규칙을 읽고 연습 PR을 하나 올린다 (오타 수정이면 충분) | 7 | 30분 |

---

## 2. 저장소 둘러보기

```bash
git clone https://github.com/tuchy81/myiotsimulator && cd myiotsimulator
```

폴더는 **배포 위치 → 스펙 번호 → 모듈** 순이다. 값이 흐르는 방향(아래 → 위)대로 본다.

| 폴더 | 파트 | 들어 있는 것 | 언어 | 먼저 볼 파일 |
|---|---|---|---|---|
| `shared/spec00-contract/` | 계약 | 계약 2.0 라이브러리(토픽, 페이로드, 엣지 설정 검증, 번들 정책), SPI 2종, JSON 스키마, 공용 시험 벡터 | Java | `iiot-contract/src/main/java/com/myiot/contracts/Topics.java`, `schemas/` |
| `shared/dev-pki/` | — | 개발 CA·인증서·서명 키 3종 생성 (`out/`은 git 제외) | bash | `compose.yaml` |
| `l1-equipment/spec01-equipment-simulator/` | P1 | 설비 시뮬레이터 (가상 PLC, OPC UA·Modbus·demo 프로토콜 서버) | Java + Vue | `README.md`, `config/sim.yaml` |
| `l2-edge/host/spec02-deploy-agent/` | P2 | C15 배포 에이전트 `iiot-agent`, `bundlectl`, 시험 키트 | Go | `README.md` §3, `cmd/iiot-agent/` |
| `l2-edge/containers/spec03-edge-runtime/` | P3 | C01 수집 호스트·수집 드라이버 팩, C02 로컬 버스, C03 업링크, C04 명령 에이전트·명령 링크 팩, C05, SDK 2종, 공통 배포 번들 | Java | `README.md`, `bundle/compose.yaml` |
| `l35-dmz/spec04-site-stack/` | P4 | 사이트 브로커 설정, C07 브리지, C20, C08, 사이트 콘솔, `iiot-site` | Java + Vue + Python | `README.md`, `install/site.yaml` |
| `l4-it/spec05-kafka-area/` | P5 | Kafka, 토픽·ACL 카탈로그, Kafka 콘솔, `iiot-kafka` | Java + Vue | `README.md`, `catalog/topics.yaml` |
| `l4-it/hub-services/`, `hub-stubs/` | 허브 | C09·C11–C14, UNS·AAS stub | Java | `hub-services/README.md` |
| `integration/` | 통합 | 전체 기동 `up.sh`, 확인 `check.sh`, 엣지 쌍 `edges.sh` | bash | `README.md` |
| `build-support/` | — | 공용 Dockerfile(Java, Vue), 개발 공통 규약 | — | `CONVENTIONS.md` |
| `docs/` | — | 아키텍처·구현 사양서, 안내서, 매뉴얼 | — | `README.md` (색인) |
| `legacy/` | — | v0.2 MVP. 빌드하지 않는다. 읽을 필요 없다 | — | — |

알아 둘 것

- 파트는 서로 독립된 빌드이고 **계약으로만 맞물린다**. 다른 파트의 클래스를 가져다 쓰지 않는다.
- 같은 규칙이 Java(계약 라이브러리)와 Go(C15)에 두 번 구현돼 있다 (엣지 설정 검사, v1 → v2 변환, 커넥터 스키마, 정책 R1–R13). 한쪽을 고치면 다른 쪽과 공용 시험 벡터 `shared/spec00-contract/schemas/test-vectors`도 고친다.
- 컴포넌트 번호(C01–C20)와 파트 번호(P1–P5)는 [용어집](../glossary.md) §2에 있다.

---

## 3. 문서 위치

| 알고 싶은 것 | 볼 곳 |
|---|---|
| 전체 색인, 어느 문서가 현재인지 | [docs/README.md](../README.md) |
| 용어, 컴포넌트 번호 | [용어집](../glossary.md) |
| 왜 이렇게 만들었나 (원칙, 구조, 보안, 남은 결정) | [아키텍처](../specs-v2.3/iiot-platform-architecture.md) — 처음에는 §1–§5, 맡은 계층의 장(§6 엣지, §7 사이트, §8 사업부 IT) |
| 지금 코드가 정확히 어떻게 돼 있나 (형식, CLI, API, 수용 기준) | [구현 사양서](../specs-v2.3/iiot-implementation-spec.md) — §1 저장소·빌드, §2 계약, 맡은 파트의 장 |
| 남은 일 | 구현 사양서 2부 (§10 백로그), 아키텍처 §15(코드↔문서 차이)·§16(미결) |
| 파트를 단독으로 띄우고 시험하는 법 | 그 파트의 `README.md` |
| 수집 드라이버·명령 링크를 새로 만드는 법 | [수집 드라이버 개발자 안내서](driver-developer-guide.md), [명령 링크 개발자 안내서](cmdlink-developer-guide.md) |
| 운영자가 화면·명령으로 무엇을 하나 | [매뉴얼 3종](../manuals/README.md) |
| 뭔가 안 될 때 | [문제 해결 통합 색인](troubleshooting-index.md) |
| 개발 환경을 통째로 되살리거나 옮길 때 | [백업·복구 안내서](backup-restore.md) |
| 버전별로 무엇이 바뀌었나 | [CHANGELOG.md](../../CHANGELOG.md) |
| 예전 결정의 근거 | `docs/specs-v2.2/`, `docs/specs-v1.0/` (이력 문서 — 현재와 어긋나면 현재가 맞다) |

- 문서의 상태 표기: **[구현]** 코드가 있고 확인됨, **[부분]** 일부만 확인되거나 개발 대체물, **[설계]** 코드 없음, **[제안]** 채택 결정 없음.
- 문서끼리 다르면: 계약 라이브러리(코드) → `specs-v2.3/` → 파트 README → 규약 → 이력 문서 순으로 믿는다.

---

## 4. 잠금 규칙 (MUST)

개발 PC 메모리가 8GB 기준이고, 여러 사람과 자동화 도구가 같은 PC에서 Docker를 쓴다. `docker build`와 스택을 올리는 시험은 **반드시 잠금을 잡고** 한다.

```bash
flock /tmp/iiot-docker.lock docker build ...
flock /tmp/iiot-docker.lock bash ./some-smoke-test.sh     # 올리기 → 확인 → down -v 까지 한 번에
```

| 규칙 | 이유 |
|---|---|
| 빌드와 스택 시험은 `flock /tmp/iiot-docker.lock …` 안에서 | 동시에 돌면 메모리 부족으로 서로의 시험이 깨진다 |
| 스택 시험은 올리기 → 확인 → `down -v`를 한 잠금 안에서 끝낸다 | 남은 컨테이너가 다음 사람의 포트·메모리를 잡는다 |
| 잠금을 오래 쥐지 않는다 (10분 이내 목표). 코드는 잠금 밖에서 쓴다 | 다른 사람이 기다린다 |
| `integration/up.sh`, `edges.sh`, `up-agent.sh`는 잠금 **안에서 부르지 않는다** | 이 스크립트들이 안에서 같은 잠금을 잡는다 (겹치면 멈춘다) |
| 통합 스택이 떠 있는 동안 다른 스택 시험을 겹쳐 올리지 않는다 | 통합 스택만 약 3.5GB를 쓴다 |

---

## 5. 파트 하나 빌드·시험

호스트에 JDK·Go가 없어도 된다. 컨텍스트는 항상 저장소 루트다. 맡은 파트의 명령 하나를 돌려 본다.

```bash
# Java 파트의 모듈 하나 (P4 브리지 예). SPEC_DIR = 파트 폴더, MODULE = Gradle 모듈 (하위 경로는 console:api 처럼)
flock /tmp/iiot-docker.lock docker build -f build-support/docker/java.Dockerfile --target test \
  --build-arg SPEC_DIR=l35-dmz/spec04-site-stack --build-arg MODULE=bridge .

# P3 엣지 런타임 (쉼표로 여러 모듈)
flock /tmp/iiot-docker.lock docker build -f l2-edge/containers/spec03-edge-runtime/docker/edge-java.Dockerfile --target test \
  --build-arg MODULE=collector-host,drivers:opcua .

# P2 배포 에이전트 (Go: gofmt, vet, 단위 시험)
flock /tmp/iiot-docker.lock docker build -f l2-edge/host/spec02-deploy-agent/Dockerfile --target test .

# P1 시뮬레이터
flock /tmp/iiot-docker.lock docker build -f l1-equipment/spec01-equipment-simulator/Dockerfile --target test .
```

| 파트 | 단위 시험 다음에 돌리는 것 | 어디에 |
|---|---|---|
| P1 | `deploy/smoke-test.sh` | 파트 README |
| P2 | `testkit/tests/acceptance.sh` (C15 수용 시험, 시험 키트를 올린다) | 파트 README §5·§7 |
| P3 | `dev/up.sh`, `dev/smoke.sh` (C15 없이 개발 모드) | 파트 README |
| P4 | `testkit/smoke/smoke.sh`, `ha-smoke.sh`, `testkit/edge-v22/e2e.sh` | 파트 README |
| P5 | `install/test/smoke-test.sh` | 파트 README |
| 허브 | `deploy/smoke-db.sh` | `hub-services/README.md` |

- 시험이 실패하면 빌드 로그에 실패한 시험 이름이 나온다 (`--progress=plain`을 붙이면 전체 로그).
- 각 파트 README에 수용 기준 표가 있다. **"확인" 칸은 실제로 돌려 본 것만** 적는다. 돌리지 못한 것은 "미확인"으로 둔다.

---

## 6. 스택과 엣지 쌍 올리기

### 6.1 전체 스택

```bash
integration/up.sh              # 개발 PKI → Kafka 영역 → DMZ 사이트 스택 → 시뮬레이터·엣지(개발 모드) → 허브. 첫 실행은 20분 넘게 걸린다
integration/check.sh --cmd     # 기대: 통과 9, 실패 0 (명령 왕복 포함)
```

`check.sh`가 보는 것: 시뮬레이터 PLC → 엣지 온라인·브리지 STATE → Kafka 사이트 "수신 중" → 허브 std·UNS·AAS → (`--cmd`) 서명 명령이 `VERIFIED`로 돌아옴.
다시 올릴 때는 `integration/up.sh --no-build`. 옵션(`IIOT_BRIDGE_INSTANCES=2`, `IIOT_HUB_SERVICES=0`)은 [integration/README.md](../../integration/README.md).

### 6.2 엣지 쌍 (C15로 등록하는 실제 경로)

`up.sh`가 띄운 엣지 `WELD-EDGE-012`는 C15 없이 개발 모드로 도는 것이다. 배포 에이전트의 등록·동기화 경로는 엣지 쌍으로 본다 (DinD, 개발 전용).

```bash
integration/edges.sh stop-direct                 # 직접 실행 엣지를 내린다 (8GB PC에서는 꼭)
integration/edges.sh up WELD-EDGE-013            # 쌍 생성 → 콘솔 등록·설정 게시 → 등록 꾸러미 → iiot-agent enroll --pack -
integration/edges.sh ls                          # 쌍 목록, 설비망 주소, 시뮬레이터 화면 포트
integration/edges.sh ui WELD-EDGE-013            # 엣지 대시보드 (q 로 종료)
integration/edges.sh exec WELD-EDGE-013 -- iiot-agent status
integration/edges.sh exec WELD-EDGE-013 -- iiot-agent driver ls
```

해 볼 것: 콘솔 D4에서 그 엣지 설정에 `demo` 드라이버를 더해 게시 → `integration/edges.sh sync WELD-EDGE-013` → `collector-demo`만 생기고 다른 컨테이너는 재시작하지 않는 것을 `ps`로 확인 (수집 드라이버 개발자 안내서 ② 4단계).

### 6.3 화면

| 화면 | 주소 | 계정 (개발) | 볼 것 |
|---|---|---|---|
| 설비 시뮬레이터 | http://localhost:8090 (쌍은 `8190 + n`) | 없음 | PLC 태그 값, 장애 주입 |
| 사이트 콘솔 | http://localhost:3001 | `admin/admin`, `operator/operator`, `viewer/viewer` | D3 엣지, D4 온보딩, D11 팩 카탈로그 |
| Kafka 콘솔 | http://localhost:3002 | 같음 | K4 사이트, K7 레코드(`jid`·`contractVer`), K8 미매핑 |
| 허브 stub (UNS·AAS) | http://localhost:3003 | 없음 | 자산 키로 바뀐 현재값 |
| 허브 서비스 REST | 3004–3008 | 조회 열림 | `curl -s localhost:3005/api/overview` |

화면별 설명은 [매뉴얼](../manuals/README.md)에 있다. 개발 계정과 EMQX 대시보드(18083)는 개발 설치(`--dev`)에서만 있다.

### 6.4 내리기

```bash
integration/edges.sh down WELD-EDGE-013          # 쌍 (볼륨 유지. -v 면 볼륨·콘솔 등록까지)
integration/down.sh                              # 스택 (-v 면 Kafka 데이터·콘솔 DB까지)
```

퇴근 전에 내린다. 떠 있는 스택은 다른 사람의 시험을 막는다.

---

## 7. PR 규칙

작업 방식: **기능 브랜치 + PR**. `main`에 직접 커밋·푸시하지 않는다 (MUST).

```bash
git checkout -b feature/<주제>        # 문서만이면 docs/<주제>, 결함이면 fix/<주제>
# … 작업, 시험 …
git push -u origin feature/<주제>
gh pr create --fill                    # 또는 GitHub 화면에서
```

올리기 전 확인

| ☐ | 항목 |
|---|---|
| ☐ | 고친 모듈의 단위 시험을 돌렸다 (5장). 동작이 바뀌었으면 그 파트의 연기·수용 시험도 |
| ☐ | 여러 파트에 걸친 변경이면 결합점(토픽, 파일 경로, 환경변수, 버전)을 문서로 먼저 맞췄다 |
| ☐ | 계약(`shared/spec00-contract`)을 고쳤으면 Java·Go 구현과 공용 시험 벡터, 구현 사양서 §2를 같이 고쳤다 |
| ☐ | 버전(번들, 에이전트, 수집 호스트, C04, 팩)을 올렸으면 구현 사양서 §1.6과 `CHANGELOG.md`를 고쳤다 |
| ☐ | 사용자에게 보이는 동작이 바뀌었으면 `CHANGELOG.md` "Unreleased"에 한 줄 적었다 |
| ☐ | 코드와 문서가 어긋나게 됐으면 문서를 고쳤거나 아키텍처 §15에 행을 추가했다 |
| ☐ | 파트 README의 수용 기준 표에서 "확인"은 실제로 돌린 것만 올렸다 |
| ☐ | 매뉴얼(`docs/manuals/*.md`)을 고쳤으면 PDF를 다시 만들었다 |
| ☐ | 비밀값·생성물(`shared/dev-pki/out/`, `integration/.run/`, 빌드 산출물)이 커밋에 없다 |
| ☐ | 번들이나 운영 설치 경로에 개발 비밀값을 넣지 않았다 |

PR 설명에 쓸 것

| 항목 | 내용 |
|---|---|
| 무엇을, 왜 | 한두 문단. 관련 백로그·차이표·점검 번호 (B01, X19, A-02 등) |
| 바뀐 결합점 | 다른 파트가 알아야 할 것 (없으면 "없음") |
| 돌린 시험 | 명령과 결과 (통과·실패 건수). **돌리지 못한 것도 적는다** |
| 계약에 올릴 후보 | 자기 모듈에 임시로 둔 공용 규칙 (구현 사양서 2부 B06) |

- PR 하나는 한 주제다. 정리(이름 바꾸기, 포맷)와 동작 변경을 섞지 않는다 (SHOULD).
- 커밋 메시지는 영어 명령형 한 줄 제목 + 본문 (기존 이력과 같은 형식). 코드 주석과 문서는 한국어로 짧게.
- 문서 문체: 표와 짧은 문장, 규범 문장에는 MUST·SHOULD·MAY, 용어는 [용어집](../glossary.md)의 표준 표기.

---

## 8. 자주 걸리는 것

| 증상 | 원인 | 조치 |
|---|---|---|
| `up.sh`가 네트워크 생성에서 실패 | Docker 기본 주소 풀이 다른 프로젝트로 차 있음 | 안 쓰는 네트워크 정리 (`docker network prune`), `integration/README.md` "알아 둘 점" |
| 빌드가 멈춘 것처럼 보임 | 다른 사람이 잠금을 쥐고 있음 | 기다린다. `ls -l /tmp/iiot-docker.lock`, `docker ps`로 누가 돌리는지 확인 |
| `edges.sh up`이 `enroll 종료 12` | 같은 ID의 옛 인증서가 콘솔에 살아 있음 | `integration/edges.sh down EDGE -v` 뒤 다시, 또는 콘솔에서 `재발급` |
| 엣지 쌍과 직접 실행 엣지가 서로 끊김 | 같은 엣지 ID 둘이 브로커에 붙음 | `integration/edges.sh stop-direct`, 또는 다른 ID |
| 사이트 스택만 다시 설치한 뒤 브리지가 `waiting for Kafka topics` | 다시 만든 컨테이너가 망 연결을 잃음 | `integration/up.sh`를 다시, 또는 `integration/README.md`의 망 연결 복구 |
| `iiot-site install`이 종료 2 | `--dev` 없이 개발 비밀값으로 설치하려 함 | 개발 환경은 `--dev` (아키텍처 §11.7) |
| 메모리 부족으로 컨테이너가 죽음 | 8GB에서 통합 스택 + 엣지 쌍 + 빌드를 같이 함 | 직접 실행 엣지를 내리고(`stop-direct`), 빌드는 스택을 내린 뒤 |

그 밖의 증상은 [문제 해결 통합 색인](troubleshooting-index.md)에서 찾는다.
