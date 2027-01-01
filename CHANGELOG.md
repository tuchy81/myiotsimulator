# 변경 이력

저장소 전체의 버전별 변경을 적는다. 기준은 **계약 버전**과 문서 버전이고, 구성요소 버전은 각 절의 표에 있다. 자세한 사양은 [문서 색인](docs/README.md)의 현재 문서를, 문서 자체의 변경 이력은 아키텍처 부록 B와 구현 사양서 부록 B를 본다.

- 형식: 최신이 위. 항목은 **추가**·**변경**·**수정**(결함)·**보안**·**삭제**·**문서**로 나눈다.
- 사용자에게 보이는 동작이나 버전이 바뀌는 PR은 "Unreleased"에 한 줄 적는다 ([개발 공통 규약](build-support/CONVENTIONS.md) §11).
- 깨지는 변경에는 **(호환 깨짐)** 을 붙이고 전환 방법을 가리킨다.

## 버전 대응표

| 시점 | 계약 | 아키텍처 | 구현 사양서 | 공통 배포 번들 | C15 `iiot-agent` | 수집 호스트 / C04 | 공식 팩 | 커밋 |
|---|---|---|---|---|---|---|---|---|
| Unreleased (점검 반영) | 2.0 | v2.5 | v2.4 | 3.1.0 | 2.1.0 | 3.0.0 / 3.0.0 | 2.0.1 | 브랜치 `docs/final-specs-and-manuals` |
| 문서·매뉴얼 (2026-12-31) | 2.0 | v2.4 | v2.3 | 3.0.0 | 2.0.0 | 3.0.0 / 3.0.0 | 2.0.0 | `79157c2` |
| B16, 계약 2.0 (2026-12-31) | 2.0 | v2.3 | (B16 사양) | 3.0.0 | 2.0.0 | 3.0.0 / 3.0.0 | 2.0.0 | `ce5ed08`, PR #2 `ba12698` |
| v2.2 1.5차 + B09 (2026-12-31) | 1.1 | v2.2 | v2.2 | 2.0.0 (`minAgentVer: 1.1.0`) | 1.1.0 | 2.0.0 (수집 SPI 1) / 2.x | 1.0.0 | `4c34ae3`, PR #1 `e9c9767` |
| 스펙 04·05 v1.1 (2026-12-01) | 1.0 | v1.0 | 스펙 00–05 (04·05 v1.1) | 1.0.0 | 1.0.0 | 정적 수집 서비스 | — | `d334275`, `4ffceb8` |
| v1.0 1차 (2026-11-30) | 1.0 | v1.0 | 스펙 00–05 v1.0 | 1.0.0 | 1.0.0 | 정적 수집 서비스 | — | `f0e201b` |
| v0.2 MVP (2026-11-28) | — | 개발 스펙 v0.2 | — | — | — | — | — | `f67d1de`–`000018c` (`legacy/`) |

---

## Unreleased — 점검 반영 (계약 2.0, 번들 3.1.0, 에이전트 2.1.0)

### 제거 — 등록 꾸러미·토큰 직접 입력 (2027-01-02)

- **엣지 등록 방법은 등록 코드 하나다.** 에이전트에서 `enroll --pack -|FILE`, `enroll --edge ID --registry H --ra URL [--token T]`(토큰 직접 입력), `reenroll --pack`, `preflight --pack`, `preflight --registry/--ra`를 없앴다 (주면 사용법 오류 2). 남은 것은 `enroll [--site 주소] [--code 코드]`와 `reenroll [--site 주소] [--code 코드]`뿐이다.
- **사이트 콘솔**: D4의 `등록 꾸러미`·`토큰만` 버튼, `POST /api/edges/{edge}/pack`, `POST /api/edges/{edge}/tokens`, `iiot-site edge pack`을 없앴다. 토큰은 엣지가 등록 코드를 낼 때 C20이 만든다 (사후 점검 스텁은 내부에서 만든다). 토큰 이력·무효화(`GET /api/tokens`, `DELETE …/tokens/{id}`, D7 토큰 탭)와 등록 코드 발급·무효화는 그대로다.
- **재발급이 새 등록 코드를 낸다**: D4 `재발급`(= `iiot-site edge reissue EDGE`, `POST /api/edges/{edge}/reissue`)은 유효 인증서를 폐기하고 꾸러미 대신 새 등록 코드를 준다 (본문 = `/code` 응답 + `revoked`, 헤더 `X-Revoked-Serials`는 그대로. CLI의 `-o` 옵션은 없앰). 엣지는 그 코드로 `sudo iiot-agent reenroll --site 주소`(로컬 등록이 없으면 `enroll`)를 실행한다.
- **`preflight`는 단독 진단용**이다 (옵션은 `--json`뿐). `enroll`이 인증서를 받기 직전에 같은 점검을 스스로 하므로 등록 전에 따로 실행할 단계가 아니다. 등록 전에는 사이트 주소를 모르므로 `dns`·`ra`·`clock`·`registry`가 SKIP, 등록 뒤에는 `agent.yaml`의 주소로 본다.
- 엣지가 코드를 내고 C20(`POST /.well-known/iiot/enroll-pack`)에서 받는 JSON은 그대로 계약 `EnrollPack`(`enroll-pack.schema.json`)이다. 문서에서는 **등록 정보**라고 부른다. 에이전트가 메모리에서만 쓰고 사람 손을 거치지 않는다.
- 시험 도구: `testkit/kit.sh token` → `kit.sh code <코드> [엣지] [ttl초] [유효일수] [등록 정보의 엣지 ID]`, 모의 EST `/admin/codes`에 `packEdge`·`hosts`. C15 수용 시험(`acceptance.sh`)은 코드로 본다 (없는·만료 코드 10, ID 불일치 11, `raCaSha256` 변조 30·발급 기록 없음, `hosts` 관리 구역, 헬스 게이트 240, 없앤 인자 2). 사이트 e2e(`e2e.sh`)는 `/pack`·`/tokens` 404·405와 `edge pack` 종료 2를 본다. `integration/edges.sh`·`up-agent.sh`는 코드로만 등록한다 (`IIOT_ENROLL=pack` 없앰).
- 시험 키트 엣지 호스트의 자동 등록(`IIOT_AUTO_ENROLL=true`)은 `IIOT_ENROLL_TOKEN` 대신 `IIOT_ENROLL_CODE`(+ `IIOT_SITE`, 없으면 `IIOT_RA`)를 받는다. `integration/edges.sh`의 `IIOT_ENROLL=pack`과 꾸러미·토큰 대체 경로도 없앴다.
- **문서**: 엣지·사이트 브로커 매뉴얼, 아키텍처 §5.1·§5.3, 구현 사양서 B14, 용어집(등록 꾸러미 → 등록 정보), 문제 해결 색인, 백업·전환 안내서, 각 README.

### 추가 — 등록 코드 (2027-01-01)

- **등록 코드로 엣지 등록**: 사이트 콘솔 D4 `등록 코드`(= `iiot-site edge code EDGE`, `POST /api/edges/{edge}/code`)가 8자 임시 번호를 낸다. 엣지에서는 `sudo iiot-agent enroll --site 주소`를 실행하고 코드만 넣으면 된다 — 에이전트가 C20의 `POST /.well-known/iiot/enroll-pack`에서 등록 정보(주소·RA CA 지문·`hosts`·새 1회용 토큰)를 받아 그대로 등록한다. 이 JSON을 사람이 옮길 필요가 없다. `reenroll --site`도 같다.
- 코드는 해시만 저장하고, 인증서가 발급되면 닫힌다 (그 전에는 5번까지 다시 사용). C20은 틀린 코드를 출발지 주소별로 10분에 10번까지만 받는다 (429, 에이전트 종료 24). 콘솔 DB 마이그레이션 V3(`enroll_code`).
- 엣지에 `/etc/iiot/site`(주소 한 줄)가 있으면 주소도 묻지 않는다. 기존 `enroll --pack`·`--edge` 방식은 이때는 남겼으나 2027-01-02에 없앴다 (위 "제거"). `integration/edges.sh up`은 등록 코드로 등록한다.
- 시험: C15 수용 시험(`acceptance.sh`)에 등록 코드 8건(틀린 코드 10, 닿지 않는 주소 12, 표준 입력 코드로 등록, `--code` 감사 기록 가림, 등록 뒤 같은 코드 409 → 12), 사이트 e2e(`e2e.sh`)에 7건(`edge code`, 틀린 코드 401, 교환 200, `enroll_code`에 해시만·토큰 없음, `cert_event` 기록, 인증서 발급 뒤 401)을 더했다. 모의 EST에 `/.well-known/iiot/enroll-pack`과 `/admin/codes`.
- 확인 (2027-01-01): C15 수용 시험 PASS 211 / FAIL 0, 사이트 격리 e2e PASS 59 / FAIL 0, 단위 시험(C15, C20, 콘솔 API). 통합 스택의 엣지 쌍 `WELD-EDGE-014`에서 ① `edges.sh up`(코드 발급 → `enroll --site` → RUNNING) ② 해제 뒤 터미널에서 코드를 직접 쳐 넣어 등록(틀린 코드 10 → 맞는 코드 0, 매뉴얼 화면 `cli-enroll-code.png`) ③ 콘솔 `재발급` → 새 코드 → `reenroll --site`(새 인증서, 접속 금지 해제, 브로커 재접속). 콘솔 화면(등록 코드 창, 이력의 등록 코드 표)은 매뉴얼 캡처로 확인했다.
- **문서**: 엣지·사이트 브로커 매뉴얼(본문, 화면, PDF), 아키텍처 §5.1·§5.3, 구현 사양서 §2.6, 용어집, 문제 해결 색인, 백업·전환 안내서. D4 이력 창 제목을 "등록 코드·토큰·설정 번들 이력"으로.

### 통합 스택 반영 중 찾아 고친 것 (2026-12-31)

- **재현 가능 빌드**: 엣지 런타임·계약의 jar·팩이 같은 소스면 같은 바이트로 나온다. 전에는 빌드마다 다이제스트가 달라 팩 버전 태그(불변)를 다시 게시할 수 없었다. 공식 수집 드라이버 팩·명령 링크 팩을 **2.0.1**로 다시 냈다 (코드는 2.0.0과 같음).
- C15: 에이전트 버전이 바뀌면 거부·실패 기록을 지운다. 전에는 `minAgentVer` 때문에 거부된 번들이 에이전트를 올린 뒤에도 다시 시도되지 않았다.
- 콘솔 화면(nginx): 백엔드 주소를 요청마다 다시 찾는다. 전에는 API 컨테이너만 다시 만들어지면 화면이 502를 냈다 (사이트 콘솔·Kafka 콘솔 공통).
- `integration/edges.sh`: 설비 호스트(dind)의 TLS 인증서 생성을 껐다 (시계 흔들림으로 기동이 실패하던 것).


2026-12-31 문서–구현 점검([AUDIT-2026-12-31.md](docs/specs-v2.3/AUDIT-2026-12-31.md))의 조치다. 항목 번호는 그 보고서의 것이고, 항목별 결과는 보고서 §6에 있다.

확인: C15 수용 시험 PASS 202 / FAIL 0, 사이트 격리 e2e PASS 52 / FAIL 0, 단위 시험(P3, P4 158건 + 설치 규칙 16건, P5 54건, 허브 43 + 3건). **돌리지 않은 것**: 통합 스택(`check.sh`)·엣지 쌍 실기, 연기 스크립트, 실제 SSH 세션, deb 호스트 설치, 실제 운영 설치, 백업 복구 명령.

### 보안

- **로컬 버스 계정을 엣지마다 만든다** (A-02). 공통 배포 번들 **3.1.0**(`minAgentVer: 2.1.0`), C15 **2.1.0**. 번들에서 `config/localbus/credentials/`를 없애고 고정 계정 `c01`을 지웠다. C15가 `c03`·`c04`·`c05`·`c01-{이름}`의 비밀번호를 엣지마다 무작위로 만들어 `/var/lib/iiot/agent/localbus/`(0600)에 보관하고 `render/localbus/credentials/`로 쓴다. **올리는 순서: 에이전트 2.1.0 → 번들 3.1.0** (2.0.0 에이전트는 3.1.0 번들을 종료 20으로 거부. 3.0.0 번들은 2.1.0 에이전트에서도 돈다). 수용 기준 S3-41. 아키텍처 §11.5.
- **접속 금지 규칙** (A-03). 접속 금지 중인 엣지의 `simplereenroll`을 403으로 거부하고(`cert_event`에 `BANNED`), 금지는 토큰 등록(`simpleenroll`, 재발급으로 받은 등록 코드)으로 새 인증서가 발급될 때만 풀린다. 예전에는 같은 엣지의 다른 유효 인증서로 갱신하면 금지가 풀렸다. 인증서 한 장 폐기(D7)도 전처럼 엣지에 금지를 걸며, 폐기 창이 재발급 필요를 알려 준다. 아키텍처 §11.6.
- **운영 설치 거부 규칙** (A-04). `iiot-site install`·`render`를 `--dev` 없이 실행하면 개발 기본 비밀값, 개발 계정(`admin:admin` 등), `ca.key` 마운트, 18083·8884 호스트 게시를 거부한다 (사유를 항목별로 출력, 종료 코드 2). 비밀값 5개는 `site.yaml`의 `secretsFile`(0600) 또는 환경변수로, 콘솔 사용자는 `secretsFile`의 `CONSOLE_USERS`에 `{bcrypt}` 해시로 받는다. `--stubs`도 거부한다. 개발 전용 구성은 `compose/compose.dev.yaml`로 분리했다. **(호환 깨짐: `--dev` 없이 개발 스택을 띄우던 스크립트는 `--dev`를 붙여야 한다.)** 아키텍처 §11.7.
- 운영 설치물(deb `postinst`, 골든 이미지 스크립트)이 로컬 명령 스위치를 `disabled`로 만든다. 이미 있는 파일은 건드리지 않는다 (A-01).
- 명령 핸드셰이크 (A-05): 앞 요청의 ACK·NAK·DONE이 정리 시간 안에 내려가지 않으면 새 요청을 쓰지 않고 `E_PLC_TIMEOUT`(PLC 미실행 확정). `finally`의 `CMD_REQ` 내림 예외가 DONE 결과를 덮지 않는다.
- `local cmd-switch`의 원격 세션 판별이 부모 프로세스 사슬의 sshd와 logind `REMOTE=1`도 본다. `bundlectl --no-validate`로도 1인 검수 명령 링크를 게시할 수 없다.

### 수정

- C15: `build-deb.sh`의 버전 기본값이 1.0.0이라 만든 deb가 모든 번들을 거부하던 것 (B-01). 로컬 버스 재적재 실패가 롤백·실패 기록 없이 지나가던 것 (B-02). `unenroll --purge`가 `/opt/iiot/cmdlinks`·`/opt/iiot/drivers`·`/var/lib/iiot/cmd`·로컬 버스 계정 보관소·`iiot-edge` 볼륨을 남기던 것, `cmd-switch`를 `disabled`로 되돌림 (B-04). `journal.commitMs`가 전달되지 않던 것 — `.env` 키 `IIOT_JOURNAL_COMMIT_MS` 추가 (B-05, 계약 `BundleSpec.ENV_KEYS` 8개).
- 엣지 런타임: 수집 컨테이너가 죽으면 `conn(true)` retained가 남던 것 — 수집 호스트가 종료 훅에서 `conn(false, "collector stopped")`, C05가 `/internal/stats` 무응답 3회(15초)면 `conn(false, "collector unreachable")`를 대신 발행 (B-03).
- 허브: 허브 서비스·stub 단독 실행의 네트워크 기본값을 `iiot-it`로 (B-06). C09가 birth·registry 토픽을 컨슈머 그룹 없이 읽어 다중 인스턴스의 alias 표 분할과 고아 그룹을 없앰 (B-07, B-08). 늦게 온 DBIRTH로 `NO_BIRTH` 미매핑 자동 재처리 (B-09. 표시는 메모리에만, 장치 10,000개·1시간). C09 DLQ를 레코드당 1건으로 — `sourceMetric` 쉼표 목록, 헤더 `dlqMetricCount`, 지표 `iiot_c09_dlq_metrics_total`; 값 없는 DBIRTH 메트릭이 std를 만들던 것(C14 첫 값 null) (B-12). C12가 발행 확인 뒤 상태를 확정하고 (B-10), 헬스가 다시 오면 장치의 `HEALTH_TIMEOUT`을 푼다 (B-11). stub이 `is_historical` 첫 값을 현재값에 넣지 않는다 (B-14).
- Kafka 콘솔: K8 미매핑이 모두 "(메트릭 미상)"으로 나오던 것 — C09의 `unmappedMetrics` 헤더를 읽는다 (B-13). 온보딩 화면의 토픽 수 대체값 7 → 8, `iiot-kafka help`와 사용법의 `jid-check` (B-21). K9에 "StdRecord (Protobuf)"를 보이고 시험 벡터를 숨김, 경보 문구 시각을 KST로.
- 사이트 콘솔: ext 소스 `중지`가 계정을 EMQX `banned`로 막고 세션을 끊는다 (`다시 사용`하면 해제), 비밀번호 길이 검사를 DB 갱신 앞으로 (B-17). D1 구성요소 버전을 빌드 정보에서 읽는다, P4 모듈 버전 2.0.0 (B-18). 중복 엣지 등록 400 → 409 (B-19). 로그아웃·CSV 올리기를 감사 기록 (B-20).
- 통합: `up.sh` 재실행 때 `IIOT_BRIDGE_INSTANCES`가 무시되던 것 — 매 실행 맞추고 주지 않으면 1 (B-15), 콘솔 대기 루프가 늘 60초를 채우던 것 — `console-api` `/actuator/health` (B-16).

### 알려진 남은 것

- 사이트 토픽이 삭제되면 C09의 `c09-raw` 소비가 그 배치를 다시 받는다 (중복은 하류 멱등 키가 흡수).
- `NO_BIRTH` 재처리 표시가 C09 메모리에만 있다. 접속 금지는 엣지 ID 단위다 (CRL·OCSP는 B04). 운영 설치 거부 규칙은 사이트 스택에만 있다.
- 계약: `edge-config.schema.json`의 whitelist 항목에 `required` (B-23). 낡은 주석("계약 1.1", "R1–R11", `JOURNAL_STATE`의 `CONGESTED` 누락) 정리 (C-09).

### 문서

- 아키텍처 **v2.5**, 구현 사양서 **v2.4**: 위 변경 반영, 문서 간 불일치 정정(`EXECUTED` 시점, `iiot.device.state` 키, 접속 패키지의 리더·birth 토픽, 감사 범위, 식별자 규칙의 강제 지점, `vendor-*` 프로파일, 스키마 8종, R1–R13, `devOverlay` 기본값 등), 허브 REST 표·CLI 하위 명령·환경변수 추가, Maven 좌표 `1.0.0` 설명 (C-06, C-07, C-10, C-11).
- 새 문서: [계약 1.x → 2.0 전환 절차서](docs/guides/migration-1x-to-2.0.md), 이 변경 이력, [용어집](docs/glossary.md), [온보딩 안내서](docs/guides/onboarding.md), [백업·복구 안내서](docs/guides/backup-restore.md), [문제 해결 통합 색인](docs/guides/troubleshooting-index.md) (D-01–D-06).
- [개발 공통 규약](build-support/CONVENTIONS.md)을 현재 상태로 다시 씀 — 기능 브랜치 + PR, 표는 구현 사양서 §1로 (C-01). 문서 색인 갱신과 폴더·문서 버전 대응표 (C-02). 이력 문서에 이력 표시 (C-03). 파트 README의 기준 문서 (C-04, C-05).
- 매뉴얼 3종 본문 정정 (C-08): 고친 결함 표기, C15 상태 `UNENROLLED`·`CONFIG_INVALID`, 접속 금지 해제 규칙, 운영 설치 거부 규칙, 경보 코드명, CLI 옵션. 용어 통일 (C-12).

---

## 문서·매뉴얼 — 2026-12-31 (`79157c2`)

### 문서

- 아키텍처 v2.4: 상태 표기를 최종 코드에 맞춤, 코드↔문서 차이 X19–X30, 미결 O-25–O-29.
- 구현 사양서 v2.3 신규 (1부 계약 2.0 현재 구현, 2부 남은 개발), 루트·통합 README, 문서 색인.
- 운영 매뉴얼 3종(엣지, 사이트 브로커, Kafka 영역)과 PDF, 다시 찍는 캡처 스크립트, `md2pdf`·`term2png` 도구. 예전의 역할별 콘솔 매뉴얼은 대체.

### 수정

- 사이트 콘솔: 엣지 단위 폐기가 쓰지 않은 등록 토큰을 남기던 것 (그 토큰으로 재발급해 접속 금지를 풀 수 있었다).
- C15: 재시도로 성공한 팩의 실패 기록이 남아 실패 개수가 줄지 않던 것.

## B16 — 계약 2.0, 수집기 일반화와 명령 링크 — 2026-12-31 (`ce5ed08`, PR #2)

**(호환 깨짐)** 계약 1.x와 섞어 쓸 수 없다 (N-1 없음, B16 D-1a). 전환은 [전환 절차서](docs/guides/migration-1x-to-2.0.md).

### 변경

- 계약 **2.0**: 엣지 설정 `iiot/v2` — 프로토콜 중립 필드(`endpoint`, `scanIntervalMs`, 태그 `addr`)만 남기고 고유 값은 `params`로. 1.x 필드·알 수 없는 필드·`conn-*` 프로파일 거부. v1 → v2 변환기, 커넥터 스키마 프로파일 v1, Java·Go 공용 시험 벡터, `driver.yaml` v2, `cmdlink.yaml`, 정책 R13.
- 수집 SPI **2** (읽기 전용). 수집 드라이버는 PLC에 쓰지 않는다. 쓰기 대행 토픽(`cmd/write`·`cmd/result`·`cmd/alive`)과 `allowWrite` 삭제.
- 명령 링크 SPI **1** 신설. C04 **3.0.0**: 프로토콜 중립 핸드셰이크, 명령 링크 팩(`opcua`·`modbus`·`demo`) 적재. cmdlink SDK·TCK.
- 수집 호스트 **3.0.0**, 공식 수집 드라이버 팩 **2.0.0**(스키마 포함), 공통 배포 번들 **3.0.0**, CI가 팩 2종 게시.
- C15 **2.0.0**: v2 검사와 `bundlectl migrate-config`, 동기화 때 팩 스키마 검사, 명령 링크 팩과 링크 단위 롤백, 로컬 버스 SIGHUP 재적재(`up` 앞에서).
- 사이트 콘솔: 게시 때 팩 스키마 검증, "2.0으로 변환", D11 명령 링크 탭, `iiot-site cmdlink`·`edge config migrate`.
- 시뮬레이터: 프로토콜 서버 SPI와 `demo` 플러그인 서버. Kafka 영역·시험 설정을 계약 2.0으로.

### 문서

- 아키텍처 v2.3, `B16-collector-generalization.md`, `INTERFACES-v2.3.md`, 수집 드라이버·명령 링크 개발자 안내서.

## v2.2 — 1.5차와 B09 허브 서비스 — 2026-12-31 (`4c34ae3`, PR #1)

### 추가

- 계약 **1.1**: `data/ack`, Kafka 헤더 `jid`·`tier`, 리더 토픽 `iiot.bridge.leader.{site}`, 등록 꾸러미 `EnrollPack`, 상태 파일 `edge-status.json`, `StdRecord` Protobuf, 헬스 지표(B02).
- B02 업링크 신뢰성: jid 저널, 커밋 뒤 PUBACK, 데이터 ack, 샘플링 S0–S3, 백필 허가 (단위 시험까지).
- B03 브리지 이중화 (Compose, Kafka 컨슈머 그룹 리더 선출, 기본 1개).
- B05 수집 드라이버 팩: 수집 호스트 + jar 팩, 드라이버 서명 키, 드라이버 단위 롤백, R12. 기존 3종(opcua·modbus·lora)을 팩으로.
- B14 온보딩·관리: `preflight`, `enroll --pack`, `reenroll`·`unenroll`, 대시보드 `ui`, 수동 `sync`·`renew`, 갱신 횟수 제한, 콘솔 재발급·폐기(EMQX `banned` 개발 대체), `iiot-site edge`.
- B15 DinD 엣지 쌍 `integration/edges.sh`.
- B09 허브 서비스 C09·C11·C12·C13·C14 (`l4-it/hub-services`), stub은 C16·C18 자리.

### 문서

- 아키텍처 v2.0–v2.2, 구현 사양서 v2.0–v2.2, `INTERFACES-v2.2.md`.

## v1.1 — 스펙 04·05 운영 보강 — 2026-12-01 (`d334275`, `4ffceb8`)

- 스펙 04 v1.1: 설정 어긋남 검사·되돌리기, EMQX 대시보드 사용 규칙, 라이선스·접속 수 경보, 흐름 추적, retained·세션 큐 조작.
- 스펙 05 v1.1: 유지보수 계정 분리, 운영 조작 4종, 키 흐름 추적, 사이트 폐기, 인증서 만료 표시.
- C15 헬스 감시 기본값을 20초·2회로. 역할별 콘솔 매뉴얼(뒤에 운영 매뉴얼 3종으로 대체). 저널 검사기 `--dump`.

## v1.0 — 1차 개발 — 2026-11-30 (`f0e201b`)

- 아키텍처 v1.0과 스펙 00–05 v1.0. 파트 P1–P5를 Docker Compose로 구현: 설비 시뮬레이터, C15, 엣지 런타임 C01–C05(정적 수집 서비스, `conn-*` 프로파일), DMZ 사이트 스택(EMQX, 브리지, C20, C08, 사이트 콘솔), Kafka 영역과 Kafka 콘솔, 허브 stub.
- 계약 **1.0** 라이브러리, 개발 PKI, 통합 실행 `integration/up.sh`·`check.sh`.

## v0.2 — MVP — 2026-11-28 (`f67d1de`–`000018c`)

- IIoT 메시지 브로커 MVP와 2차 범위 스펙, 빌드 기반(계약 라이브러리, Docker 빌드, 개발 PKI, compose 골격, 콘솔 UI). 지금은 `legacy/`에 있고 빌드하지 않는다.
