# 스펙 04. DMZ 사이트 스택과 사이트 콘솔 (P4)

기준 문서: `docs/specs-v2.3/iiot-implementation-spec.md`(구현 사양서 v2.4) §6·§2.4–§2.7 (IF-3·IF-4·IF-5·IF-6), `docs/specs-v2.3/iiot-platform-architecture.md`(아키텍처 v2.5) §7·§11.6·§11.7, `build-support/CONVENTIONS.md`. 이력: `docs/specs-v1.0/iiot-spec-04-dmz-site-v1.1.md` (아래 "v1.1" 절 번호는 그 문서의 것이다).
1차 개발은 Docker Compose 환경이다. 운영 기준과 다른 점은 맨 아래 "개발 환경에서 대신한 것"과 "하지 않은 것"에 적었다.

v1.1에서 더한 것 (브로커 관리 보강): 설정의 원본과 어긋남 검사(§4.4), EMQX 자체 대시보드 사용 규칙(§4.5), 라이선스·접속 수 경보(§4.3),
브리지의 메시지 흐름 추적(§5.3, §8.2.2), retained 조회·삭제와 세션 큐 비우기(§8.2.1), 콘솔 API 10개(§8.4), 수용 시험 S4-17–23.
아래 4장의 "v1.1" 절과 6장의 표에 정리했다.

v2.2에서 더한 것 (사이트 쪽, 구현 사양서 B14 (4)(6)·B05·B04 일부, `docs/specs-v2.2/INTERFACES-v2.2.md` §5): 등록 꾸러미(`POST /api/edges/{edge}/pack`. 2027-01-02에 없앰 — 등록은 등록 코드로만 한다),
재발급·엣지 단위 폐기, 폐기의 브로커 반영(세션 종료 + EMQX `banned`, 개발 대체), 엣지 삭제의 인증서 폐기(I-22), 등록 대기 표시,
C20의 갱신 횟수 제한(1시간 3회 → 429)·토큰 사용 기록·대체 인증서 표시, 드라이버 카탈로그 D11과 게시 검사(S4-25), `iiot-site edge` 명령(S4-24).
4장의 "v2.2" 절과 6장의 S4-24·S4-25에 정리했다.

B16(계약 2.0, `docs/specs-v2.2/B16-collector-generalization.md` B16-8, `INTERFACES-v2.3.md` §3·§7·§8)에서 바꾼 것: 엣지 설정은 `iiot/v2`만 받는다.
검증·게시는 `EdgeConfigValidator.check(yaml, edge, catalog)`이고 catalog는 미러의 수집 드라이버·명령 링크 팩의 `schema/connector.schema.json`이다(S4-26, D-4).
계약 1.x 때 저장한 `iiot/v1` 설정은 그대로 읽히지만 게시는 거부하고 "2.0으로 변환"(`POST /api/edges/{edge}/config/migrate`, `iiot-site edge config migrate`)을 안내한다(S4-27).
D11은 수집 드라이버·명령 링크 탭, 종류·저장소 검사, 스키마 표를 보여 준다. `iiot-site cmdlink list|show`. 4장의 "B16" 절과 6장의 S4-26·S4-27에 정리했다.

2026-12-31 점검(`docs/specs-v2.3/AUDIT-2026-12-31.md`)에서 고친 것: 접속 금지 중 갱신 거부(A-03), 운영 설치 거부 규칙(A-04, 2장), ext 소스 중지(B-17),
구성요소 버전을 빌드 정보에서(B-18, P4 모듈 버전 2.0.0), 중복 엣지 등록 409(B-19), 로그아웃·CSV 올리기 감사 기록(B-20). 해당 절에 "점검 A-03"처럼 표시했다.
확인(2026-12-31): 단위 시험 console:api 43·est-proxy 13·bridge 64·ext-adapter 20·edge-stub 18건 통과, 설치 도구 시험 16건 통과, 격리 e2e(`testkit/edge-v22/e2e.sh`) PASS 52 / FAIL 0
(A-03: 인증서 한 장 폐기 → 금지 중 갱신 403·`BANNED` → 금지 유지 → 재발급 등록 뒤 해제, B-19, B-20 포함), 화면 `vite build` 통과. 전체 `smoke.sh`·`ha-smoke.sh`와 통합 스택 재설치는 돌리지 않았다(통합 스택이 떠 있어 건드리지 않았다).

## 1. 구성

```
install/                설치 패키지
  site.yaml             사이트 설정 (스펙 04 §3.2). 설치의 유일한 입력이자 브로커 설정의 원본 (§4.4). 콘솔이 한도 변경 때 고친다
  iiot-site             설치 명령 (install · render · status · logs · down · compose · edge)
  lib/edge_cli.py       v2.2 `iiot-site edge` — 콘솔 REST를 감싼 엣지 등록·관리 명령 (python3 표준 라이브러리만)
  lib/render.py         site.yaml → emqx.conf, acl.conf, .env
  templates/            emqx.conf.tmpl, acl.conf.tmpl (C06 설정의 내용은 여기에만 있다. 설치·재적용·어긋남 검사가 모두 이 템플릿을 쓴다)
  compose/compose.yaml  프로젝트 iiot-site. 프로파일 ext(C08), stubs(Kafka + 엣지 스텁)
  compose/compose.subnet.yaml   IIOT_SITE_SUBNET 을 줄 때만 덧붙는 네트워크 대역 설정
  stubs/                스텁 Kafka용 접속 패키지 틀
bridge/                 C07 사이트 브리지 (com.myiot.site.bridge)
est-proxy/              C20 인증서 등록 프록시 (com.myiot.site.est)
ext-adapter/            C08 예외 어댑터 (com.myiot.site.extadapter)
console/api/            사이트 콘솔 API + 간이 레지스트리 (com.myiot.site.console, PostgreSQL·Flyway)
console/ui/             사이트 콘솔 화면 D1–D11 (Vue 3 + Element Plus)
testkit/edge-stub/      엣지 스텁 (Sparkplug 엣지 N대, 부하 생성 겸용)
testkit/smoke/smoke.sh  단독 스모크 시험 (올리기 → 확인 → down -v)
testkit/smoke/ha-smoke.sh  v2.2 브리지 이중화(B03)·data/ack(B02) 스모크 (bridge + bridge-b, 콘솔 없이)
```

| 구성요소 | 이미지 | 컨테이너 포트 | 호스트 포트 |
|---|---|---|---|
| C06 사이트 브로커 | `emqx/emqx:5.8.3` | 8883 edge, 8884 bridge, 8885 ext, 18083 관리 | 8883, 8884, 8885, 18083 |
| C07 브리지 | `iiot/bridge:dev` | 8081 (관리 API, 헬스, 지표) | — |
| C07 두 번째 인스턴스 `bridge-b` (프로파일 `bridge-ha`, `bridge.instances: 2`) | `iiot/bridge:dev` | 8081 | — |
| C20 | `iiot/est-proxy:dev` | 8443 (EST, HTTPS), 8080 (헬스, 지표) | 8443 |
| C08 어댑터 (프로파일 `ext`) | `iiot/ext-adapter:dev` | 8082 | — |
| 콘솔 API | `iiot/site-console-api:dev` | 8080 | — |
| 콘솔 화면 | `iiot/site-console-ui:dev` | 80 | 3001 |
| 콘솔 DB | `postgres:16-alpine` | 5432 | — |
| 레지스트리 (Harbor 미러 대신) | `registry:2` | 5000 | 5000 |
| 스텁 Kafka (프로파일 `stubs`) | `apache/kafka:3.9.0` | 9092 평문 | — |
| 엣지 스텁 (프로파일 `stubs`) | `iiot/edge-stub:dev` | 8080 | — |

네트워크 별칭: 브로커 `mqtt.p03.local`, C20 `est.p03.local`, 레지스트리 `harbor.p03.local` (`site.yaml`의 `dns.*`에서 온다).

## 2. 단독 설치와 실행

```bash
# 0) 개발 PKI (한 번, 멱등)
docker compose -f shared/dev-pki/compose.yaml run --rm pki-init

# 1) 설치. --dev: 개발 설치(개발 CA·개발용 비밀값과 계정·18083/8884 호스트 게시), --stubs: Kafka·엣지 스텁 포함 (--dev 필요)
cd l35-dmz/spec04-site-stack/install
IIOT_DOCKER_LOCK=/tmp/iiot-docker.lock ./iiot-site install -f site.yaml --dev --stubs

# 2) 콘솔 http://localhost:3001  (admin/admin, operator/operator, viewer/viewer)
#    D1 설치 점검 → "전체 실행": 사전 점검 → 브로커 적용 → Kafka 연결 → PKI 연결 → Harbor 미러 → 사후 점검

# 3) 내리기
./iiot-site down -v
```

- `iiot-site install`은 `site.yaml`을 읽어 `install/.render/`에 `emqx.conf`, `acl.conf`, `api_keys`, `.env`, `conn/`를 만들고 `docker compose up -d`를 한다.
- v1.1: `-f`로 준 `site.yaml` **그 파일**을 콘솔 컨테이너에 쓰기 가능으로 붙인다 (`.env`의 `IIOT_SITE_FILE`, 컨테이너 안 `/etc/iiot-site/site.yaml`). 콘솔이 한도 변경 때 이 파일을 먼저 고치기 때문이다. `.render/site.yaml` 사본은 더 만들지 않는다. 설치 명령은 콘솔 사용자(uid 1001)가 쓸 수 있게 그 파일에 `chmod a+rw`를 한다 (개발 설치의 지름길).
- 콘솔에서 한도를 바꾼 뒤에는 `.render/emqx.conf`가 예전 값으로 남는다. 브로커 컨테이너를 다시 만들면 예전 값으로 뜨고 콘솔이 어긋남으로 알린다 → D5에서 "모두 원본대로"를 누르거나 `iiot-site install`을 다시 돌린다 (그러면 `site.yaml`의 새 값으로 다시 만든다).
- Docker의 기본 주소 풀이 바닥난 PC에서는 `IIOT_SITE_SUBNET=10.211.4.0/24 ./iiot-site install …`처럼 대역을 정해 준다 (값은 `.render/.env`에 남아 `down`에서도 쓰인다).
- `ra.mode: dev`는 `--dev` 없이 설치하면 거부된다. C20도 `IIOT_INSTALL_PROFILE=dev`가 아니면 개발 CA 모드로 뜨지 않는다 (스펙 04 §6 MUST). `--dev` 없는 설치의 나머지 규칙은 아래 "운영 설치 거부 규칙".
- compose 파일은 둘이다: `compose/compose.yaml`(운영 구성)과 `--dev`에서만 덧붙는 `compose/compose.dev.yaml`(18083·8884 호스트 게시, C20의 `ca.key`). 설치 때의 프로파일은 `.render/.env`의 `IIOT_INSTALL_PROFILE`에 남아 `status`·`down`·`compose`도 같은 구성을 쓴다. `api_keys`는 이제 `render.py`가 쓴다(내용은 같다).
- Kafka 접속 패키지(스펙 00 §6.5)는 세 가지 길로 들어온다: `site.yaml`의 `bridge.kafka.packageFile`이 가리키는 파일이 있으면 설치 때 복사, `--stubs`면 스텁 Kafka용 평문 패키지를 자동 배치, 그 외에는 콘솔 D1의 3단계에서 올린다. 브리지는 패키지가 놓일 때까지 기다리고, 바뀌면 스스로 다시 뜬다.
- 호스트 포트는 `HOST_PORT_EDGE`, `_EXT`, `_EST`, `_REGISTRY`, `_CONSOLE` 환경변수로 바꿀 수 있다. `HOST_PORT_BRIDGE`(8884)와 `HOST_PORT_DASHBOARD`(18083)는 `--dev` 설치에서만 게시된다.
- 필요한 것: docker compose v2, python3 (PyYAML은 없어도 된다).

### 운영 설치 거부 규칙 (점검 A-04, AUDIT §5.3)

`iiot-site install`·`render`를 `--dev` 없이 실행하면 운영 설치다. 아래 중 하나라도 걸리면 **사유를 항목별로 stderr에 쓰고 종료 코드 2**로 끝난다 (`.render/`를 만들거나 고치지 않는다). 규칙은 `install/lib/render.py`에 있다.

| 항목 | 규칙 |
|---|---|
| 비밀값 5개: `EMQX_DASHBOARD_PASSWORD`, `EMQX_API_SECRET`, `CONSOLE_DB_PASSWORD`, `CONSOLE_INTERNAL_TOKEN`, `BRIDGE_ADMIN_TOKEN` | `site.yaml`의 `secretsFile`(권한 0600, `KEY=VALUE`) 또는 같은 이름의 환경변수로 받는다(파일이 먼저). 없음, 개발 기본값(`dev-…`, `public` 등), 8자 미만·공백·따옴표·역슬래시 포함이면 거부 |
| `secretsFile` | 없는 파일, 일반 파일이 아님, 권한이 0600보다 넓음(그룹·기타 비트)이면 거부하고 내용을 읽지 않는다. 상대 경로는 `site.yaml` 기준 |
| 콘솔 사용자 `CONSOLE_USERS` | `secretsFile`로만 받는다(환경변수 불가). `이름:{bcrypt}해시:역할[,…]`. 평문 비밀번호, 개발 계정(`admin:admin` 등), 모르는 역할, admin 역할이 한 명도 없음, 값 없음이면 거부. 해시 만들기 예: `htpasswd -bnBC 10 "" '비밀번호' \| tr -d ':\n' \| sed 's/^\$2y/{bcrypt}$2a/'` |
| `ra.mode: dev`, `--stubs` | 거부 (개발 CA, 평문 Kafka, 개발 CA 키를 쓰는 엣지 스텁) |

통과하면: `.render/.env`를 0600으로 만들고 비밀값을 넣는다(대시보드 비밀번호는 `emqx.conf`에만), `compose.dev.yaml`을 덧붙이지 않으므로 18083·8884가 호스트에 게시되지 않고 C20에 `ca.key`가 붙지 않는다.
콘솔도 한 번 더 본다: `IIOT_INSTALL_PROFILE`이 `dev`가 아니면 평문 비밀번호 사용자가 있거나, 해시라도 비밀번호가 개발 계정 값(`admin`·`operator`·`viewer`·사용자 이름과 같은 값 등)이면 기동하지 않는다(`SecurityConfig.parseUsers`).

```
$ ./iiot-site install -f site.yaml        # --dev 없이, secretsFile 없이
[iiot-site] 운영 설치를 거부합니다 (--dev 없음). 사유 6건:
  - EMQX_DASHBOARD_PASSWORD: 값이 없습니다 — EMQX 대시보드 admin 비밀번호. site.yaml의 secretsFile(0600) 또는 환경변수로 주세요
  …
$ echo $?
2
```

남는 것(운영 설치의 한계): `emqx.conf`(대시보드 비밀번호)와 `api_keys`는 컨테이너 사용자가 읽어야 해서 0644로 남는다. `site.yaml`에 `chmod a+rw`를 하는 지름길도 그대로다. 인증서 디렉터리 기본값이 개발 PKI(`shared/dev-pki/out`)인 것은 막지 않는다(`IIOT_PKI_DIR`로 운영 인증서를 준다). PostgreSQL 비밀번호는 볼륨을 처음 만들 때만 적용된다. 운영 값으로 실제 설치·기동까지는 해 보지 않았다(`docker compose config`와 설치 도구 시험까지).

## 3. 시험

```bash
# 단위 시험 (모듈별, 컨테이너에서)
for m in bridge est-proxy ext-adapter console:api testkit:edge-stub; do
  flock /tmp/iiot-docker.lock docker build -f build-support/docker/java.Dockerfile --target test \
    --build-arg SPEC_DIR=l35-dmz/spec04-site-stack --build-arg MODULE=$m .
done

# 설치 도구의 운영 설치 거부 규칙 (docker 없이, install/.render 는 건드리지 않는다)
python3 l35-dmz/spec04-site-stack/install/tests/test_render_rules.py

# v2.2·B16 사이트 쪽 e2e (S4-24·S4-25·S4-26·S4-27): 콘솔 API·C20 이미지를 p4e2e 태그로 만든 뒤
for m in est-proxy console:api; do t=$(echo $m | sed 's/console:api/site-console-api/')
  flock /tmp/iiot-docker.lock docker build -f build-support/docker/java.Dockerfile --target runtime \
    --build-arg SPEC_DIR=l35-dmz/spec04-site-stack --build-arg MODULE=$m -t iiot/$t:p4e2e .; done
flock /tmp/iiot-docker.lock bash l35-dmz/spec04-site-stack/testkit/edge-v22/e2e.sh

# 단독 스모크 시험 (이미지가 없으면 --build)
flock /tmp/iiot-docker.lock bash l35-dmz/spec04-site-stack/testkit/smoke/smoke.sh [--build]

# v2.2 브리지 이중화·data/ack 스모크 (bridge.instances: 2, 브로커·스텁 Kafka·브리지 2개·엣지 스텁만)
flock /tmp/iiot-docker.lock bash l35-dmz/spec04-site-stack/testkit/smoke/ha-smoke.sh [--build]
```

스모크 시험은 임시 `site.yaml`(ext 켬, 라이선스 대체값)로 설치하고, 어긋남 검사 주기를 15초, 흐름 추적 자동 중지를 60초로 줄여서 돈다. "제품 대시보드에서 직접 바꾼 것"은 EMQX 관리 API(호스트 18083)를 직접 불러 흉내 낸다. Docker 주소 풀이 모자라면 `IIOT_SITE_SUBNET=10.211.4.0/24`를 앞에 붙인다.

단위 시험이 다루는 규칙

| 모듈 | 시험 |
|---|---|
| bridge | `RoutingTest`(라우팅 표, key, 헤더, lifecycle·health JSON, 하향 대상·다른 사이트 버림), `EdgeSessionsTest`(seq 순환, 누락 시 Rebirth, 엣지별 60초 제한, 세션 큐를 비운 뒤의 강제 Rebirth), `MessageTraceTest`(v1.1: 최근 200건, 최대 5대·6번째 거부, 30분 뒤 자동 중지, 머리 정보 항목만, is_historical 판정), `KafkaHealthRuleTest`(5초 offline, 10초 회복), `KafkaConnectionTest`(접속 패키지 검증, mTLS PEM 설정, 프로듀서 설정), v2.2: `DataAckAggregatorTest`(범위 병합, 1초·1,000건, 조각 jid는 전 조각 성공 + 병합 창 뒤에만, poison, 발행 실패 버림), `BackfillGovernorTest`(동시 10대, 256KB/s·1MB/s, 실시간 p95 ≥ 1초 신규 허가 중단, 허가 회수), `BirthlessDdataTest`(jid·tier 헤더, Kafka 성공 뒤 ack, BIRTH 없는 DDATA 버림·재정렬 대기 5초 뒤 Rebirth, N-1 jid 없음), `KafkaGroupLeaderElectorTest`(MockConsumer: 배정·회수·분실, 하트비트 지연 강등, failover 탈퇴·재참여, B03 컨슈머 설정) — 64개 |
| est-proxy | `EnrollServiceTest`(정상 발급과 프로파일, 401·403·409·503, 토큰 1회용, 갱신과 폐기, PKCS#7, 개발 모드 잠금, v2.2: 토큰 사용 기록(토큰 ID·IP·CSR 공개키 지문), 대체 인증서 표시, 4번째 갱신 429 + Retry-After와 창이 지난 뒤 회복, 구르는 창 규칙, 점검 A-03: 접속 금지 중 갱신 403·`BANNED` 기록·토큰 등록은 허용) |
| console:api | 점검 `AuditFixesTest`(A-04 개발·운영 콘솔 사용자 규칙, B-17 ext 소스: 검사 먼저·중지 시 계정 금지와 세션 종료·재개 시 해제, B-18 빌드 정보 버전, B-19 중복 등록 409, B-20 CSV 올리기·로그아웃 감사 기록), B16 `B16ConsoleTest`(카탈로그 스키마 읽기·스키마 없음·스키마 표, 명령 링크 탭: 드라이버 키 서명·리뷰 1인 거부·종류 불일치 3종(명령 링크 저장소의 드라이버 팩, 드라이버 저장소의 명령 링크 layer, `kind` 불일치)·번들 키 거부, S4-26 장치·경로별 오류와 스키마 없는 팩·종류 불일치 링크 거부, 게시 거부가 레지스트리 전에 멈춤, S4-27 v1 행 로드·게시 거부, 계약 벡터 `migrate/001`·`002`로 변환 미리보기·저장·변환 실패 시 저장 거부), v2.2 `EnrollPackAndDriverTest`(등록 정보 조립·site.yaml `edgeEndpoints`·raCaSha256, 등록 대기 상태, 재발급 순서(폐기 → banned 2건 → 세션 종료 → 새 등록 코드), 삭제가 인증서 폐기, ban 해제, 점검 A-03: 토큰 등록 발급만 ban 해제 조건, 가짜 미러로 드라이버 카탈로그(버전·ring·driver.yaml v2·서명: 드라이버 키 통과·번들 키 거부·무서명·native 거부), tar 읽기, S4-25 검사 6종(ring 태그로 풀기 포함)), `RegistryRulesTest`(토큰 수명 주기, 엣지 ID, 설정 검증(v2 템플릿, 1.x 필드 필드별 거부)·CSV v2, 게시 아티팩트와 서명 형식, ACL 생성, 접속 패키지 검증), `BrokerOpsRulesTest`(v1.1: 설치 템플릿에서 기대 설정 읽기, 어긋남 세 종류, ACL 규칙 비교, site.yaml 편집, 한도 값 검증, retained 허용 범위, 라이선스 경보 기준, 발행 API 차단) |
| ext-adapter | `MapperTest`, `VirtualEdgeTest`, `SpoolTest` |
| install (python) | `install/tests/test_render_rules.py`: 운영 설치 거부 규칙 12건(비밀값 없음·개발 기본값·평문 사용자·secretsFile 권한·`ra.mode: dev`·`--stubs`, 통과 시 `.env` 0600, 개발 설치는 그대로) + `iiot-site render` 종료 코드 4건 |
| edge-stub | `EdgeCoreTest`, `DevCaIssuerTest`, v2.2 `EdgeCoreJidTest`(jid 단조 증가·tier live/backfill, data/ack로 미확인 정리, N-1 모드) |

### 엣지 스텁 (`testkit/edge-stub`)

Sparkplug 엣지 N대 × 장치 M개 × 태그 T개 × 주기. NBIRTH·DBIRTH·alias·seq·bdSeq·NDEATH(Will), STATE online 대기, 재접속 뒤 `is_historical` 재전송(실시간의 5배 이하)을 스펙 00 §5대로 한다.

| 환경변수 | 기본값 | 뜻 |
|---|---|---|
| `STUB_SITE` | `HHI-D01-P03` | 그룹 ID |
| `STUB_BROKER_URL` | `mqtts://mqtt.p03.local:8883` | |
| `STUB_CERT_MODE` | `ca` | `ca`: 개발 CA 키로 엣지 인증서를 직접 발급, `dir`: `STUB_CERT_DIR/{E}/client.{crt,key}`, `est`: C20에 등록(`STUB_EST_URL`, `STUB_EST_TOKENS=E1=토큰,…`) |
| `STUB_CA_CERT`, `STUB_CA_KEY` | `/pki/ca.crt`, `/pki/ca.key` | `ca` 모드 |
| `STUB_EDGES`, `STUB_EDGE_PREFIX`, `STUB_EDGE_START` | 1, `STUB-EDGE-`, 1 | 엣지 ID `STUB-EDGE-001…` |
| `STUB_DEVICES`, `STUB_TAGS`, `STUB_PERIOD_MS` | 1, 10, 1000 | |
| `STUB_HEALTH_PERIOD_MS` | 60000 | NDATA `_sys/*` 주기 |
| `STUB_REWIND_SECONDS`, `STUB_REPLAY_FACTOR` | 10, 5 | 재전송 |
| `STUB_AUTOSTART`, `STUB_CONNECT_RATE` | true, 10 | |
| `STUB_JID` | true | v2.2 B02: DDATA에 MQTT 5 User Property `jid`(엣지별 단조 증가)·`tier`(`live`, 재전송분은 `backfill`)를 붙이고 `iiot/v1/{G}/{E}/data/ack`를 구독한다. `false` = `jid` 없는 송신자 흉내(시험용. 계약 2.0에는 N-1 엣지가 없다) |

B02 스텁의 한계: 저널이 없어 ack를 받아도 지우는 것은 메모리의 미확인 jid 목록(최대 10만 개)뿐이고, ack 시간 초과 재전송·백필 허가 속도 준수는 하지 않는다(받은 허가는 `/stub/status`의 `uplink`에 보이기만 한다). 헬스에 `journal_unsent`(버퍼 표본 수)·`journal_unacked`를 싣는다.

제어 API (컨테이너 8080): `GET /stub/status`, `POST /stub/start`, `/stub/stop`, `POST /stub/load {edges,devices,tags,periodMs}`,
`POST /stub/edges/{E}/seq-gap?skip=1`(seq 누락 주입), `POST /stub/storm`(전체 동시 재접속 + 재전송), `POST /stub/edges/{E}/probe?kind=cross-edge|dcmd|foreign-group`(ACL 확인용 발행, PUBACK 사유 코드를 돌려준다).

부하 시험 모양: `STUB_EDGES=50 STUB_DEVICES=5 STUB_TAGS=1000` (DBIRTH 하나가 256KB를 넘지 않게 장치를 나눈다). 이 PC에서는 소규모로만 확인했다.

## 4. 구현 요약

### C06 브로커 설정 (스펙 04 §4)

- 리스너 3개와 zone 3개: `ssl:edge` 8883 (mTLS, CN = 사용자명, `messages_rate`·`max_conn_rate`), `ssl:bridge` 8884 (mTLS, `max_mqueue_len` = `bridgeQueueLen`, `force_shutdown.max_heap_size` 512MB), `ssl:ext` 8885 (TLS + 내장 DB 계정, mountpoint `ext/v1/${username}/`, 64KB).
- 클라이언트 속성 (아키텍처 O12, EMQX 5.8.3에서 개발 인증서로 확인): `edge` = `cn`, `grp` = `nth(1, regex_extract(dn, 'OU=([^,]+)'))`. edge zone에서만 `edge`를 채운다.
- ACL은 파일 소스(`acl.conf`)이고 엣지 규칙은 `${client_attrs.grp}`·`${client_attrs.edge}` 자리표시자를 쓴다 (5.8.3 파일 소스에서 동작 확인). `{client_attr, …}` 주체 매처는 5.8.3에 없어서 쓰지 않았다.
- 스펙 표와 다른 점
  - 엣지 발행 규칙에 `NDEATH`를 더했다. EMQX가 Will 토픽도 ACL로 검사하기 때문이다.
  - 어댑터의 `spBv1.0/{site}/+/EXT-+/#`는 MQTT 와일드카드로 쓸 수 없다. 콘솔이 등록된 가상 엣지마다 `…/+/EXT-NAME-01`, `…/+/EXT-NAME-01/#`, `…/NCMD/EXT-NAME-01` 규칙을 만들어 넣는다 (D9에서 등록하면 자동 재적용).
  - ext 장치는 계정 이름이 `ext-`로 시작하는 것으로 구분한다 (zone별 상수 속성 표현식이 5.8.3에서 문법 오류). 콘솔이 계정을 만들 때 접두어를 강제한다.
  - 콘솔 구독에 `site-console/authz/deny`를 더했다. 콘솔이 만든 룰 엔진 규칙이 ACL 거부 이벤트를 이 토픽으로 다시 내보내고, 콘솔이 엣지별 경보로 만든다.
- 적용: 설치 때는 `emqx.conf`·`acl.conf`를 만들어 마운트한다. 실행 중에는 콘솔의 "설정 재적용"이 REST로 ACL(파일 소스 교체)을 넣고, 어긋남 검사가 찾은 차이(리스너 값, zone 값, 전역 mqtt, 권한 설정)를 모두 원본으로 맞춘다. v1.1부터 zone 값(`bridgeQueueLen`)도 `PUT /configs?mode=merge`로 실행 중에 바꾼다 (새로 만들어지는 세션부터 적용된다).

### v1.1 설정의 원본과 어긋남 검사 (스펙 04 §4.4)

- **원본은 `site.yaml`** 이다. 브로커 설정의 내용(리스너, zone, 클라이언트 속성, ACL, 한도와 그 기본값)은 `install/templates/*.tmpl`에만 적혀 있고, `{{키|기본값}}` 자리를 `site.yaml` 값으로 채운 결과가 "원본이 기대하는 설정"이다.
- **생성기는 하나로 본다.** 설치 시점의 `render.py`와 실행 중의 콘솔(`SiteConfig.render`)은 둘 다 같은 템플릿에 같은 치환 규칙을 적용할 뿐이고 설정 값을 따로 갖지 않는다. 콘솔은 채운 `emqx.conf`를 작은 HOCON 파서(`Hocon`)로 읽어 기대값을 얻고(`SiteConfig.expected()`), 적용·비교·되돌리기에 모두 그것을 쓴다. v1.0에서 Java 코드에 따로 적혀 있던 한도 기본값과 콘솔 DB의 덮어쓰기 값(`setting` 테이블의 `broker.edge*`)은 없앴다. 단위 시험이 설치 패키지의 실제 템플릿을 읽어 확인한다.
- 검사 주기는 5분(`CONSOLE_DRIFT_INTERVAL_MS`, 스모크 시험에서만 15초). 차이가 1건 이상이면 경보 `CONFIG_DRIFT`. 화면(D5)과 `GET /api/broker/diff`는 검사 주기 안의 마지막 결과를 보여 주고, `?refresh=true`나 "지금 검사"는 바로 검사한다. 되돌리기·재적용·한도 변경 뒤에는 바로 다시 검사한 결과가 들어간다.

| 차이의 종류 | 찾는 방법 | 화면의 조작 |
|---|---|---|
| 값이 다름 (`VALUE`) | 원본에 적힌 값만 비교한다 (원본이 정하지 않은 값은 브로커 기본값이라 보지 않는다) | 원본으로 되돌리기 |
| 원본에 없는 항목 (`EXTRA`) | 원본에 없는 리스너, ACL 규칙, 권한 소스 | 삭제 (남기려면 `site.yaml`·템플릿에 반영한 뒤 재적용) |
| 실제에 없는 항목 (`MISSING`) | 원본의 리스너, ACL 규칙, 권한 소스, 값이 브로커에 없음 | 재적용 |

| 대상 | 실제 값을 읽는 길 (EMQX 5.8.3에서 확인) | 되돌리는 길 |
|---|---|---|
| 리스너 3개와 기본 리스너 4개 | `GET /listeners`, `/listeners/{id}` | `PUT /listeners/{id}`(그 값만), 없으면 `POST`, 원본에 없으면 `DELETE` |
| ACL 규칙 | `GET /authorization/sources` (규칙 단위로 비교, 주석·공백은 무시, 순서도 본다) | 파일 소스를 원본 ACL로 교체 |
| 권한 소스·설정 (`no_match`, `deny_action`, 캐시) | `GET /authorization/sources`, `/authorization/settings` | `DELETE /authorization/sources/{type}`, `PUT /authorization/settings` |
| 전역 `mqtt` | `GET /configs?key=mqtt` (HOCON) | `PUT /configs?mode=merge` |
| zone (세션 큐 길이, inflight, 클라이언트 속성 이름) | **REST로는 읽을 수 없다.** 콘솔 인증서로 그 zone의 리스너(8883, 8884)에 잠깐 접속해 새 세션이 받은 값을 `GET /clients/{id}`의 `mqueue_max`·`inflight_max`·`client_attrs`로 읽는다 (client id `site-console-{site}-cfgcheck-{zone}`, 발행·구독 없음) | `PUT /configs?mode=merge` |

- 한도 변경(`PUT /api/broker/limits`, 엣지 발행·접속 한도, ext 발행 한도, 브리지 세션 큐 길이): `site.yaml`을 먼저 고치고(주석과 다른 줄은 그대로), 그다음 원본에서 달라진 경로만 브로커에 적용한다. `site.yaml`에 쓸 수 없으면 502로 끝내고 브로커는 건드리지 않는다. 브로커 적용이 실패하면 원본은 바뀐 채로 남고 어긋남으로 보인다.
- 감사 기록: 한도 변경은 `broker.edgeMessagesRate: 2000/s → 1500/s; … [브로커 ssl:edge.messages_rate: 2000/s → 1500/s]`, 되돌리기는 `항목 [조작] 실제 값 → 원본 값` 형태로 변경 전후 값을 남긴다.
- 한계는 8장에 적었다 (zone에서 보이는 값의 범위, 이미 떠 있는 세션, 경보가 스스로 닫히지 않는 것).

### v1.1 EMQX 자체 대시보드와의 관계 (스펙 04 §4.5)

| 항목 | 규칙 (운영, MUST) | 이 구현 |
|---|---|---|
| 용도 | 제품 대시보드와 관리 API는 장애 분석용으로만 쓴다 | 콘솔이 관리 API를 쓰는 유일한 자동 사용자다 |
| 접근 | 운영망의 지정 단말에서만. 계정은 admin 역할자에게만 개별 발급 | 18083은 `--dev` 설치에서만 호스트로 내놓는다(`compose.dev.yaml`). `--dev` 없는 설치는 게시하지 않고, 대시보드 비밀번호를 `secretsFile`로 받는다(개발 기본값이면 설치 거부, 점검 A-04). 개발 기본 계정 `admin/dev-emqx-admin` |
| 설정 변경 | 대시보드로 설정을 바꾸지 않는다. 변경은 사이트 콘솔로만 | 직접 바꾼 값은 5분 안에 어긋남 경보로 드러난다 |
| 긴급 변경 | 직접 바꿨다면 24시간 안에 `site.yaml`에 반영하거나 되돌린다. 그동안 경보가 유지된다 | 차이가 남아 있는 동안 검사 때마다 `CONFIG_DRIFT`가 다시 오른다 (확인 처리해도 다음 검사에서 새로 열린다). 24시간 기한은 재지 않는다 |
| 메시지 발행 | 대시보드의 발행 도구는 운영에서 쓰지 않는다. 콘솔 계정에도 발행 권한이 없다 | 콘솔의 MQTT 계정(`site-console-{site}`)은 ACL에서 구독 3개만 허용되고 나머지는 전부 거부다. 콘솔의 EMQX API Key는 설정 적용 때문에 administrator 역할이라 EMQX 쪽에서 발행 API만 막을 수는 없다 → 콘솔의 `EmqxClient`가 `/publish`로 가는 호출을 스스로 거부한다(단위 시험). 콘솔 코드에 발행 API 호출은 없다 |

콘솔 프로세스 안에서 MQTT 발행을 하는 곳은 한 군데 남아 있다: 마법사 6단계(사후 점검)의 스텁 엣지 `CHECK-EDGE-999`. 콘솔 계정이 아니라 C20에서 발급받은 **엣지 인증서**로 8883에 붙어 자기 엣지 토픽에 BIRTH·DATA를 보낸다 (스펙 §8.3 사후 점검 "스텁 엣지 1대로 BIRTH·DATA 송신"). 그리고 ACL 거부 이벤트를 `site-console/authz/deny`로 다시 내보내는 것은 브로커의 룰 엔진이다.

### C07 브리지 (스펙 04 §5)

- 8884에 `bridge-{site}`로 접속, Will(offline) → 구독 → STATE online(retain). 한 연결 동안 STATE의 timestamp는 접속 시각이다.
- 라우팅·헤더·JSON은 스펙 00 §6 그대로 (`Routing`). NDATA는 NBIRTH의 alias 표로 `_sys/*` 이름을 되찾아 health JSON을 만든다. 디코드에 실패한 raw·birth는 원본 그대로 중계한다.
- Kafka 장애 (`KafkaHealthRule`): produce가 `kafkaOfflineAfterMs` 넘게 성공하지 못하면(응답 없이 밀린 것 포함) STATE offline, 성공이 10초 이어지면 online. 실패한 레코드는 순서를 지켜 다시 보낸다 (유실 0, 중복 가능).
- seq: 엣지별 연속성 확인, 끊기면 NCMD Rebirth, 같은 엣지에 60초 안에 다시 보내지 않는다 (수동 Rebirth도 같은 제한).
- 하향: `iiot.cmd.request.{site}` → `cmd/req`, `iiot.device.shadow.desired.{site}` → `shadow/desired`(retain). PUBACK 뒤 오프셋 커밋. 대상은 Kafka 헤더(`site`·`edgeNodeId`) → 명령 JWS 페이로드의 `target` → 레코드 key 순서로 찾고, 다른 사이트면 버리고 이벤트로 남긴다.
- Kafka 접속은 접속 패키지 파일에서: `auth: mtls` → SSL + PEM(`BRIDGE_KAFKA_CERT/KEY`, 패키지의 `caCert`), `auth: plaintext` → 개발용.
- 관리 API (8081, `X-Admin-Token`): `GET /admin/status`, `/admin/edges`, `/admin/edges/{edge}`, `POST /admin/edges/{edge}/rebirth`, `POST /admin/failover`(v2.2: kafka 모드의 액티브는 202, 스탠바이·single 모드는 409), `GET /admin/events?type=&edge=`.
- v1.1 메시지 흐름 추적 (§5.3, §8.2.2): `POST · DELETE · GET /admin/edges/{edge}/trace`. 엣지별 최근 200건의 머리 정보만 메모리에 둔다 (`MessageTrace`): `ts`(수신 시각), `msgType`, `deviceId`, `seq`, `size`, `isHistorical`(메트릭에 `is_historical`이 하나라도 있으면 true), `kafka`(`PENDING`·`OK`·`DROPPED`·`NONE`·`IGNORED`), `kafkaLatencyMs`. 메트릭 이름·값과 명령 봉투(`cmd/ack`, `shadow/reported`)의 내용은 추적 코드로 넘어가지 않는다. 동시에 5대까지(6번째는 409), 켠 뒤 30분(`BRIDGE_TRACE_TTL_MS`)이 지나면 스스로 꺼지고 모은 것도 버린다. 중지해도 버린다. 디스크에 쓰지 않는다.
- v1.1에서 스펙 §5.3 표 밖으로 더한 것 두 가지: `POST /admin/edges/{edge}/rebirth?force=true`(60초 제한을 건너뛴다. 콘솔이 세션 큐를 비운 뒤에만 쓴다), `POST /admin/state/republish`(현재 STATE를 다시 발행한다. 콘솔이 이 사이트의 retained STATE를 지운 뒤 부른다).
- 지표: `iiot_bridge_mqtt_received_total`, `iiot_bridge_kafka_produced_total`, `iiot_bridge_produce_latency_seconds`, `iiot_bridge_seq_gap_total`, `iiot_bridge_state_offline_seconds_total`, `iiot_bridge_rebirth_sent_total` (+ `iiot_bridge_state_online`, `iiot_bridge_internal_queue_size`, `iiot_bridge_downlink_*`). 공통 라벨 `site`, `component`, `instance`.

### v2.2 C07 업링크 신뢰성 (B02, INTERFACES §3)

- 브리지는 원래 MQTT 5 클라이언트다. DDATA의 User Property `jid`·`tier`를 읽어 `iiot.raw.{site}` 레코드에 Kafka 헤더 `jid`·`tier`로 그대로 붙인다 (`Routing`). DBIRTH 등 다른 타입에는 붙이지 않는다.
- ack (`DataAckAggregator`): Kafka 송신 콜백이 성공한 DDATA의 jid 범위를 엣지별 확인 집합에 넣고, 1초마다 또는 한 엣지에 확인 가능한 jid가 1,000건 모이면 병합해 `iiot/v1/{G}/{E}/data/ack`(QoS 1, retain 안 함)로 보낸다.
  조각: 한 저널 행이 여러 DDATA로 나뉘면 조각마다 같은 `jid`가 붙고 브리지는 조각 수를 모른다. 그래서 jid 값마다 진행 중 조각 수를 세어, **그 jid를 단 모든 조각의 Kafka 콜백이 성공하고 마지막 조각 뒤 병합 창(1초) 동안 같은 jid가 더 오지 않았을 때만** ack한다. 조각 하나라도 버리면(BIRTH 없음, 내부 큐 가득) 그 jid는 ack하지 않고 60초 동안 기억한다. 그래서 ack는 Kafka 적재 뒤 1–2초에 나간다. 창보다 늦게 온 조각은 따로 ack될 수 있다(엣지 쪽이 조각을 연달아 보낸다는 전제). 페이로드는 계약 `DataAck` (`backfill.allowed`, `maxKBps`). 발행 실패(연결 없음·리더 아님)면 버린다 — 엣지가 시간 초과 뒤 다시 보낸다. 리더가 바뀌어도 넘기지 않는다.
- 백필 허가 (`BackfillGovernor`): 사이트 동시 10대, 엣지당 256KB/s. Kafka 발행 지연(send → acks=all) p95가 200ms 미만이면 1MB/s. 실시간 지연(브로커 수신 → Kafka 적재, `tier=live`) p95가 1초 이상이면 새 허가를 내지 않고 기존 허가는 256KB/s로 낮춘다. "백필이 필요한 엣지" = 최근 2분 안의 헬스 `_sys/journal_unsent > 0` 또는 최근 30초 안의 `tier=backfill` DDATA. 둘 다 아니면 허가를 거둔다. 창은 30초. **이 판정 기준(헬스·백필 트래픽)은 사양서에 없어 이 구현이 정했다.**
- BIRTH 없는 DDATA: 그 엣지의 NBIRTH 또는 그 장치의 DBIRTH 전이면 `jid`가 있는 DDATA는 Kafka로 보내지도 ack하지도 않는다. 재정렬 대기 5초 안에 BIRTH가 오지 않으면 Rebirth를 요청한다(기존 60초 제한 그대로, 1초 주기 점검). seq 누락의 Rebirth는 예전처럼 바로 보낸다.
- `jid`가 없는 DDATA(저널을 쓰지 않는 송신자: 예외 어댑터의 가상 엣지, `jid`를 끈 시험 스텁. 계약 2.0에는 N-1 엣지가 없다)는 예전처럼 처리한다(BIRTH 전이라도 Kafka로 보낸다. 버리면 유실). ack하지 않는다. 형식이 틀린 `jid`도 없는 것으로 본다(이벤트 `BAD_JID`).
- 지표: `iiot_bridge_data_ack_sent_total`, `iiot_bridge_backfill_granted_edges`, `iiot_bridge_ddata_without_birth_total`. `/admin/status`에 `dataAck`·`backfill` 블록.
- EMQX: ACL에 엣지 `subscribe iiot/v1/${grp}/${edge}/data/ack`, 브리지 `publish iiot/v1/{site}/+/data/ack`를 더했다. User Property는 EMQX가 MQTT 5 구독자에게 그대로 전달한다(설정 없음, `emqx.conf.tmpl`에 주석). 룰 엔진 republish는 쓰지 않는다.

### v2.2 C07 브리지 이중화 (B03, INTERFACES §4)

- `bridge.ha.mode` (`BRIDGE_HA_MODE`): `single`(기본, `AlwaysLeader`) | `kafka`(Compose 2개) | `k8s`.
  **`k8s`는 기동 시 거부한다.** 이 저장소에는 Kubernetes Lease 리더 선출 구현이 원래 없었다(`LeaderElector`는 인터페이스와 "항상 리더"뿐이었다). 인터페이스는 그대로 두어 Helm 단계에서 Lease 구현을 끼울 자리는 남겼다.
- `kafka` 모드 (`KafkaGroupLeaderElector`): 컨슈머 그룹 `bridge-{site}-leader`로 `iiot.bridge.leader.{site}`(파티션 1)를 구독하고 파티션 0을 배정받은 쪽이 액티브. `session.timeout.ms=10000`, `heartbeat.interval.ms=3000`, `max.poll.interval.ms=15000`, 배정기 `CooperativeStickyAssignor`(다시 들어온 쪽이 리더를 뺏지 않는다). 액티브가 되면 그 토픽에 `ACQUIRED` 기록을 하나 쓴다(관찰용).
- 액티브만 MQTT에 붙어 구독하고 STATE를 발행하고, 하향 그룹 `bridge-{site}`에 들어간다(스탠바이가 하향 파티션을 쥐고 멈추지 않게). 두 인스턴스 모두 Client ID `bridge-{site}`.
- 리더를 잃으면(배정 회수·분실, 하트비트가 `session − heartbeat` = 7초 넘게 끊김, failover) 즉시 MQTT를 끊는다. 정상 DISCONNECT라 Will은 나가지 않고 retained STATE는 남는다 — 새 액티브가 더 새로운 timestamp로 online을 발행하고, `cleanStart=false` 세션의 큐를 이어받는다. 확인 집합·백필 허가는 버리고, seq 기준을 비운다(다음에 액티브가 되면 첫 메시지가 기준).
- 스탠바이는 `iiot.device.birth.{site}`를 그룹 없이(assign) 처음부터 읽어 BIRTH 캐시를 채운다 (`BirthCacheWarmer`). 캐시로 채운 엣지는 Rebirth 없이 DDATA를 받는다.
- `POST /admin/failover`: 액티브가 리더 그룹에서 빠지고(202) 스탠바이가 이어받는다. 빠진 쪽은 `BRIDGE_FAILOVER_HOLD_MS`(15초) 뒤 스탠바이로 다시 들어간다.
- 설치: `site.yaml`의 `bridge.instances: 2` → `render.py`가 `BRIDGE_HA_MODE=kafka`, `iiot-site`가 프로파일 `bridge-ha`를 켜서 `bridge-b` 컨테이너가 뜬다. `--stubs`의 `kafka-init`은 리더 토픽(파티션 1, 보존 1시간)도 만든다.
- **개발 기본값은 `instances: 1`이다.** 이유: ① 브리지 하나가 컨테이너 한도 512MB(실사용 약 300MB)를 더 쓰는데 이 PC(7GB)는 여러 파트가 함께 쓴다 ② 사이트 콘솔 API가 아직 `http://bridge:8081` 하나만 보므로, 2개일 때 `bridge`가 스탠바이면 콘솔 D6·스모크 시험이 스탠바이 상태를 보여 준다 ③ 리더 토픽과 ACL이 P5 카탈로그에 들어간 뒤라야 통합 환경에서 kafka 모드가 뜬다(브리지는 그 토픽을 describe로 기다린다).
- 관리 API `/admin/status`의 `role`(`active`|`standby`)과 `ha` 블록(모드, 인스턴스, 리더 시각, 전환 횟수, BIRTH 캐시), 지표 `iiot_bridge_leader`(1/0).

### C20 인증서 등록 프록시 (스펙 04 §6, 스펙 00 §7)

- `GET /.well-known/est/cacerts`, `POST …/simpleenroll`(Bearer 1회용 토큰), `POST …/simplereenroll`(기존 인증서 mTLS, 서버는 클라이언트 인증서 "want").
- 요청 본문은 base64 DER PKCS#10(`application/pkcs10`; PEM·DER도 받는다), 응답은 base64 PKCS#7 certs-only(`application/pkcs7-mime; smime-type=certs-only`)에 발급된 인증서 1장.
- 검사: 토큰(존재·미사용·미만료·미폐기 → 아니면 401) → CSR의 CN이 토큰의 엣지와 같은지(403) → 이미 유효한 인증서(409) → 발급. CSR에 OU·SAN URI가 있으면 등록값과 같아야 하고(403), 없으면 등록값으로 채운다 (C15는 CN만 넣는다). 키는 ECDSA P-256(아니면 400). PKI에 닿지 않으면 503(`Retry-After: 300`)이고 토큰은 태우지 않는다.
- 갱신: 인증서 없음 401, 폐기된 인증서·등록 해제·ID 불일치 403.
- 점검 A-03: 접속 금지(`edge_ban`)가 걸린 엣지의 갱신은 **403**으로 거부하고 `cert_event`에 `action=reenroll, result=BANNED`로 남긴다. 그 엣지의 다른 유효 인증서로도 새 인증서를 받을 수 없다. 금지 중에도 토큰 등록(`simpleenroll`)은 된다 — 재발급으로 받은 등록 코드로 등록하는 길이다.
- 등록값·토큰·기록의 출처는 **콘솔 DB를 직접 읽고 쓴다** (`edge`, `enroll_token`, `cert`, `cert_event` 테이블. `Registry` 인터페이스 뒤에 있어 2차에 C11로 바꿀 수 있다).
- `ra.mode: dev` → `shared/dev-pki/out/ca.{crt,key}`로 서명 (Subject `OU={G}, CN={E}` 순서로 인코딩 = dev-pki와 같음, SAN URI, clientAuth, 365일. `EST_VALIDITY_OVERRIDE=PT10M`처럼 줄일 수 있다).
- `ra.mode: pki` → `POST {pkiUrl}/certificates` 로 넘긴다. 사내 PKI의 실제 API가 없어 `PkiIssuer` 주석의 작은 REST 계약을 가정했고 검증하지 못했다.

### C08 예외 어댑터 (스펙 04 §7)

- `ext/v1/#`을 영속 세션·QoS 1로 구독하고, 소스(ext 계정)마다 가상 엣지 `EXT-{이름}-01`로 다시 발행한다. 가상 엣지마다 발행용 연결을 따로 두어 NDEATH Will을 건다.
- 매핑은 콘솔에서 가져온다: `GET {EXT_CONSOLE_URL}/api/internal/ext-sources` (`X-Internal-Token`), 15초 주기.
- 디스크 버퍼는 단순화했다: 가상 엣지별 JSON lines 파일 하나, 24시간·용량 한도, fsync 없음, 재전송은 초당 건수 한도 (`Spool` 주석).
- 점검 B-17: 콘솔 D9에서 소스를 **중지**하면 ① ext 계정을 EMQX `banned`(username `ext-{이름}`)에 올려 비활성으로 만들고 ② 그 계정으로 붙어 있는 세션을 모두 끊고 ③ 가상 엣지 ACL 규칙을 뺀다. 계정과 비밀번호는 지우지 않는다(EMQX 내장 DB 사용자에는 사용 중지 값이 없다). **재개**하면 금지를 풀고 규칙을 다시 넣는다. 삭제는 세션을 끊고 금지 항목도 지운다. 변경 요청의 입력 검사(비밀번호 8자 등)는 DB·브로커를 건드리기 전에 한다 — 400이면 아무것도 바뀌지 않는다. 금지 등록이 브로커 장애로 실패하면 감사 기록 detail의 `accountDisabled=false`로만 알린다(ACL 규칙은 빠진다).

### 사이트 콘솔 (스펙 04 §8)

- 인증: 설정 파일 사용자와 세션 로그인. 역할 `viewer` < `operator` < `admin`. 읽기는 viewer, 변경은 화면별 최소 역할. 사용자는 환경변수 `CONSOLE_USERS`(`이름:비밀번호:역할[,…]`)로 들어온다: 개발 설치는 평문 개발 계정 3개, 운영 설치는 `{bcrypt}` 해시만(점검 A-04).
- 세션 쿠키와 CSRF (OIDC 전환 B07 때 같이 정할 것): 지금은 `JSESSIONID` 쿠키(HttpOnly, `Secure`·`SameSite` 지정 없음, 8시간)로 인증하고 **CSRF 보호를 꺼 두었다**(`SecurityConfig`의 `csrf.disable()`). 화면과 API가 같은 출처(nginx의 `/api` 프록시)이고 CORS를 열지 않았으며 변경 요청이 모두 JSON 본문이라 지금 구성에서는 버틴다. OIDC로 바꾸면 IdP 리다이렉트가 끼므로 ① 쿠키에 `Secure`와 `SameSite=Lax`(리다이렉트 복귀에 필요, `Strict`면 로그인 뒤 세션이 안 붙는다)를 명시하고 ② CSRF 토큰을 켜고(쿠키 → `X-XSRF-TOKEN` 헤더, 화면 `api.ts`와 `iiot-site edge` CLI가 함께 바뀐다) ③ 로그아웃을 IdP 로그아웃과 잇는다. CLI는 세션 쿠키 파일 대신 장치 코드 흐름이 필요하다.
- 감사: `/api/**`의 GET이 아닌 요청을 필터가 모두 기록한다 (거부된 시도도 FAIL로). 로그인(`LOGIN`)과 로그아웃(`LOGOUT`, 점검 B-20)은 `AuthController`가 기록한다. CSV 올리기(`…/config/import-csv`)는 저장하지 않지만 기록한다(점검 B-20). 기록하지 않는 것은 `POST …/config/validate` 하나다 — 상태를 바꾸지 않는 검사다.
- 구성요소 버전(D1·D2, 점검 B-18): 콘솔은 자기 jar의 빌드 정보(`META-INF/build-info.properties`), 브리지·C20·예외 어댑터는 각자의 `/actuator/info`의 `build.version`에서 읽는다(5분 캐시). P4 모듈 버전은 `build.gradle.kts`의 `version = "2.0.0"` 한 곳이다. 빌드 정보가 없는 옛 이미지는 `-`로 보인다. 브로커·DB 버전은 전처럼 제품이 알려 주는 값이다.
- 엣지 등록 `POST /api/edges`: 이미 등록된 ID면 **409**(점검 B-19, 전에는 400). 형식 오류는 400 그대로다.
- 간이 레지스트리: 엣지 등록(`{부서}-EDGE-{3자리}`), 토큰(1회용·24시간, SHA-256 해시만 저장, 원문은 엣지가 등록 코드를 낼 때 C20이 등록 정보에 넣어 한 번만 준다), 엣지 설정 편집·검증(`EdgeConfigValidator` + 사이트·엣지 일치)·CSV 올리기, 게시(CONVENTIONS §8 형식을 Java로: `iiot/edge-config/{엣지 소문자}:current` + `sha256-<hex>.sig`), JSON 내보내기.
- 마법사 6단계는 단계별 결과와 항목별 원인을 DB에 남기고, 단계별 재실행과 "실패 단계부터" 실행을 한다. 사후 점검은 콘솔 안의 스텁 엣지 1대(`CHECK-EDGE-999`)가 등록 → 토큰 → EST 발급 → 8883 접속 → STATE 확인 → BIRTH·DATA → 브리지의 Kafka ack 확인까지 한다.
- 경보: 브리지 세션 큐 50% 초과, 큐 드롭, 인증 실패 분당 10회 초과, ACL 거부(엣지별), STATE offline, 브리지 불통, 인증서 만료 30일 이내. v1.1: 설정 어긋남 1건 이상(`CONFIG_DRIFT`), 라이선스 만료 30일 전부터(`LICENSE_EXPIRY`), 접속 수가 라이선스 한도의 80% 초과(`CONN_LIMIT`).

### v1.1 브로커 운영 조작과 화면 (스펙 04 §8.2, §8.2.1, §8.2.2)

| 화면 | 더한 것 |
|---|---|
| D1 설치 점검 | 브로커 라이선스 만료일 (구성요소 버전 아래, 그리고 구성요소 표의 브로커 줄) |
| D3 엣지 상세 | 최근 메시지 흐름 표, 추적 시작·중지 (operator) |
| D5 브로커 | 설정 어긋남 목록과 항목별 되돌리기·삭제·재적용, "모두 원본대로", 버전·라이선스(만료일, 접속 수 한도 대비 사용률), retained 메시지 목록과 삭제, 클라이언트 표의 "세션 큐 비우기"(브리지·어댑터 세션만), 한도 변경에 ext 발행 한도와 브리지 세션 큐 길이 |

| 조작 | 대상 | 조건 | 결과 |
|---|---|---|---|
| retained 조회 | `spBv1.0/STATE/#`, `iiot/v1/+/+/shadow/#` | viewer 이상 | 토픽, 크기, 저장 시각, 내용(JSON이면 JSON, 아니면 글자·base64) |
| retained 삭제 | 위 두 범위만. 그 밖은 400으로 거부 | admin, 사유 필수 | 지우기 전 내용을 감사 기록의 detail에 남긴다. 이 사이트 브리지의 STATE를 지웠으면 브리지에 재발행을 시키고 다시 생겼는지 응답(`stateRepublished`)으로 알린다 |
| 세션 큐 비우기 | `bridge-{site}`, `ext-adapter-{site}…` 세션만 | admin, 사유 필수, 두 번에 걸쳐 | 1) `{"reason"}` → 버려질 건수(`queued` + `inflight`)와 `confirmToken`(2분), 아무것도 지우지 않음 2) `{"reason","confirm"}` → 실행, 온라인 엣지 전체에 Rebirth |

- 라이선스: EMQX Enterprise의 `GET /license`(`expiry_at`, `max_connections`)를 읽는다. 개발의 오픈소스 EMQX는 이 API가 없어(404) 에디션을 "오픈소스 (라이선스 없음)"으로 보여 주고 경보도 내지 않는다. 경보 규칙을 시험할 수 있게 `site.yaml`에 `broker.licenseOverride: { expiresAt: "YYYY-MM-DD", maxConnections: N }`을 주면 그 값으로 규칙을 돌린다 (실제 라이선스가 있으면 무시).

콘솔이 하지 않는 것 (스펙 04 §8.2)

| 하지 않는 것 | 이유 |
|---|---|
| 토픽 생성 | MQTT는 토픽을 만들 필요가 없다 |
| 엣지별 ACL 편집 | 인증서 값을 쓰는 패턴 규칙이라 엣지가 늘어도 고치지 않는다. 개별 규칙은 어긋남으로 표시된다 |
| 메시지 발행 | 콘솔 계정은 읽기 전용 구독만 한다. 명령은 서명 경로(C10 → C04)로만 내려간다 |
| 메트릭 값 해석 | 헬스와 저널 상태는 브리지 관리 API에서 받는다 |
- OpenAPI: `/api/openapi`, `/api/docs` (Springdoc).

콘솔 API

| 메서드 | 경로 | 최소 역할 |
|---|---|---|
| POST · POST · GET | `/api/auth/login`, `/api/auth/logout`, `/api/auth/me` | — |
| GET | `/api/overview` | viewer |
| GET | `/api/edges`, `/api/edges/{edge}`, `/api/edges/{edge}/config`, `/api/tokens` | viewer |
| POST · PUT | `/api/edges`, `/api/edges/{edge}` | operator |
| DELETE | `/api/edges/{edge}` (v2.2: 살아 있는 인증서 폐기 + 접속 금지 뒤 삭제) | admin |
| DELETE | `/api/edges/{edge}/tokens/{id}`, `/api/tokens/{id}` — 토큰 무효화 (토큰 수동 발급 `POST /api/edges/{edge}/tokens`는 2027-01-02에 없앰. 토큰은 엣지가 등록 코드를 낼 때 C20이 만든다) | operator |
| PUT | `/api/edges/{edge}/config` | operator |
| POST | `/api/edges/{edge}/config/validate`, `/config/import-csv`, `/config/publish` | operator |
| POST | **B16** `/api/edges/{edge}/config/migrate[?apply=true]` (본문 `{yaml}` 선택) — iiot/v1 → v2 미리보기·저장 | operator |
| POST | `/api/edges/{edge}/rebirth`, `/api/edges/{edge}/disconnect` | operator |
| POST · DELETE | `/api/edges/{edge}/code` — 등록 코드(8자 임시 번호) 발급: `{id, edgeNodeId, code, site, command, reenrollCommand, expiresAt}`. `/api/edges/{edge}/codes/{id}` — 무효화. 이력은 `GET /api/edges/{edge}`의 `codes` | operator |
| POST | **v2.2** `/api/edges/{edge}/reissue` — 유효 인증서 폐기 + 새 등록 코드 (본문 = `/code` 응답 + `revoked`, 헤더 `X-Revoked-Serials`) | operator |
| POST | **v2.2** `/api/edges/{edge}/revoke` `{reason}` — 엣지의 인증서 전부 폐기 + 세션 종료·접속 금지 | operator |
| GET | **v2.2** `/api/drivers[?refresh=true]`, `/api/drivers/{name}` — D11 수집 드라이버 (B16: 스키마 표·종류 검사) | viewer |
| GET | **B16** `/api/cmdlinks[?refresh=true]`, `/api/cmdlinks/{name}` — D11 명령 링크 | viewer |
| GET | `/api/registry/export` | operator |
| GET | `/api/broker/listeners`, `/metrics`, `/clients`, `/acl-denials`, `/config` | viewer |
| PUT · POST | `/api/broker/limits`, `/api/broker/apply` | admin |
| GET | **v1.1** `/api/broker/diff[?refresh=true]` — 원본과 실제 설정의 차이 | viewer |
| POST | **v1.1** `/api/broker/diff/revert` `{"ids":[…]}` 또는 `{"all":true}` — 차이를 원본대로 | admin |
| PUT | **v1.1** `/api/broker/limits` `{edgeMessagesRate, edgeMaxConnRate, extMessagesRate, bridgeQueueLen}` (보낸 것만) — 원본을 먼저 고친 뒤 적용 | admin |
| GET | **v1.1** `/api/broker/retained` — 허용 범위의 retained 메시지 | viewer |
| DELETE | **v1.1** `/api/broker/retained?topic=&reason=` (본문 `{topic, reason}`도 받는다) | admin |
| POST | **v1.1** `/api/broker/sessions/{clientId}/purge` `{reason[, confirm]}` | admin |
| GET | **v1.1** `/api/broker/license` — 버전, 라이선스 만료일, 접속 수 한도와 사용량 | viewer |
| POST · DELETE | **v1.1** `/api/edges/{edge}/trace` — 추적 시작(30분)·중지. 6번째 엣지는 409 | operator |
| GET | **v1.1** `/api/edges/{edge}/trace` — 최근 200건의 머리 정보 | viewer |
| GET | `/api/bridge/status`, `/api/bridge/events?type=` | viewer |
| POST | `/api/bridge/failover` | admin |
| GET | `/api/certs` | viewer |
| POST | `/api/certs/{serial}/revoke` | operator |
| GET · POST | `/api/deploy`, `/api/deploy/sync` | viewer · operator |
| GET | `/api/ext/sources`, `/api/ext/status` | viewer |
| POST · PUT · DELETE | `/api/ext/sources`, `/api/ext/sources/{name}` | admin |
| GET · POST | `/api/alerts?open=`, `/api/alerts/{id}/ack` | viewer · operator |
| GET | `/api/audit?limit=&actor=&action=` | viewer |
| GET | `/api/wizard`, `/api/kafka/package` | viewer |
| POST | `/api/preflight/run`, `/api/postflight/run`, `/api/wizard/run`, `/api/wizard/steps/{step}/run`, `/api/kafka/package` | admin |
| GET | `/api/internal/ext-sources` (`X-Internal-Token`, 어댑터 전용) | — |

### v2.2 엣지 등록·폐기 (B14 (2)(4)(6), INTERFACES §5)

| 기능 | 구현 |
|---|---|
| 등록 코드 `POST /api/edges/{edge}/code` (operator) → C20 `POST /.well-known/iiot/enroll-pack` | 콘솔이 8자 코드(글자 31종, 0·O·1·I·L 제외)를 내고 `enroll_code`(V3)에 코드 해시와 **토큰이 빠진 등록 정보**를 저장한다 (엣지당 유효 1개, 유효기간 = 토큰과 같음). 엣지가 C20에 `{"code":"…"}`를 내면 C20(`EnrollCodes`)이 1회용 토큰을 새로 만들어(이전 미사용 토큰 무효) 등록 정보(계약 `EnrollPack` JSON)에 넣어 준다. 이 JSON은 에이전트가 메모리에서만 쓰고 사람 손을 거치지 않는다. 엣지 등록 방법은 이것 하나다. 코드는 인증서가 발급되면 닫히고(`EnrollService` → `closeCodes`) 그 전에는 5번까지 다시 낼 수 있다. 401 틀림·만료·사용됨·무효·상한, 403 엣지 없음·비활성, 409 이미 유효한 인증서, 429 틀린 코드 10분에 10번(출발지 주소별, 인스턴스 메모리). 교환은 `cert_event`에 `action=code`로 남는다. 응답의 `site`는 RA 이름(또는 `edgeEndpoints.hosts`의 그 IP) |
| 등록 정보의 값 (엣지가 코드를 내고 받는 `EnrollPack`) | 사람이 받아 옮기던 등록 꾸러미 `POST /api/edges/{edge}/pack`과 토큰 수동 발급 `POST /api/edges/{edge}/tokens`는 2027-01-02에 없앴다. `registry`·`ra`는 `site.yaml`의 최상위 `edgeEndpoints.registry`·`edgeEndpoints.ra`(개발 기본 `harbor.p03.local:5000`, `https://est.p03.local:8443`), 없으면 `REGISTRY_REF_HOST`·`EST_URL`. `hosts`는 `edgeEndpoints.hosts`가 있을 때만 넣는다. `raCaSha256` = `CONSOLE_RA_CA_CERT`(기본 `/certs/ca.crt` = C20 서버 인증서를 발급한 개발 CA) DER의 SHA-256 hex. `site`가 문자열이라 사양의 `site.hosts`를 그대로 둘 수 없어 `edgeEndpoints` 아래에 뒀다 |
| 재발급 `POST /api/edges/{edge}/reissue` (operator) | 폐기되지 않은 인증서 전부 폐기 → 브로커 반영(아래) → 새 등록 코드. 본문은 등록 코드 응답(`id`·`edgeNodeId`·`code`·`site`·`command`·`reenrollCommand`·`expiresAt`)에 `revoked`를 더한 것, 폐기한 일련번호는 `X-Revoked-Serials` 헤더로도 나간다. 엣지는 그 코드로 `sudo iiot-agent reenroll --site 주소`(로컬 등록이 없으면 `enroll`)를 실행한다. 그래서 로컬 인증서가 없는 엣지도 409 없이 받는다. 등록 정보를 못 만들 상황(CA 파일 없음)이면 폐기 전에 멈춘다 |
| 엣지 폐기 `POST /api/edges/{edge}/revoke` `{reason}` (operator) | 사양 표의 `POST /api/certs/{serial}/revoke`를 엣지 단위로 묶은 것 (`iiot-site edge revoke`가 쓴다). 등록은 남는다 |
| 삭제 `DELETE /api/edges/{edge}` (admin) | **I-22 답: 이제 삭제가 인증서를 폐기한다.** 살아 있는 인증서 폐기 + 브로커 반영 뒤 등록 삭제. 같은 ID로 다시 등록하면 409 없이 발급된다 |
| 폐기의 브로커 반영 (개발 대체, B04) | 모든 폐기 경로(인증서 단위·엣지 단위·재발급·삭제)가 ① EMQX `DELETE /clients/edge-{E}` ② `POST /banned`에 clientid `edge-{E}`와 username `{E}`(인증서 CN = `peer_cert_as_username`) ③ 콘솔 DB `edge_ban`에 표시. 점검 A-03: ban 이후 그 엣지 ID로 **토큰 등록(`simpleenroll`, `cert_event.action = enroll`)**으로 발급된 인증서가 있고 그 인증서가 살아 있을 때만 콘솔이 3초 주기(`console.unban-interval-ms`)로 ban을 푼다. 갱신(`reenroll`) 발급은 해제 조건이 아니고, C20이 금지 중인 엣지의 갱신을 403(`BANNED`)으로 거부한다. 즉 금지는 운영자의 재발급(새 등록 코드)으로만 풀린다. 인증서 한 장 폐기(D7)도 지금처럼 엣지 금지를 건다 — 그 뒤에는 재발급이 필요하다 |
| 등록 대기 (B14 (6)) | `GET /api/edges` 행에 `enrollState`(`NONE`·`PENDING`·`EXPIRING`(4시간 이내 만료)·`USED`·`EXPIRED`·`REVOKED`), `tokenExpiresAt`, `tokenUsedAt`, `brokerBanned`. D4 목록의 "등록 대기" 열 |
| C20 갱신 횟수 제한 | 엣지당 `simplereenroll` **성공**이 최근 1시간(구르는 창)에 3회면 4번째는 429 + `Retry-After`(가장 오래된 성공이 창에서 빠질 때까지 초). 횟수는 `cert_event`(reenroll OK)에서 세므로 재시작해도 이어지고, 거부된 요청은 세지 않는다. 검사는 인증서·폐기·ID 확인 뒤, 발급 전 |
| C20 토큰 사용 기록 | `cert_event`에 `token_id`, `key_fp`(CSR 공개키 SubjectPublicKeyInfo DER의 SHA-256 hex), 기존 `remote_addr`(출발지 IP), 시각. 거부된 시도도 토큰·CSR을 읽은 데까지 남긴다 |
| C20 대체 인증서 | 갱신 성공 시 이전 인증서에 `cert.replaced_by`·`replaced_at`, `cert_event`에 `action=replace`(`serial`=새 것, `replaced_serial`=이전 것). 폐기는 하지 않는다 (B14 (9): 폐기 반영이 되면 폐기 목록 대상) |
| DB | Flyway `V2__v22_enroll_pack_ban.sql` (`cert_event` 3열, `cert` 2열, `edge_ban`). C20은 `Registry` 인터페이스(`recordEvent(Event)`, `markReplaced`, `successTimes`)로 쓴다 |

### 팩 카탈로그 D11 (B05, B16-8, INTERFACES-v2.3 §3·§7)

- `GET /api/drivers[?refresh=true]`, `/api/drivers/{name}`, `GET /api/cmdlinks[?refresh=true]`, `/api/cmdlinks/{name}` (viewer). 미러(`REGISTRY_URL`)를 OCI Distribution API로 한 번 읽어(`/v2/_catalog`, 페이지 따라감) `iiot/edge-driver/*`(수집 드라이버)와 `iiot/edge-cmdlink/*`(명령 링크)를 나눈다 → `tags/list` → semver 태그마다 manifest(`artifactType`·layer 미디어 타입) → layer 블롭(다이제스트 확인) → tar.gz 안의 `driver.yaml`/`cmdlink.yaml`(`./` 접두어 허용)과 `schema/connector.schema.json`. 매니페스트는 계약 `DriverManifestValidator`/`CommandLinkManifestValidator`(명령 링크는 `review.reviewers ≥ 2`)와 태그·version 일치로 검사한다. ring 태그는 가리키는 다이제스트로 버전에 묶는다.
- 종류·저장소 검사: 드라이버 저장소에 명령 링크 `artifactType`·layer 미디어 타입·`cmdlink.yaml`·`kind: EdgeCommandLink`가 있거나 그 반대면 "종류 불일치"로 그 버전은 쓸 수 없고 D11에 무효로 보인다.
- 서명: `OciPublisher.verify`(simple signing payload의 다이제스트 + ECDSA P-256), 키는 `CONSOLE_DRIVER_TRUST_DIR`(기본 `/trust`)의 `driver-sign-*.pub`뿐 — 명령 링크도 같은 키(D-7). 번들 키(cosign)로 서명한 팩은 "서명 없음"(S3-20과 같은 규칙). `signedBy`를 보여 준다.
- 스키마(D-4): `ConnectorSchema.parse`(프로파일 v1). 없거나 프로파일 밖이면 `schemaError`로 보이고, 그 버전을 쓰는 설정은 게시되지 않는다. 상세 화면의 스키마 표(필드 경로·타입·필수·허용 값·패턴·범위·설명)는 `SchemaTable`이 스키마에서 펼친다(`tags[].addr`, anyOf·oneOf 분기 표시).
- 쓰는 엣지: 저장된 설정의 `drivers[]`/`commandLinks[]`와 그 팩을 쓰는 장치 수. 아직 변환하지 않은 `iiot/v1` 설정은 "v1 (변환 필요)"로 표시한다(드라이버는 옛 `drivers[]`·`conn-*`에서 읽음, 안내용). 미러에 없지만 설정이 쓰는 이름도 행으로 보인다(무효). 내장 드라이버 특별 취급(`BUILTIN_DRIVERS`)은 없앴다.
- 캐시 30초(`CONSOLE_DRIVER_CACHE_MS`).

### 엣지 설정 검증·게시 (계약 2.0, B16-1·B16-2·B16-8)

- 검사: `EdgeConfigValidator.check(yaml, edge, catalog)` — 구조(옛 필드·알 수 없는 필드·`iiot/v1`·`conn-*` 거부, 필드별 사유) → 공통 검사 → 팩 스키마. 콘솔은 여기에 "groupId = 이 사이트"를 더한다.
- catalog (`DriverService.resolve`): 설정의 `drivers`·`commandLinks`마다 `version`이 있으면 그 태그, 없으면 설정 `ring`(없으면 엣지 등록 ring)의 태그가 가리키는 버전. 그 버전이 서명·매니페스트·종류 검사를 통과했을 때만 넣는다. 못 풀면(미러에 없음, ring 태그 없음, 버전 없음, 쓸 수 없음, 스키마 프로파일 위반) 계약 검증기의 `not in catalog`/`pack has no schema` 뒤에 콘솔이 한국어 사유를 덧붙인다.
- 응답 `Validation{valid, errors, needsMigration, issues[]}`: `issues`는 오류를 `scope`(`devices[PLC-07]`, `drivers[x]`, `commandLinks[x]`, `config`)·`path`(`params.unitId`, `tags[weld/current].addr`, `command.base`)·`message`로 나눈 것 (S4-26). 화면·CLI가 장치·경로별로 묶어 보여 준다.
- `publish`는 미러를 **반드시** 다시 읽는다(못 읽으면 게시하지 않음). `iiot/v1`이면 검사 전에 "2.0으로 변환" 안내로 거부한다. 검증·저장은 미러에 닿으면 같은 검사, 닿지 않으면 팩 쪽 검사 없이 한다.
- 변환 (S4-27, INTERFACES-v2.3 §8): `POST /api/edges/{edge}/config/migrate` = 계약 `EdgeConfigMigrator.v1ToV2`. 응답 `{changed, yaml, problems, validation, applied}`. `apply=true`는 변환 실패(`problems`)가 없을 때만 저장한다(게시는 따로). 변환 실패가 있으면 화면은 "편집기로 가져오기"로 결과를 편집기에 넣어 사람이 고친 뒤 보통 저장한다. DB의 기존 v1 행은 그대로 읽히고 `GET …/config`의 `needsMigration=true`로 안내한다.
- 시작 템플릿·CSV는 v2를 낸다: CSV 머리글 `deviceId,connector,endpoint,scanIntervalMs,tag,addr,type,engUnit` (+ `params.{키}`·`tagParams.{키}`, connector가 drivers에 없으면 더함). 1.x 열(`nodeId`·`address`·`words`·`field`)은 거부한다. modbus `host:port` 특별 처리는 없앴다.
- 편집기: 수집 드라이버·명령 링크 표(카탈로그에서 고르기, 버전 고정 또는 ring 따름, 게시 검사에 쓸 버전과 스키마 유무 표시), 장치 표의 `params`(JSON 한 줄)·태그 `addr`·`params`, 장치별 "명령 받음" + `command.link`(commandLinks 중 선택)·`base`·`params`. 명령 링크를 고르면 `profiles`에 `cmd`를 더한다. `iiot/v1` 설정에는 변환 배너·버튼을 띄우고 게시·CSV·표 편집을 막는다.

### v2.2 `iiot-site edge` (B14 (4), S4-24)

```bash
cd install
export IIOT_SITE_USER=operator IIOT_SITE_PASSWORD=operator      # 또는 ~/.config/iiot-site/cli.conf, 없으면 물어본다
./iiot-site edge add WELD-EDGE-012 --ring ring-25 --org 용접
./iiot-site edge config put WELD-EDGE-012 -f edge-config.yaml   # 검증 결과도 출력 (틀리면 종료 1, 저장은 됨)
./iiot-site edge validate WELD-EDGE-012 [-f FILE]               # = edge config validate
./iiot-site edge publish WELD-EDGE-012                          # = edge config publish
./iiot-site edge config migrate WELD-EDGE-012 [-o v2.yaml]      # B16: iiot/v1 → v2 미리보기 (변환 실패가 있으면 종료 1)
./iiot-site edge config migrate WELD-EDGE-012 --apply           # 변환 실패가 없을 때 저장 (게시는 따로)
./iiot-site cmdlink list | show xgt [--json]                    # B16: 명령 링크 카탈로그 (= edge cmdlink …). 수집 드라이버는 edge driver list|show
./iiot-site edge code WELD-EDGE-012                             # 등록 코드(8자) + 엣지에서 실행할 명령 (sudo iiot-agent enroll --site …)
./iiot-site edge list | show WELD-EDGE-012 [--json]
./iiot-site edge revoke WELD-EDGE-012 [--reason …]
./iiot-site edge reissue WELD-EDGE-012                          # 폐기 + 새 등록 코드 → 엣지에서 sudo iiot-agent reenroll --site 주소
./iiot-site edge login --user admin; ./iiot-site edge remove WELD-EDGE-012 [--yes]
```

- 콘솔 REST(`IIOT_SITE_CONSOLE`, 기본 `http://localhost:3001` = 화면의 `/api` 프록시)를 부른다. 로그인 세션 쿠키는 `~/.config/iiot-site/session.cookies`(600)에 두고, 401이면 설정된 사용자로 다시 로그인한다. 역할은 콘솔이 판정한다(변경 operator, remove admin) — 403이면 종료 3과 필요한 역할을 알려 준다. 감사 기록은 콘솔 필터가 남긴다.
- `--qr`(사양 표)과 운영 OIDC 장치 코드 흐름은 하지 않았다. `edge pack`과 `reissue -o`는 2027-01-02에 없앴다.

## 5. 다른 파트가 기대는 접점

| 상대 | 접점 |
|---|---|
| 엣지 (P2, P3) | 브로커 `mqtts://mqtt.p03.local:8883` (mTLS, 인증서 `CN={E}, OU={G}`). STATE `spBv1.0/STATE/bridge-{G}` QoS 1 retain `{"online":true,"timestamp":…}`. ACL은 위 "C06" 절. 거부된 QoS 1 발행은 PUBACK 135, 거부된 구독은 SUBACK 135 (`deny_action = ignore`, 연결은 유지) |
| 엣지 (P2) | EST `https://est.p03.local:8443/.well-known/est/…` (서버 인증서 `shared/dev-pki/out/est`, 개발 CA) |
| 엣지 (P2) | 레지스트리 `harbor.p03.local:5000` (평문 HTTP): `iiot/edge-config/{엣지 소문자}:current`와 서명 태그. 공통 번들 `iiot/edge-bundle:{ring}`은 P3 CI나 `bundlectl`이 올린다 |
| 엣지 (P2), 통합 (`integration/edges.sh`) | 등록 코드 `POST /api/edges/{edge}/code` (operator 이상, 세션 쿠키) → 200, `code`·`site`. 엣지가 C20 `POST /.well-known/iiot/enroll-pack`에 코드를 내면 본문 = 계약 `EnrollPack` JSON (`hosts`는 있을 때만). `registry`는 포트 포함(`harbor.p03.local:5000`), `ra` = `https://est.p03.local:8443`, `raCaSha256` = 개발 CA DER SHA-256. C20 `simplereenroll` 4번째(1시간 안) → 429 + `Retry-After`. 엣지 삭제·재발급·폐기 → 브로커 세션 종료 + `banned`, 새 인증서 발급 뒤 3초 안에 해제 |
| Kafka (P5) | 접속 패키지 JSON을 콘솔 D1의 3단계(`POST /api/kafka/package`)로 가져온다. 브리지 주체는 `bridge-{site}`(인증서 CN), 컨슈머 그룹 `bridge-{site}`, 토픽은 미리 만들어져 있어야 한다 (브리지는 토픽을 만들지 않고 describe로 기다린다) |
| Kafka (P5), v2.2 | `iiot.raw.{site}` DDATA에 헤더 `jid`·`tier`. 이중화(kafka 모드)에는 토픽 `iiot.bridge.leader.{site}`(파티션 1)와 `bridge-{site}`의 그 토픽 Read·Write·Describe, 그룹 `bridge-{site}-leader` Read, 그리고 스탠바이 BIRTH 캐시용으로 `iiot.device.birth.{site}` **Read** (그룹 없이 assign으로 읽는다) |
| 엣지 (P3), v2.2 | DDATA의 MQTT 5 User Property `jid`·`tier`, `iiot/v1/{G}/{E}/data/ack` 구독 (ACL 허용됨) |

통합에서 바꿔 끼울 것: `--stubs` 없이 설치하고, 접속 패키지(`auth: mtls`, `kafka-d01.hhi.local:9093`)를 올린다. 브리지 컨테이너가 Kafka의 DNS 이름을 풀 수 있게 네트워크를 붙인다.

## 6. 수용 기준

"확인"은 2026-12-01에 `testkit/smoke/smoke.sh`를 단독 스택(스텁 Kafka, 엣지 스텁 2대 × 장치 2 × 태그 20, 어댑터 포함)으로 돌린 결과다 (PASS 120, FAIL 0, 올리기부터 `down -v`까지 약 4분. v1.0의 확인 45개는 그대로 들어 있고 v1.1 확인 75개를 더했다). S4-01–16의 숫자는 v1.0 때(2026-11-30) 적은 것이고, 이번에도 같은 확인이 모두 통과했다.

| # | 시험 | 구현 | 확인 |
|---|---|---|---|
| S4-01 | Compose 설치 후 마법사 | 예 | 확인. 이미지가 있는 상태에서 설치부터 마법사 끝까지 44초, 6단계 중 실패 0 (PKI는 개발 CA라 경고, 미러는 링 태그가 없어 경고) |
| S4-02 | Sparkplug TCK host profile, 라우팅·헤더 | 라우팅·헤더만 | 라우팅·헤더는 단위 시험과 Kafka 레코드로 확인. TCK는 돌리지 않았다 |
| S4-03 | 다른 엣지 토픽에 발행 | 예 | 확인. PUBACK 거부, 콘솔에 ACL 거부 목록과 `ACL_DENY` 경보 |
| S4-04 | DCMD 발행 | 예 | 확인. 거부 |
| S4-05 | 브리지 액티브 강제 종료 | Compose(kafka 모드)만. Kubernetes Lease는 아니오 | v2.2 `ha-smoke.sh`로 확인(2026-12-31, PASS 19 / FAIL 0, 151초): 액티브 `docker kill -s KILL` 뒤 14.4초(1차 실행 12.0초)에 다른 인스턴스가 액티브·STATE online, 엣지는 전환 뒤에도 data/ack 수신, 재시작한 쪽은 스탠바이로 합류, `POST /admin/failover` 202(스탠바이에는 409) 뒤 7.7초에 전환, 0.5초 간격 관측에서 이중 액티브 0회. 엣지의 `HOLD → REPLAY`와 "B02 적용 시 유실 0"은 레코드 수로 맞춰 보지 않았다 |
| S4-06 | Kafka 연결 차단 | 예 | 확인(스텁 Kafka를 pause). 5.9초에 STATE offline(0.5초 폴링 포함), 재개 10.6초 뒤 online, 브리지 큐 드롭 0. "유실 0"을 레코드 수로 맞춰 보지는 않았다 |
| S4-07 | seq 누락 주입 | 예 | 확인. 누락 2회에 Rebirth 1회 |
| S4-08 | BIRTH 수신 | 예 | 확인. NBIRTH는 `iiot.device.birth`·lifecycle, DBIRTH는 `iiot.raw`·`iiot.device.birth`·lifecycle |
| S4-09 | 50대 × 5,000태그 × 1초 | 도구만 | 미확인 |
| S4-10 | 50대 동시 재접속과 5배 재전송 | 도구만 (`/stub/storm`) | 미확인 |
| S4-11 | 등록: 정상·만료·ID 불일치 | 예 | 확인. 200 / 401 / 403 (+ 재사용 401, 유효 인증서 있음 409), curl + openssl |
| S4-12 | 폐기된 인증서로 갱신 | 예 | 확인. 403 |
| S4-13 | 등록 → 토큰 → 게시 → C15 등록 | 사이트 쪽만 | 등록·토큰·게시와 서명 태그까지 확인, `iiot/bundlectl:dev verify`도 통과. 실제 C15와는 붙여 보지 않았다 |
| S4-14 | ext 리스너: 접두어 밖 발행, 구독 | 예 | 확인. 구독 거부, 발행은 mountpoint로 접두어 안에 갇힘, 잘못된 계정 거부 |
| S4-15 | 예외 어댑터 | 예 | 확인. `EXT-LORA01-01`의 DBIRTH·DDATA가 `iiot.raw`에 도착 |
| S4-16 | 콘솔 역할 | 예 | 확인. viewer의 변경 403, 거부된 시도와 변경 동작이 감사 기록에 남음 |
| S4-17 | 제품 대시보드에서 세션 큐 길이를 직접 변경 | 예 | 확인. EMQX 관리 API로 `zones.bridge.mqtt.max_mqueue_len`을 200000 → 1000으로 바꾸면 다음 검사에서 `CONFIG_DRIFT` 경보(검사 주기를 15초로 줄인 시험에서 3–5초. 운영 주기 5분으로는 돌려 보지 않았다), 차이 목록에 `VALUE 원본 200000 / 실제 1000`, 되돌리기 뒤 차이 0건, 감사 기록 `… [REVERT] 1000 → 200000` |
| S4-18 | 원본에 없는 ACL 규칙을 직접 추가 | 예 | 확인. ACL 규칙 1개와 권한 소스(built_in_database) 1개를 직접 추가 → 둘 다 `EXTRA`(삭제) → 삭제 뒤 차이 0건, 브로커에 남지 않음 |
| S4-19 | 한도를 콘솔에서 변경 | 예 | 확인. 엣지 발행 한도 2000/s → 1500/s, 세션 큐 200000 → 150000: `site.yaml`의 두 줄이 바뀌고(주석 유지) 브로커 리스너와 zone이 같은 값, 차이 0건, 감사 기록에 변경 전후 값. `site.yaml`을 쓸 수 없게 하면 502이고 브로커 값은 그대로 |
| S4-20 | retained 삭제: 허용 범위(STATE), 범위 밖 토픽 | 예 | 확인. 조회는 두 범위만, STATE 삭제 성공과 삭제 전 내용이 감사 기록에, 범위 밖 토픽은 400이고 브로커에 그대로. 이 사이트의 STATE를 지우면 브리지가 다시 발행 |
| S4-21 | 세션 큐 비우기 | 예 | 확인. ① 브리지를 멈추고 잘못된 메시지 5건을 큐에 넣은 상태: 버려질 건수 표시(5건) → 확인 토큰으로 다시 확인 → 세션과 큐가 사라짐 ② 떠 있는 브리지 세션: 건수 표시(0건) → 다시 확인 → 실행 → 브리지가 새 세션으로 다시 붙고 온라인 엣지 3대(스텁 2 + 가상 엣지 1) 전부에 Rebirth. 틀린 토큰·재사용·사유 없음·다른 세션은 400. 한계는 8장 |
| S4-22 | 메시지 흐름 추적 | 예 | 확인. 응답 항목이 머리 정보 8개뿐(이름·값 없음), 5대까지 켜지고 6번째는 409, 중지하면 자리가 남. 자동 중지는 60초로 줄여 확인했고(운영 30분으로는 돌려 보지 않았다), 30분 규칙 자체는 단위 시험으로 확인 |
| S4-23 | 라이선스 만료 30일 전, 접속 수 80% | 대체값으로 | 확인(개발용 대체값: 만료 20일 뒤, 접속 한도 4): `LICENSE_EXPIRY`, `CONN_LIMIT` 경보, D1·D5에 만료일. 30일·80% 경계는 단위 시험. 실제 EMQX Enterprise 라이선스(`GET /license`)로는 확인하지 못했다 |
| S4-24 | `iiot-site edge` 명령만으로 신규 등록, 감사 기록 | 예 (사이트 쪽) | 확인 (2026-12-31, `testkit/edge-v22/e2e.sh`, 격리 스택: EMQX·PostgreSQL·registry:2·콘솔 API·C20. B16 반영 후 다시 돌림: PASS 46 / FAIL 0, 기동 포함 68초): `add` → `config put`·`validate`·`publish` → `pack -o`(권한 600, registry·ra·raCaSha256 확인) → 꾸러미 토큰으로 EST 200 → 8883 접속 → `list` 등록 대기 PENDING→USED → `revoke`(EMQX banned 2건, 재접속 거부) → `reissue`(409 없이 발급, 3초 안에 ban 해제, 재접속) → operator `remove` 거부(종료 3) → admin `remove`(인증서 폐기, 재접속 거부), 감사 기록에 pack·reissue·revoke·publish·DELETE. EST 단계는 openssl·curl로 대신했고 실제 `iiot-agent enroll --pack -`(P2)와는 붙여 보지 않았다. 콘솔 화면(3001) 경유가 아니라 API 포트에 직접 붙였다. (꾸러미 방식은 2027-01-02에 없앰. `e2e.sh`는 지금 `pack -o` 대신 `code` → C20 코드 교환 → 그 토큰으로 EST, `reissue`의 새 등록 코드로 다시 등록, `POST /pack`·`/tokens`가 404·405이고 `edge pack`이 종료 2인 것을 본다. 위 PASS 건수는 바꾸기 전 것이다) |
| S4-25 | `drivers`에 없는 `connector`를 쓴 설정 게시 | 예 | 확인 (같은 e2e + 단위 시험, v2 설정): drivers에 없는 connector 게시 거부, 미러에 없는 드라이버 거부, 번들 키로만 서명된 팩은 거부, 드라이버 키로 서명된 팩을 올린 뒤 통과. D11 카탈로그가 1.1.0 서명 검증(`driver-sign-2027`)·스키마 있음·1.0.0 무서명·ring-25→1.1.0·쓰는 엣지 1을 보여 줌. 실제 `bundlectl push-driver`(P2)가 만든 팩이 아니라 같은 형식을 흉내 낸 시험 스크립트(`push_driver.py`, 계약 2.0 매니페스트)로 올렸다 |
| S4-26 | 스키마 위반 설정을 콘솔에서 게시 | 예 | 확인 (같은 e2e + `B16ConsoleTest`): 드라이버 스키마 위반(`params.unitId` 범위, 모르는 `params.speed`, `tags[…].addr` 패턴)과 명령 링크 스키마 위반(`command.base`) 게시 거부, `validate`가 `devices[PLC-07]` 아래 경로별로 사유 표시. 스키마 없는 팩(D-4)·종류가 어긋난 명령 링크 팩을 쓴 설정도 거부. 통과 설정(드라이버 + `command.link`)은 게시됨. 팩은 시험 스크립트로 만든 것이고 P3 공식 팩 2.0.0의 실제 스키마로는 돌려 보지 않았다 |
| S4-27 | 콘솔 "2.0으로 변환" | 예 (API·CLI) | 확인 (같은 e2e + `B16ConsoleTest`, 계약 벡터 `migrate/001`·`002` 입력): DB에 넣은 v1 행이 그대로 읽히고 `needsMigration`, 게시·검증 거부(변환 안내), `config migrate` 미리보기는 저장하지 않음, 변환 실패(명령 링크를 정할 수 없는 connector)가 있으면 `--apply` 거부, `--apply` 뒤 v2·검증 통과·게시, 감사 기록에 `/config/migrate`. 화면 버튼·미리보기 대화상자는 `vue-tsc`·`vite build`까지만 |
| (B14 (6)·(9)) | C20 갱신 제한·토큰 사용 기록·대체 표시, 폐기 반영 | 예 | 확인 (같은 e2e): 3회 200 뒤 4번째 429 + `Retry-After`, `cert_event`에 토큰 ID·CSR 공개키 지문·출발지 IP, 대체 3건. 폐기 → EMQX banned·재접속 거부("Banned"), 새 인증서 발급 뒤 해제 |

화면(D1–D11)은 이미지 빌드와 타입 검사까지만 했다 (v2.2: D4의 꾸러미(2027-01-02에 없앰)·재발급·폐기·등록 대기, D11, 설정 편집기의 드라이버 표도, B16: D11 탭·스키마 표, 편집기의 명령 링크 표·`command.link`·변환 대화상자·경로별 오류 표도 `vue-tsc`·`vite build` 통과까지). 사람이 브라우저에서 직접 눌러 보며 확인하지는 않았다. 다만 매뉴얼(`docs/manuals/site-broker-manual.md`)의 화면 그림은 캡처 스크립트(`docs/manuals/capture/capture-site.js`, 헤드리스 브라우저)가 실제 통합 스택에 로그인해 화면을 열고 찍은 것이다 — 화면이 뜨고 그려지는 것까지는 그 스크립트로 확인됐고, 모든 버튼·대화상자의 동작을 손으로 검증한 것은 아니다 (v1.1에서 더한 D1·D3·D5 부분도 같다. API는 위 표대로 스모크 시험으로 확인했다).

## 7. 개발 환경에서 대신한 것

| 운영 기준 | 여기서는 |
|---|---|
| Keycloak OIDC | 설정 파일 사용자와 세션 로그인 (개발: 평문 개발 계정 3명, `--dev` 없는 설치: `secretsFile`의 `{bcrypt}` 해시 사용자). `site.yaml`의 `console.oidcIssuer`는 예약 키로 아직 읽지 않는다(B07) |
| EMQX Enterprise | `emqx/emqx:5.8.3`. 라이선스·클러스터 항목은 `emqx.conf.tmpl`에 주석으로. 라이선스가 없어 "오픈소스 (라이선스 없음)"으로 표시하고, 경보 규칙은 `site.yaml`의 `broker.licenseOverride`로 시험한다 |
| EMQX 대시보드는 운영망 지정 단말에서만 (§4.5) | `--dev` 설치에서만 18083(과 8884)을 호스트로 내놓는다. `--dev` 없는 설치는 게시하지 않는다 (점검 A-04) |
| 어긋남 검사 5분, 흐름 추적 30분 | 기본값은 같다. 스모크 시험에서만 `CONSOLE_DRIFT_INTERVAL_MS=15000`, `BRIDGE_TRACE_TTL_MS=60000` |
| Harbor 미러 | `registry:2`. 상위 복제가 없어 D8의 "복제 재시도"는 미러 상태를 다시 읽기만 한다 |
| 사내 PKI | C20 개발 모드 (개발 CA) |
| Helm, 브리지 active-standby (Kubernetes Lease) | Helm 없음. Compose는 v2.2부터 Kafka 컨슈머 그룹 리더 선출(`bridge.instances: 2`, 개발 기본 1). `bridge.ha.mode=k8s`는 거부 |

## 8. 하지 않은 것

- `site.yaml`의 `broker.nodes`, `broker.licenseFile`, `console.oidcIssuer`는 예약 키다: 받아 두기만 하고 동작에 쓰지 않는다(`emqx.conf`의 주석 줄에만 들어간다). 파일 주석에 표시했다.
- Helm 설치와 Kubernetes Lease 리더 선출, Sparkplug TCK(User Property·`data/ack` 추가 뒤 재통과 포함), 성능·버스트 시험(S4-09, S4-10, B02 F12–F18).
- v2.2 이중화에서 사이트 콘솔은 아직 `bridge:8081` 하나만 본다(콘솔 쪽 변경 필요). 이중화 상태의 전체 `smoke.sh`는 돌리지 않았다.
- NTP(chrony)와 로그 수집기(Loki 게이트웨이): Compose에 넣지 않았다. 운영 설치에서는 DMZ에 chrony 2대와 Loki 게이트웨이 1대를 두고, 각 컨테이너의 표준 출력을 수집기로 보낸다. 사전 점검의 "시각 동기"는 레지스트리 응답의 Date 헤더와 초 단위로 비교하는 정도다.
- 사내 PKI 연동(`ra.mode: pki`)은 가정한 REST 계약으로 구현만 했다. 폐기 요청을 PKI로 넘기는 것도 없다 (콘솔 DB에 폐기를 기록해 C20이 갱신을 거부하고, 브로커 접속을 끊는 데까지).
- 브로커는 인증서 폐기(CRL·OCSP)를 보지 않는다. v2.2의 개발 대체: 폐기 즉시 세션을 끊고 EMQX `banned`(clientid `edge-{E}`, username `{E}`)로 재접속을 막는다. 한계 ① ban은 인증서가 아니라 엣지 ID 단위라, 갱신으로 받은 다른 유효 인증서도 같이 막힌다(인증서 하나만 폐기해도 그 엣지 전체가 막히고, 금지 중에는 갱신도 403이라 **재발급으로 받은 등록 코드로 다시 등록해야** 풀린다 — 점검 A-03. 전에는 다른 유효 인증서로 갱신하면 풀렸다) ② 재발급으로 새 인증서가 발급돼 ban이 풀리면 폐기된 옛 인증서도 만료 전까지 다시 붙을 수 있다 ③ ban 등록이 EMQX 장애로 실패하면 다시 시도하지 않는다(응답의 `banned=false`로만 알린다) ④ EMQX `banned`의 기본 만료(`until` 미지정)를 따른다. 운영은 B04 CRL/OCSP. PKI로 폐기 전달도 아직 없다.
- v2.2에서 하지 않은 것: 등록 코드 QR 출력(`--qr`), 운영 OIDC 장치 코드 흐름, 등록 정보의 `hosts`를 콘솔 화면에서 편집(`site.yaml`의 `edgeEndpoints.hosts`를 손으로 쓴다), D11에서 드라이버 거부 목록(`driver-denylist.yaml`) 표시, 갱신 횟수 제한의 다중 인스턴스 경합(같은 순간 동시 요청은 4번째가 통과할 수 있다).
- B16에서 하지 않은 것·한계: ① 화면은 타입 검사·빌드와 매뉴얼 캡처 스크립트(`capture-site.js`가 화면을 열어 찍음)까지다. 사람이 손으로 눌러 가며 확인하지는 않았다 ② 통합 스택(`iiot-site`)의 콘솔 DB에 있는 실제 v1 설정은 변환하지 않았다 — 통합 전환(B16-11 3단계)에서 리드가 `iiot-site edge config migrate`로 바꾼다 ③ P3 공식 팩 2.0.0이 미러에 올라오기 전에는 opcua·modbus·lora를 쓰는 설정이 "미러에 팩이 없습니다"로 게시 거부된다(내장 드라이버 허용을 없앴다) ④ 명령 링크 팩 C15 쪽 검사·적용(P2)과 콘솔이 같은 결과를 내는지는 실제 `bundlectl push-cmdlink` 팩으로 맞춰 보지 않았다 ⑤ 스키마 표는 `properties`·`items`·`anyOf`/`oneOf`를 펼치고 `not`은 한 줄 요약만 한다 ⑥ 접속 패키지 `contractVer`는 주 버전 비교라 계약 1.x로 만든 Kafka 접속 패키지(`contractVer: 1.0`)는 마법사에서 "호환 안 됨"이 된다(D-1a, P5가 2.0으로 다시 내야 한다).
- C20은 콘솔 DB에 기록이 없는 인증서(예: dev-pki 스크립트가 만든 `WELD-EDGE-012`)의 갱신을, 엣지가 등록되어 있으면 받아 준다.
- 마법사 3단계의 "쓰기·읽기 권한 확인"은 브리지가 패키지의 토픽을 describe 하는 것까지다. 실제 쓰기는 6단계에서 확인된다. mTLS Kafka(P5)와는 붙여 보지 않았다 (`auth: mtls` 설정은 단위 시험만).
- 엣지별 "발행률 한도 도달" 경보는 EMQX 오픈소스에서 맞는 지표를 찾지 못해 사실상 비어 있다.
- D8의 복제 상태·복제 재시도는 미러를 다시 읽는 것뿐이다 (`registry:2`에 복제 기능이 없다).
- 콘솔은 등록되지 않은 엣지(스텁, 가상 엣지)도 브리지가 본 대로 목록에 보여 준다 (`UNREGISTERED`, `VIRTUAL`).
- 어댑터의 스풀 볼륨은 컨테이너 사용자가 쓸 수 없으면 임시 디렉터리로 물러난다 (Compose의 이름 있는 볼륨이 root 소유라 지금은 그렇게 돈다).
- Compose 파일 위치는 CONVENTIONS §3의 `deploy/`가 아니라 스펙의 설치 패키지 구조대로 `install/compose/`다.

v1.1에서 스펙과 다르거나 다 하지 못한 것

- **zone 설정은 일부만 비교한다.** EMQX 5.8.3의 관리 API는 zone 설정을 돌려주지 않는다 (`GET /configs`의 key 목록에 `zones`가 없다. 쓰기는 된다). 그래서 확인용 접속으로 새 세션이 받은 값을 읽는데, 그렇게 보이는 것은 edge·bridge zone의 세션 큐 길이·inflight·클라이언트 속성 **이름**뿐이다. ext zone의 값(`max_packet_size` 64KB), `force_shutdown`, 속성 표현식의 내용, 누가 새로 만든 zone은 어긋나도 잡지 못한다. 검사 때마다 8883·8884에 `site-console-{site}-cfgcheck-{zone}` 접속이 잠깐 생긴다.
- **세션 큐 길이는 새 세션부터 적용된다.** 되돌리기와 한도 변경은 zone 설정을 고치지만, 이미 떠 있는 브리지 세션은 만들어질 때의 한도를 그대로 쓴다. 차이 목록에는 넣지 않고 참고 문구로만 알린다.
- **세션 큐 비우기는 세션을 내보내는 것이다.** EMQX에는 큐만 비우는 API가 없어 `DELETE /clients/{id}`로 세션을 없앤다. 큐뿐 아니라 전달 중(inflight)인 메시지와 구독도 함께 사라지고, 클라이언트는 새 세션으로 다시 붙어 다시 구독한다 (브리지는 그동안 Will로 STATE offline이 나갔다가 online으로 돌아온다). "버려질 건수"는 `mqueue_len + inflight_cnt`이고, 미리 보기와 실행 사이에 달라질 수 있다 (실행 응답에 실행 시점의 건수를 다시 준다). 정상 흐름에서는 STATE offline이 엣지 발행을 멈추기 때문에 큐가 거의 쌓이지 않아, 건수가 0이 아닌 경우는 시험 도구로 메시지를 넣어 만들었다.
- 세션 큐를 비운 뒤의 Rebirth는 브리지의 60초 제한을 건너뛴다 (`?force=true`). 브리지가 내려가 있을 때 비우면 Rebirth를 보내지 못하고 응답에 그렇게 적는다 (브리지가 다시 뜨면 BIRTH 없이 온 메시지를 보고 스스로 요청한다). 가상 엣지(`EXT-…`)에도 보내지만 어댑터가 그 NCMD에 어떻게 답하는지는 확인하지 않았다.
- **어긋남 경보는 스스로 닫히지 않는다.** 되돌려서 차이가 0건이 되어도 열린 경보는 D10에서 확인 처리해야 닫힌다. §4.5의 "24시간 안에" 기한은 재지 않는다.
- 어긋남 검사가 보지 않는 것: 인증(ext 계정), 룰 엔진 규칙(콘솔이 만든 `site_console_authz_deny` 포함), `retainer`, 대시보드 계정, 클러스터 설정.
- "원본에 없는 항목"을 화면에서 원본에 반영하는 기능은 없다. 삭제만 되고, 남기려면 `site.yaml`·템플릿을 손으로 고친 뒤 재적용한다.
- 콘솔이 한도를 바꿔도 `install/.render/emqx.conf`는 다시 만들지 않는다 (2장 참고: 브로커 컨테이너를 다시 만들면 어긋남으로 드러난다).
- `site.yaml` 편집은 `broker.*` 바로 아래의 한 줄짜리 값만 고친다. `site.yaml`에 그 키가 없으면 `broker:` 아래에 더한다. 설치 명령이 그 파일의 권한을 `a+rw`로 넓힌다.
- 콘솔의 EMQX API Key는 administrator 역할이다. 발행을 막는 것은 EMQX의 권한이 아니라 콘솔 코드(`EmqxClient.guard`)다.
- 라이선스: Enterprise의 `GET /license` 응답 형식(`expiry_at`, `max_connections`)은 문서를 보고 짠 것이고 실제 응답으로 확인하지 못했다.
- retained 목록은 범위마다 EMQX가 돌려주는 대로 최대 500건까지, 메시지마다 내용을 따로 읽는다 (건수가 많으면 느리다). 감사 기록에 남기는 삭제 전 내용은 8,000자에서 자른다.
- 흐름 추적의 `kafka` 결과는 브리지가 그 메시지에서 만든 레코드 묶음 전체의 결과다 (토픽별로 나누지 않는다). 재전송 중(`PENDING`)인 것은 성공할 때까지 `PENDING`으로 보인다.
- 스펙 변경 이력은 "API 11개"라고 적었지만 §8.4 표에 더해진 줄은 10개다 (그중 `PUT /api/broker/limits`는 v1.0에도 있던 것의 동작 변경). 표의 10개를 구현했다.

## 9. 계약 라이브러리에 올릴 후보

- OCI 미디어 타입과 서명 형식 상수, simple signing payload 생성·검증 (`console/api/.../OciPublisher`). v2.2: 드라이버 팩 읽기(tar.gz에서 `driver.yaml`, `DriverCatalog`)와 등록 정보 조립(`EnrollPacks`, 특히 `hosts`가 없을 때 키를 빼는 규칙 — 계약 레코드는 null을 그대로 쓰면 스키마 위반).
- `ext/v1/` 네임스페이스 토픽 도우미 (`ext-adapter/.../ExtTopics`).
- 접속 패키지 검증 (`bridge/.../KafkaConnection.validate`, 콘솔 `WizardService.validatePackage`에 같은 규칙이 두 번 있다).
- `_sys/*` → health JSON 변환 (`bridge/.../Routing.health`), 등록 토큰 해시 규칙(SHA-256 hex), `edge_node_id` 형식 정규식(`{부서}-EDGE-{3자리}`).
- `Topics.Sparkplug.device(…, DCMD, …)`가 DCMD 토픽을 만들어 준다. 금지 토픽이면 막는 편이 낫다.
- v1.1: MQTT 토픽 필터 매칭(`BrokerOpsService.matches`)과 retained 허용 범위 상수(`spBv1.0/STATE/#`, `iiot/v1/+/+/shadow/#`. 계약의 `Topics`에는 STATE 전체·shadow 전체 필터가 없다).
- v1.1: Sparkplug 페이로드의 "재전송분인가"(`is_historical`이 하나라도 있는가) 판정 (`bridge/.../UplinkRouter.historical`). 엣지(P3)와 수집 쪽도 같은 판정을 쓸 것이다.
- v1.1: 흐름 추적 머리 정보의 형태(`ts, msgType, deviceId, seq, size, isHistorical, kafka, kafkaLatencyMs`)와 어긋남 항목의 형태(`kind` VALUE·EXTRA·MISSING, `action`). Kafka 콘솔(P5)의 카탈로그 차이 검사와 같은 모양으로 맞출 만하다.
- v1.1: `site.yaml`의 새 선택 키 `broker.licenseOverride.{expiresAt,maxConnections}` (스펙 §3.2 예시에 없는 개발용 키).
