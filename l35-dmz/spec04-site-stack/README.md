# 스펙 04. DMZ 사이트 스택과 사이트 콘솔 (P4) — v1.1

기준 문서: `docs/specs-v1.0/iiot-spec-04-dmz-site-v1.1.md`, 스펙 00의 IF-3·IF-4·IF-5·IF-6, `build-support/CONVENTIONS.md`.
1차 개발은 Docker Compose 환경이다. 운영 기준과 다른 점은 맨 아래 "개발 환경에서 대신한 것"과 "하지 않은 것"에 적었다.

v1.1에서 더한 것 (브로커 관리 보강): 설정의 원본과 어긋남 검사(§4.4), EMQX 자체 대시보드 사용 규칙(§4.5), 라이선스·접속 수 경보(§4.3),
브리지의 메시지 흐름 추적(§5.3, §8.2.2), retained 조회·삭제와 세션 큐 비우기(§8.2.1), 콘솔 API 10개(§8.4), 수용 시험 S4-17–23.
아래 4장의 "v1.1" 절과 6장의 표에 정리했다.

## 1. 구성

```
install/                설치 패키지
  site.yaml             사이트 설정 (스펙 04 §3.2). 설치의 유일한 입력이자 브로커 설정의 원본 (§4.4). 콘솔이 한도 변경 때 고친다
  iiot-site             설치 명령 (install · render · status · logs · down · compose)
  lib/render.py         site.yaml → emqx.conf, acl.conf, .env
  templates/            emqx.conf.tmpl, acl.conf.tmpl (C06 설정의 내용은 여기에만 있다. 설치·재적용·어긋남 검사가 모두 이 템플릿을 쓴다)
  compose/compose.yaml  프로젝트 iiot-site. 프로파일 ext(C08), stubs(Kafka + 엣지 스텁)
  compose/compose.subnet.yaml   IIOT_SITE_SUBNET 을 줄 때만 덧붙는 네트워크 대역 설정
  stubs/                스텁 Kafka용 접속 패키지 틀
bridge/                 C07 사이트 브리지 (com.myiot.site.bridge)
est-proxy/              C20 인증서 등록 프록시 (com.myiot.site.est)
ext-adapter/            C08 예외 어댑터 (com.myiot.site.extadapter)
console/api/            사이트 콘솔 API + 간이 레지스트리 (com.myiot.site.console, PostgreSQL·Flyway)
console/ui/             사이트 콘솔 화면 D1–D10 (Vue 3 + Element Plus)
testkit/edge-stub/      엣지 스텁 (Sparkplug 엣지 N대, 부하 생성 겸용)
testkit/smoke/smoke.sh  단독 스모크 시험 (올리기 → 확인 → down -v)
```

| 구성요소 | 이미지 | 컨테이너 포트 | 호스트 포트 |
|---|---|---|---|
| C06 사이트 브로커 | `emqx/emqx:5.8.3` | 8883 edge, 8884 bridge, 8885 ext, 18083 관리 | 8883, 8884, 8885, 18083 |
| C07 브리지 | `iiot/bridge:dev` | 8081 (관리 API, 헬스, 지표) | — |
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

# 1) 설치. --dev: 개발 CA 허용(ra.mode: dev), --stubs: Kafka·엣지 스텁 포함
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
- `ra.mode: dev`는 `--dev` 없이 설치하면 거부된다. C20도 `IIOT_INSTALL_PROFILE=dev`가 아니면 개발 CA 모드로 뜨지 않는다 (스펙 04 §6 MUST).
- Kafka 접속 패키지(스펙 00 §6.5)는 세 가지 길로 들어온다: `site.yaml`의 `bridge.kafka.packageFile`이 가리키는 파일이 있으면 설치 때 복사, `--stubs`면 스텁 Kafka용 평문 패키지를 자동 배치, 그 외에는 콘솔 D1의 3단계에서 올린다. 브리지는 패키지가 놓일 때까지 기다리고, 바뀌면 스스로 다시 뜬다.
- 호스트 포트는 `HOST_PORT_EDGE`, `_BRIDGE`, `_EXT`, `_DASHBOARD`, `_EST`, `_REGISTRY`, `_CONSOLE` 환경변수로 바꿀 수 있다.
- 필요한 것: docker compose v2, python3 (PyYAML은 없어도 된다).

## 3. 시험

```bash
# 단위 시험 (모듈별, 컨테이너에서)
for m in bridge est-proxy ext-adapter console:api testkit:edge-stub; do
  flock /tmp/iiot-docker.lock docker build -f build-support/docker/java.Dockerfile --target test \
    --build-arg SPEC_DIR=l35-dmz/spec04-site-stack --build-arg MODULE=$m .
done

# 단독 스모크 시험 (이미지가 없으면 --build)
flock /tmp/iiot-docker.lock bash l35-dmz/spec04-site-stack/testkit/smoke/smoke.sh [--build]
```

스모크 시험은 임시 `site.yaml`(ext 켬, 라이선스 대체값)로 설치하고, 어긋남 검사 주기를 15초, 흐름 추적 자동 중지를 60초로 줄여서 돈다. "제품 대시보드에서 직접 바꾼 것"은 EMQX 관리 API(호스트 18083)를 직접 불러 흉내 낸다. Docker 주소 풀이 모자라면 `IIOT_SITE_SUBNET=10.211.4.0/24`를 앞에 붙인다.

단위 시험이 다루는 규칙

| 모듈 | 시험 |
|---|---|
| bridge | `RoutingTest`(라우팅 표, key, 헤더, lifecycle·health JSON, 하향 대상·다른 사이트 버림), `EdgeSessionsTest`(seq 순환, 누락 시 Rebirth, 엣지별 60초 제한, 세션 큐를 비운 뒤의 강제 Rebirth), `MessageTraceTest`(v1.1: 최근 200건, 최대 5대·6번째 거부, 30분 뒤 자동 중지, 머리 정보 항목만, is_historical 판정), `KafkaHealthRuleTest`(5초 offline, 10초 회복), `KafkaConnectionTest`(접속 패키지 검증, mTLS PEM 설정, 프로듀서 설정) |
| est-proxy | `EnrollServiceTest`(정상 발급과 프로파일, 401·403·409·503, 토큰 1회용, 갱신과 폐기, PKCS#7, 개발 모드 잠금) |
| console:api | `RegistryRulesTest`(토큰 수명 주기, 엣지 ID, 설정 검증·CSV, 게시 아티팩트와 서명 형식, ACL 생성, 접속 패키지 검증), `BrokerOpsRulesTest`(v1.1: 설치 템플릿에서 기대 설정 읽기, 어긋남 세 종류, ACL 규칙 비교, site.yaml 편집, 한도 값 검증, retained 허용 범위, 라이선스 경보 기준, 발행 API 차단) |
| ext-adapter | `MapperTest`, `VirtualEdgeTest`, `SpoolTest` |
| edge-stub | `EdgeCoreTest`, `DevCaIssuerTest` |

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
| 접근 | 운영망의 지정 단말에서만. 계정은 admin 역할자에게만 개별 발급 | Compose는 18083을 호스트로 내놓는다 — **개발 전용** (compose 주석). 운영 설치에서는 닫는다. 개발 기본 계정 `admin/dev-emqx-admin` |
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
- 관리 API (8081, `X-Admin-Token`): `GET /admin/status`, `/admin/edges`, `/admin/edges/{edge}`, `POST /admin/edges/{edge}/rebirth`, `POST /admin/failover`(Compose에서는 409), `GET /admin/events?type=&edge=`.
- v1.1 메시지 흐름 추적 (§5.3, §8.2.2): `POST · DELETE · GET /admin/edges/{edge}/trace`. 엣지별 최근 200건의 머리 정보만 메모리에 둔다 (`MessageTrace`): `ts`(수신 시각), `msgType`, `deviceId`, `seq`, `size`, `isHistorical`(메트릭에 `is_historical`이 하나라도 있으면 true), `kafka`(`PENDING`·`OK`·`DROPPED`·`NONE`·`IGNORED`), `kafkaLatencyMs`. 메트릭 이름·값과 명령 봉투(`cmd/ack`, `shadow/reported`)의 내용은 추적 코드로 넘어가지 않는다. 동시에 5대까지(6번째는 409), 켠 뒤 30분(`BRIDGE_TRACE_TTL_MS`)이 지나면 스스로 꺼지고 모은 것도 버린다. 중지해도 버린다. 디스크에 쓰지 않는다.
- v1.1에서 스펙 §5.3 표 밖으로 더한 것 두 가지: `POST /admin/edges/{edge}/rebirth?force=true`(60초 제한을 건너뛴다. 콘솔이 세션 큐를 비운 뒤에만 쓴다), `POST /admin/state/republish`(현재 STATE를 다시 발행한다. 콘솔이 이 사이트의 retained STATE를 지운 뒤 부른다).
- 지표: `iiot_bridge_mqtt_received_total`, `iiot_bridge_kafka_produced_total`, `iiot_bridge_produce_latency_seconds`, `iiot_bridge_seq_gap_total`, `iiot_bridge_state_offline_seconds_total`, `iiot_bridge_rebirth_sent_total` (+ `iiot_bridge_state_online`, `iiot_bridge_internal_queue_size`, `iiot_bridge_downlink_*`). 공통 라벨 `site`, `component`, `instance`.

### C20 인증서 등록 프록시 (스펙 04 §6, 스펙 00 §7)

- `GET /.well-known/est/cacerts`, `POST …/simpleenroll`(Bearer 1회용 토큰), `POST …/simplereenroll`(기존 인증서 mTLS, 서버는 클라이언트 인증서 "want").
- 요청 본문은 base64 DER PKCS#10(`application/pkcs10`; PEM·DER도 받는다), 응답은 base64 PKCS#7 certs-only(`application/pkcs7-mime; smime-type=certs-only`)에 발급된 인증서 1장.
- 검사: 토큰(존재·미사용·미만료·미폐기 → 아니면 401) → CSR의 CN이 토큰의 엣지와 같은지(403) → 이미 유효한 인증서(409) → 발급. CSR에 OU·SAN URI가 있으면 등록값과 같아야 하고(403), 없으면 등록값으로 채운다 (C15는 CN만 넣는다). 키는 ECDSA P-256(아니면 400). PKI에 닿지 않으면 503(`Retry-After: 300`)이고 토큰은 태우지 않는다.
- 갱신: 인증서 없음 401, 폐기된 인증서·등록 해제·ID 불일치 403.
- 등록값·토큰·기록의 출처는 **콘솔 DB를 직접 읽고 쓴다** (`edge`, `enroll_token`, `cert`, `cert_event` 테이블. `Registry` 인터페이스 뒤에 있어 2차에 C11로 바꿀 수 있다).
- `ra.mode: dev` → `shared/dev-pki/out/ca.{crt,key}`로 서명 (Subject `OU={G}, CN={E}` 순서로 인코딩 = dev-pki와 같음, SAN URI, clientAuth, 365일. `EST_VALIDITY_OVERRIDE=PT10M`처럼 줄일 수 있다).
- `ra.mode: pki` → `POST {pkiUrl}/certificates` 로 넘긴다. 사내 PKI의 실제 API가 없어 `PkiIssuer` 주석의 작은 REST 계약을 가정했고 검증하지 못했다.

### C08 예외 어댑터 (스펙 04 §7)

- `ext/v1/#`을 영속 세션·QoS 1로 구독하고, 소스(ext 계정)마다 가상 엣지 `EXT-{이름}-01`로 다시 발행한다. 가상 엣지마다 발행용 연결을 따로 두어 NDEATH Will을 건다.
- 매핑은 콘솔에서 가져온다: `GET {EXT_CONSOLE_URL}/api/internal/ext-sources` (`X-Internal-Token`), 15초 주기.
- 디스크 버퍼는 단순화했다: 가상 엣지별 JSON lines 파일 하나, 24시간·용량 한도, fsync 없음, 재전송은 초당 건수 한도 (`Spool` 주석).

### 사이트 콘솔 (스펙 04 §8)

- 인증: 설정 파일 사용자와 세션 로그인. 역할 `viewer` < `operator` < `admin`. 읽기는 viewer, 변경은 화면별 최소 역할.
- 감사: `/api/**`의 GET이 아닌 요청을 필터가 모두 기록한다 (거부된 시도도 FAIL로). 로그인도 기록한다.
- 간이 레지스트리: 엣지 등록(`{부서}-EDGE-{3자리}`), 토큰(1회용·24시간, SHA-256 해시만 저장, 원문은 발급 응답에서 한 번), 엣지 설정 편집·검증(`EdgeConfigValidator` + 사이트·엣지 일치)·CSV 올리기, 게시(CONVENTIONS §8 형식을 Java로: `iiot/edge-config/{엣지 소문자}:current` + `sha256-<hex>.sig`), JSON 내보내기.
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
| DELETE | `/api/edges/{edge}` | admin |
| POST · DELETE | `/api/edges/{edge}/tokens`, `/api/edges/{edge}/tokens/{id}`, `/api/tokens/{id}` | operator |
| PUT | `/api/edges/{edge}/config` | operator |
| POST | `/api/edges/{edge}/config/validate`, `/config/import-csv`, `/config/publish` | operator |
| POST | `/api/edges/{edge}/rebirth`, `/api/edges/{edge}/disconnect` | operator |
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

## 5. 다른 파트가 기대는 접점

| 상대 | 접점 |
|---|---|
| 엣지 (P2, P3) | 브로커 `mqtts://mqtt.p03.local:8883` (mTLS, 인증서 `CN={E}, OU={G}`). STATE `spBv1.0/STATE/bridge-{G}` QoS 1 retain `{"online":true,"timestamp":…}`. ACL은 위 "C06" 절. 거부된 QoS 1 발행은 PUBACK 135, 거부된 구독은 SUBACK 135 (`deny_action = ignore`, 연결은 유지) |
| 엣지 (P2) | EST `https://est.p03.local:8443/.well-known/est/…` (서버 인증서 `shared/dev-pki/out/est`, 개발 CA) |
| 엣지 (P2) | 레지스트리 `harbor.p03.local:5000` (평문 HTTP): `iiot/edge-config/{엣지 소문자}:current`와 서명 태그. 공통 번들 `iiot/edge-bundle:{ring}`은 P3 CI나 `bundlectl`이 올린다 |
| Kafka (P5) | 접속 패키지 JSON을 콘솔 D1의 3단계(`POST /api/kafka/package`)로 가져온다. 브리지 주체는 `bridge-{site}`(인증서 CN), 컨슈머 그룹 `bridge-{site}`, 토픽은 미리 만들어져 있어야 한다 (브리지는 토픽을 만들지 않고 describe로 기다린다) |

통합에서 바꿔 끼울 것: `--stubs` 없이 설치하고, 접속 패키지(`auth: mtls`, `kafka-d01.hhi.local:9093`)를 올린다. 브리지 컨테이너가 Kafka의 DNS 이름을 풀 수 있게 네트워크를 붙인다.

## 6. 수용 기준

"확인"은 2026-12-01에 `testkit/smoke/smoke.sh`를 단독 스택(스텁 Kafka, 엣지 스텁 2대 × 장치 2 × 태그 20, 어댑터 포함)으로 돌린 결과다 (PASS 120, FAIL 0, 올리기부터 `down -v`까지 약 4분. v1.0의 확인 45개는 그대로 들어 있고 v1.1 확인 75개를 더했다). S4-01–16의 숫자는 v1.0 때(2026-11-30) 적은 것이고, 이번에도 같은 확인이 모두 통과했다.

| # | 시험 | 구현 | 확인 |
|---|---|---|---|
| S4-01 | Compose 설치 후 마법사 | 예 | 확인. 이미지가 있는 상태에서 설치부터 마법사 끝까지 44초, 6단계 중 실패 0 (PKI는 개발 CA라 경고, 미러는 링 태그가 없어 경고) |
| S4-02 | Sparkplug TCK host profile, 라우팅·헤더 | 라우팅·헤더만 | 라우팅·헤더는 단위 시험과 Kafka 레코드로 확인. TCK는 돌리지 않았다 |
| S4-03 | 다른 엣지 토픽에 발행 | 예 | 확인. PUBACK 거부, 콘솔에 ACL 거부 목록과 `ACL_DENY` 경보 |
| S4-04 | DCMD 발행 | 예 | 확인. 거부 |
| S4-05 | 브리지 액티브 강제 종료 | 아니오 (Kubernetes) | — |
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

화면(D1–D10)은 이미지 빌드와 타입 검사까지만 했다. 브라우저에서 눌러 보지 않았다 (v1.1에서 더한 D1·D3·D5 부분도 같다. API는 위 표대로 스모크 시험으로 확인했다).

## 7. 개발 환경에서 대신한 것

| 운영 기준 | 여기서는 |
|---|---|
| Keycloak OIDC | 설정 파일 사용자 3명과 세션 로그인 |
| EMQX Enterprise | `emqx/emqx:5.8.3`. 라이선스·클러스터 항목은 `emqx.conf.tmpl`에 주석으로. 라이선스가 없어 "오픈소스 (라이선스 없음)"으로 표시하고, 경보 규칙은 `site.yaml`의 `broker.licenseOverride`로 시험한다 |
| EMQX 대시보드는 운영망 지정 단말에서만 (§4.5) | 18083을 호스트로 내놓는다 (개발 전용) |
| 어긋남 검사 5분, 흐름 추적 30분 | 기본값은 같다. 스모크 시험에서만 `CONSOLE_DRIFT_INTERVAL_MS=15000`, `BRIDGE_TRACE_TTL_MS=60000` |
| Harbor 미러 | `registry:2`. 상위 복제가 없어 D8의 "복제 재시도"는 미러 상태를 다시 읽기만 한다 |
| 사내 PKI | C20 개발 모드 (개발 CA) |
| Helm, 브리지 active-standby | 없음. `LeaderElector`는 항상 리더, `/admin/failover`는 409 |

## 8. 하지 않은 것

- Helm 설치, 브리지 이중화(S4-05), Sparkplug TCK, 성능·버스트 시험(S4-09, S4-10).
- NTP(chrony)와 로그 수집기(Loki 게이트웨이): Compose에 넣지 않았다. 운영 설치에서는 DMZ에 chrony 2대와 Loki 게이트웨이 1대를 두고, 각 컨테이너의 표준 출력을 수집기로 보낸다. 사전 점검의 "시각 동기"는 레지스트리 응답의 Date 헤더와 초 단위로 비교하는 정도다.
- 사내 PKI 연동(`ra.mode: pki`)은 가정한 REST 계약으로 구현만 했다. 폐기 요청을 PKI로 넘기는 것도 없다 (콘솔 DB에 폐기를 기록해 C20이 갱신을 거부하고, 브로커 접속을 끊는 데까지).
- 브로커는 인증서 폐기(CRL·OCSP)를 보지 않는다. 폐기된 인증서도 만료 전에는 8883에 다시 붙을 수 있다.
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

- OCI 미디어 타입과 서명 형식 상수, simple signing payload 생성·검증 (`console/api/.../OciPublisher`).
- `ext/v1/` 네임스페이스 토픽 도우미 (`ext-adapter/.../ExtTopics`).
- 접속 패키지 검증 (`bridge/.../KafkaConnection.validate`, 콘솔 `WizardService.validatePackage`에 같은 규칙이 두 번 있다).
- `_sys/*` → health JSON 변환 (`bridge/.../Routing.health`), 등록 토큰 해시 규칙(SHA-256 hex), `edge_node_id` 형식 정규식(`{부서}-EDGE-{3자리}`).
- `Topics.Sparkplug.device(…, DCMD, …)`가 DCMD 토픽을 만들어 준다. 금지 토픽이면 막는 편이 낫다.
- v1.1: MQTT 토픽 필터 매칭(`BrokerOpsService.matches`)과 retained 허용 범위 상수(`spBv1.0/STATE/#`, `iiot/v1/+/+/shadow/#`. 계약의 `Topics`에는 STATE 전체·shadow 전체 필터가 없다).
- v1.1: Sparkplug 페이로드의 "재전송분인가"(`is_historical`이 하나라도 있는가) 판정 (`bridge/.../UplinkRouter.historical`). 엣지(P3)와 수집 쪽도 같은 판정을 쓸 것이다.
- v1.1: 흐름 추적 머리 정보의 형태(`ts, msgType, deviceId, seq, size, isHistorical, kafka, kafkaLatencyMs`)와 어긋남 항목의 형태(`kind` VALUE·EXTRA·MISSING, `action`). Kafka 콘솔(P5)의 카탈로그 차이 검사와 같은 모양으로 맞출 만하다.
- v1.1: `site.yaml`의 새 선택 키 `broker.licenseOverride.{expiresAt,maxConnections}` (스펙 §3.2 예시에 없는 개발용 키).
