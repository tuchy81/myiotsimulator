# 스펙 02. 엣지 배포 모듈 (C15 `iiot-agent`)

엣지 PC에 사람이 설치하는 유일한 소프트웨어다. `enroll` 한 번으로 인증서를 받고(EST), 서명된 번들 2종을 받아 검증·적용하고, 이후 5분마다 맞춰 둔다.
기준 문서: `docs/specs-v1.0/iiot-spec-02-edge-deploy-agent-v1.0.md`, 스펙 00 §7–9, `build-support/CONVENTIONS.md` §8.

## 1. 구성

```
go.mod                       Go 모듈 (의존성: gopkg.in/yaml.v3, smallstep/pkcs7)
Dockerfile                   빌드 컨텍스트 = 저장소 루트. target: test, bundlectl, mock-est, edge-host, deb-export
cmd/iiot-agent/              에이전트 CLI·데몬. dev_allowed.go / dev_prod.go (빌드 태그 prod 는 --dev 거부)
cmd/bundlectl/               번들 도구 (CONVENTIONS §8)
internal/
  agent/                     enroll, sync·apply·rollback, renew, health·metrics, status·diag, run 루프
  state/                     state.json, 상태 기계 (스펙 02 §5)
  oci/                       OCI Distribution API 클라이언트, 아티팩트·서명 형식, 번들 tar.gz (ocitest/ = 시험용 메모리 레지스트리)
  policy/                    compose.yaml 정책 R1–R11 (Java BundlePolicy 와 같은 규칙·문구)
  edgeconfig/                edge-config.yaml 파싱·검증 (Java EdgeConfigValidator 와 같은 규칙·문구)
  render/                    render/.env, render/connectors/{deviceId}.yaml, 신뢰 키 복사·정리
  est/                       EST 클라이언트 (cacerts, simpleenroll, simplereenroll)
  estmock/                   모의 EST 서버 (시험 키트와 단위 시험이 같이 쓴다)
  keys/                      키 공급자: 운영 TPM(미구현 자리), 개발 PEM 파일
  dockerx/                   `docker` / `docker compose` 명령 실행
  config/, paths/, version/  agent.yaml, 경로(§3), 버전 비교(minAgentVer)
packaging/
  iiot-agent.service         systemd 유닛
  build-deb.sh, deb/         deb 패키지 (운영 빌드)
  golden-image/              골든 이미지 레시피 (스크립트만. 실행하지 않음)
testkit/
  compose.yaml               프로젝트 iiot-agent-kit: registry(5001), mock-est(8444), edge-host(DinD)
  kit.sh                     키트 도우미 (build, up, push, push-config, token, edge, down)
  mock-est/                  모의 EST 서버 main
  edge-host/entrypoint.sh    엣지 호스트 흉내 컨테이너 시작 스크립트
  bundles/hello/             hello 번들 원본 (bad 번들은 kit.sh 가 이것을 바꿔 만든다)
  configs/                   엣지 설정 3종 (정상, core 만, 다른 엣지)
  tests/acceptance.sh        수용 시험 S2-01 … S2-14
```

## 2. 빌드와 단위 시험

호스트 Go 는 1.22 라 컨테이너(`golang:1.23-alpine`)에서 빌드한다. 무거운 docker 작업은 잠금을 잡는다.

```bash
cd <저장소 루트>
DF=l2-edge/host/spec02-deploy-agent/Dockerfile
flock /tmp/iiot-docker.lock docker build -f $DF --target test .                              # gofmt, vet, 단위 시험
flock /tmp/iiot-docker.lock docker build -f $DF --target bundlectl -t iiot/bundlectl:dev .   # 번들 도구
flock /tmp/iiot-docker.lock docker build -f $DF --target edge-host -t iiot/edge-host:dev .   # 엣지 호스트 흉내
flock /tmp/iiot-docker.lock l2-edge/host/spec02-deploy-agent/packaging/build-deb.sh 1.0.0    # 운영 빌드 deb → packaging/pkg/
```

단위 시험이 보는 것: 정책 R1–R11, 서명 형식·검증(없는 서명, 다른 키, 다른 다이제스트의 서명, 키 교체), 번들 tar 안전성,
엣지 설정 검증, 렌더링(.env 키, 커넥터 파일, 신뢰 키 정리), 상태 전이, EST 클라이언트(httptest + 모의 서버: 401/403/409/503, mTLS 갱신),
그리고 가짜 docker·메모리 레지스트리·모의 EST 위에서 에이전트 전체 흐름(S2-01–06, 08–14 에 해당하는 시나리오).

## 3. 명령

```
iiot-agent [--root DIR] [--dev] <명령>
  enroll --edge <id> --registry <host[:port]> --ra <https://…> [--token <t>]   0 / 10 토큰 / 11 ID 불일치 / 12 PKI 불가 / 20 번들 오류
         [--plain-http] [--sync-interval 5m] [--health-interval 20s] [--cert-check-interval 24h] [--health-gate 120] [--keep-releases 3] [--no-sync]
  status [--json]      0 = RUNNING 이고 모든 컨테이너 healthy, 1 = 그 밖
  sync                 0 / 20 / 21
  rollback             0 / 22
  renew                0 / 12
  diag --out <file>    0
  run                  데몬 (systemd)
  version
```

- 토큰은 `--token` 을 빼거나 `-` 로 주면 표준 입력에서 읽는다 (`echo $TOKEN | iiot-agent enroll …`). 디스크와 로그에 남기지 않는다.
- `enroll` 은 다시 실행해도 안전하다. 이미 등록된 엣지면 상태만 보여주고 0 으로 끝난다. 다른 ID 로 다시 실행하면 11.
- `--root DIR` (또는 `IIOT_ROOT`): `/etc/iiot`, `/opt/iiot`, `/var/lib/iiot`, `/run/iiot` 앞에 붙는 접두 디렉터리 (시험용).
- `--dev` (또는 `IIOT_DEV=1`): PEM 파일 키(`/etc/iiot/certs/edge.key`), 사설 CA, 평문 HTTP 레지스트리(`--plain-http`)를 허용한다.
  `-tags prod` 로 빌드한 바이너리(deb 에 든 것)는 `--dev` 를 거부한다. `--dev` 로 등록한 `agent.yaml`(`dev: true`)은 `--dev` 없이 실행되지 않는다.

종료 코드 해석 (스펙이 숫자만 정한 곳)

| 코드 | 뜻 |
|---|---|
| 20 | 번들 오류: 레지스트리에 닿지 않음, 서명·정책·`minAgentVer` 거부, 엣지 설정 무효(CONFIG_INVALID), 전에 실패한 다이제스트(재시도 안 함), pull 실패 |
| 21 | 적용 실패: 헬스 게이트 미통과 → 직전 릴리스로 롤백 (첫 적용이면 ENROLLED 로 남음) |
| 22 | 롤백 불가: 직전 릴리스 없음 또는 롤백 실패 |

## 4. 동작 요약 (스펙과 다른 점은 6장)

- **동기화**: 엣지 설정 `iiot/edge-config/{edge 소문자}:current` → 서명 검증 → 스키마·ID 검증 → `ring` 으로 `iiot/edge-bundle:{ring}` → 서명 검증 →
  (메모리에서) 정책 R1–R11, `minAgentVer` → `/opt/iiot/releases/{digest}/` 에 푼다. 서명·정책에 실패한 번들은 디스크에 풀지 않는다.
- **적용 단위**는 (공통 번들 다이제스트, 엣지 설정 다이제스트) 조합이다. 실패한 조합은 `state.json` 의 `failed` 에 적고 다시 시도하지 않는다.
  거부한 번들 다이제스트는 `rejected` 에 사유와 함께 적는다.
- **적용**: 렌더링 → 이미지 레지스트리 고정 확인(`docker compose config --images` 가 모두 `agent.yaml` 의 레지스트리) → `current` 링크 교체 →
  `docker compose pull` → `up -d --wait --wait-timeout {healthGateSeconds} --remove-orphans` → 꺼진 프로파일의 컨테이너 삭제 → 성공 기록, 오래된 릴리스 정리.
  Compose 프로젝트 이름은 `iiot-edge`, 프로젝트 디렉터리는 `/opt/iiot/current`.
- **롤백**: 직전 조합으로 다시 렌더링하고 `up`. 상태 `ROLLED_BACK`.
- **전원 차단**: 적용 전에 `pending` 을 `state.json` 에 적는다. 다음 실행(데몬 기동 또는 `sync`)이 `pending` 을 보면 링크를 적용 완료된 릴리스로 되돌리고,
  반쯤 푼 릴리스를 지우고, 1단계부터 다시 한다.
- **헬스 감시**: `health` 간격마다 컨테이너 상태를 읽어 2회 연속 unhealthy 면 `docker restart` (기본 간격 20초. 스펙 §6.5 의 30초·3회와 다르다. 6장 참고). `/run/iiot/host-metrics.json` 을 임시 파일 + rename 으로 쓴다.
  unhealthy·정지 컨테이너가 있거나 인증서 잔여 7일 이하면 `DEGRADED`.
- **인증서 갱신**: `certCheck` 간격마다 잔여 30일 이하이면 같은 키로 `simplereenroll`(현재 인증서 mTLS) → 파일 교체 → `uplink` 서비스 재시작.
  실패하면 `certRenewFailures` 증가, 503 이면 5분 뒤 재시도.

### 커넥터 파일 형식 (런타임 팀이 읽는다)

`/opt/iiot/current/render/connectors/{deviceId}.yaml` — 장치마다 1개. **edge-config.yaml 의 `devices[]` 항목 하나를 그대로** YAML 매핑으로 쓴다
(키는 계약 라이브러리 `EdgeConfig.Device` 와 같다. 모르는 키도 지우지 않고 그대로 옮긴다). `edgeNodeId`, `groupId` 같은 상위 값은 넣지 않는다.
장치가 설정에서 빠지면 파일도 지운다. 파일은 임시 파일 + rename 으로 바꾼다.

```yaml
# render/connectors/PLC-03.yaml
deviceId: PLC-03
connector: opcua
endpoint: opc.tcp://10.20.3.13:4840
scanIntervalMs: 1000
tags:
  - {tag: weld/current, nodeId: 'ns=3;s="DB10"."Weld"."Current"', type: Float, engUnit: A}
  - {tag: weld/current_sp, nodeId: 'ns=3;s="DB10"."Weld"."CurrentSp"', type: Float, engUnit: A}
command:
  base: 'ns=3;s="DB20"."Cmd"'
  whitelist: [{commandCode: 1201, tag: weld/current_sp, min: 80.0, max: 320.0}]
```

커넥터 설정이나 릴리스가 바뀌었는데 Compose 가 다시 만들지 않은 컨테이너 가운데 `/opt/iiot/` 아래를 마운트한 것은 에이전트가 재시작한다
(bind mount 는 컨테이너 시작 시점의 `current` 링크 대상을 잡고 있기 때문이다). 런타임은 시작할 때 파일을 읽으면 된다.

`render/.env` 는 스펙 00 §9 의 7개 키만 쓴다: `IIOT_REGISTRY`(= `agent.yaml` 의 `registry`), `IIOT_BROKER_URL`, `COMPOSE_PROFILES`,
`IIOT_JOURNAL_RETAIN_HOURS`, `IIOT_JOURNAL_REPLAY_FACTOR`, `IIOT_JOURNAL_REWIND_SECONDS`, `IIOT_CONTRACT_VER`(= `bundle.yaml` 의 `contractVer`).

신뢰 키: 번들 `trust/` 의 `cmd-sign-*.pub` 만 `/etc/iiot/trust/` 로 복사하고, 번들에 없는 `cmd-sign-*.pub` 는 지운다.
`cosign.pub`, `ca-roots.pem` 은 번들이 바꾸지 못한다.

## 5. 시험 키트

```bash
# 사전: 개발 PKI
docker compose -f shared/dev-pki/compose.yaml run --rm pki-init

KIT=l2-edge/host/spec02-deploy-agent/testkit
flock /tmp/iiot-docker.lock $KIT/kit.sh up          # 이미지 빌드, registry + mock-est + edge-host 기동, hello 이미지·번들·설정 게시
echo dev-token-012 | docker exec -i iiot-agent-kit-edge-host-1 \
  iiot-agent enroll --edge WELD-EDGE-012 --registry harbor.p03.local:5000 --ra https://est.p03.local:8443 --plain-http
$KIT/kit.sh edge iiot-agent status
$KIT/kit.sh edge docker ps                          # 안쪽 docker 의 iiot-edge 컨테이너
$KIT/kit.sh push hello-v2 && $KIT/kit.sh edge iiot-agent sync
$KIT/kit.sh push bad-ports && $KIT/kit.sh edge iiot-agent sync     # 종료 코드 20
$KIT/kit.sh token my-token WELD-EDGE-012 600 365    # 모의 EST 에 1회용 토큰 추가 (ttl 초, 인증서 유효일수)
$KIT/kit.sh down

# 수용 시험 전체 (올리기 → 확인 → down -v)
flock /tmp/iiot-docker.lock $KIT/tests/acceptance.sh
```

| 구성 | 내용 |
|---|---|
| `registry` | `registry:2`, 호스트 포트 5001, 키트 네트워크 이름 `harbor.p03.local:5000` (평문 HTTP) |
| `mock-est` | 모의 EST. 호스트 포트 8444, 네트워크 이름 `est.p03.local:8443`. 서버 인증서 `shared/dev-pki/out/est/server.{crt,key}`, 발급 CA `ca.{crt,key}` |
| `edge-host` | 엣지 PC 흉내 (privileged DinD + `iiot-agent`). 아래 5.2 |
| `hello` 번들 | busybox 컨테이너 2개: `uplink`(프로파일 `core`), `collector-opcua`(프로파일 `conn-opcua`). 헬스체크, 다이제스트 고정 |
| `bad` 번들 | `bad-unsigned`(서명 없음), `bad-ports`(R2), `bad-health`(헬스 미통과), `bad-foreign`(다른 레지스트리, R1) |

### 5.1 모의 EST (`iiot/mock-est:dev`)

스펙 00 §7 과 같은 계약이다. 요청 본문은 base64 PKCS#10, 응답은 base64 PKCS#7(certs-only).

| 환경변수 | 뜻 |
|---|---|
| `EST_EDGES` | 등록 목록 `edge:group,…` (기본 `WELD-EDGE-012:HHI-D01-P03`) |
| `EST_TOKENS` | 1회용 토큰 `토큰:엣지[:ttl초[:유효일수]],…` |
| `EST_VALID_DAYS` | 인증서 유효기간 (기본 365) |
| `EST_CA_CERT`, `EST_CA_KEY`, `EST_TLS_CERT`, `EST_TLS_KEY`, `EST_ADDR` | 기본 `/pki/ca.crt`, `/pki/ca.key`, `/pki/est/server.crt`, `/pki/est/server.key`, `:8443` |

| 동작 | 응답 |
|---|---|
| `simpleenroll` 토큰 없음·모름·만료·사용됨 | 401 |
| CSR 의 CN 이 토큰의 엣지와 다르거나 등록 목록에 없음 | 403 (토큰은 소모하지 않는다) |
| 그 엣지에 유효한 인증서가 이미 있음 | 409 |
| `simplereenroll` 클라이언트 인증서 없음 / CN 불일치 | 401 / 403 |
| `POST /admin/pki?available=false` 뒤 | 503 |

시험용 관리 API (인증 없음, 개발 전용): `POST /admin/tokens?token=&edge=&ttl=&validDays=`, `/admin/edges?edge=&group=`, `/admin/reset?edge=`, `/admin/pki?available=`, `GET /admin/state`.

### 5.2 엣지 호스트 컨테이너 (`iiot/edge-host:dev`) — 통합에서 다시 쓰는 법

`docker:27-dind` 위에 `iiot-agent`(개발 빌드, `IIOT_DEV=1`)를 넣은 이미지다. 시작하면 안쪽 `dockerd` 를 띄우고, 신뢰 앵커를 `/etc/iiot/trust` 에 복사하고,
`iiot-agent run` 을 계속 돌린다(끝나면 2초 뒤 다시 띄움 = systemd `Restart=always` 흉내). 번들의 컨테이너는 **안쪽 docker** 에서 돈다.

필요한 것

- `privileged: true` (DinD. 개발 환경 전용)
- 마운트: `shared/dev-pki/out/trust` → `/trust-src` (읽기 전용). `cosign.pub`, `ca-roots.pem` 이 들어 있어야 한다
- 네트워크: 레지스트리와 RA 의 DNS 이름이 풀려야 한다. RA 서버 인증서의 SAN 이 `IIOT_RA` 의 호스트 이름과 같아야 한다
- 안쪽 컨테이너가 닿아야 하는 곳(사이트 브로커, 시뮬레이터)은 안쪽 docker 의 NAT 를 거쳐 edge-host 컨테이너의 네트워크로 나간다.
  안쪽 컨테이너는 Compose 네트워크 DNS 를 edge-host 를 통해 그대로 쓴다 (안쪽 dockerd 가 edge-host 의 resolv.conf 를 물려준다)

| 환경변수 | 뜻 | 통합 값 예 |
|---|---|---|
| `IIOT_REGISTRY` | 레지스트리 `host:port`. 안쪽 dockerd 의 `--insecure-registry` 로도 들어간다 | `harbor.p03.local:5000` |
| `IIOT_REGISTRY_PLAIN_HTTP` | `true`(기본)면 평문 HTTP | `true` |
| `IIOT_RA` | 등록 프록시 URL | `https://est.p03.local:8443` |
| `IIOT_EDGE_ID` | 엣지 ID | `WELD-EDGE-012` |
| `IIOT_ENROLL_TOKEN` / `IIOT_ENROLL_TOKEN_FILE` | 1회용 토큰 | C20 이 발급한 값 |
| `IIOT_AUTO_ENROLL` | `true` 면 시작할 때 `enroll` 실행 (기본 `false`) | `true` 또는 수동 |
| `IIOT_SYNC_INTERVAL`, `IIOT_HEALTH_INTERVAL`, `IIOT_CERT_CHECK_INTERVAL`, `IIOT_HEALTH_GATE` | `agent.yaml` 값 (enroll 때 기록). 비우면 5m / 20s / 24h / 120 | `30s`, `30s`, `1h`, `120` |
| `IIOT_INSECURE_REGISTRIES` | 추가 insecure-registry (공백 구분) | |
| `IIOT_TRUST_SRC` | 신뢰 앵커 원본 (기본 `/trust-src`) | |

통합 compose 예

```yaml
  edge-host:
    image: iiot/edge-host:dev
    build: { context: ., dockerfile: l2-edge/host/spec02-deploy-agent/Dockerfile, target: edge-host }
    privileged: true
    mem_limit: 2g            # 런타임 번들(JVM 여러 개)이 안쪽에서 돈다
    environment:
      IIOT_REGISTRY: harbor.p03.local:5000
      IIOT_RA: https://est.p03.local:8443
      IIOT_EDGE_ID: WELD-EDGE-012
      IIOT_SYNC_INTERVAL: 30s
    volumes:
      - ./shared/dev-pki/out/trust:/trust-src:ro
    networks: [site-dmz, edge-ot]      # 레지스트리·C20·브로커, 시뮬레이터
```

수동 등록과 확인

```bash
echo "$TOKEN" | docker exec -i <edge-host> iiot-agent enroll --edge WELD-EDGE-012 \
  --registry harbor.p03.local:5000 --ra https://est.p03.local:8443 --plain-http
docker exec <edge-host> iiot-agent status          # 0 = RUNNING
docker exec <edge-host> docker ps                  # iiot-edge-* 컨테이너
docker exec <edge-host> cat /run/iiot/host-metrics.json
docker exec <edge-host> tail -f /var/log/iiot-agent.log
```

자동 등록은 `IIOT_AUTO_ENROLL=true` 와 `IIOT_ENROLL_TOKEN` 을 준다. 등록에 실패해도 컨테이너는 떠 있고, 원인을 고친 뒤 위의 수동 명령을 다시 실행하면 된다.
`/etc/iiot`, `/opt/iiot` 는 컨테이너 파일시스템에 있다. 컨테이너를 지우면 등록이 사라지므로(C20 쪽은 409) 유지하려면 볼륨을 붙인다.

번들과 설정 게시 (통합에서도 같은 도구)

```bash
docker run --rm --network <레지스트리가 보이는 네트워크> -v $PWD:/w -v $PWD/shared/dev-pki/out/cosign:/keys:ro iiot/bundlectl:dev \
  push-bundle --dir /w/<번들 디렉터리> --ref harbor.p03.local:5000/iiot/edge-bundle:ring-25 --key /keys/cosign.key --plain-http
docker run --rm --network <…> -v $PWD:/w -v $PWD/shared/dev-pki/out/cosign:/keys:ro iiot/bundlectl:dev \
  push-config --file /w/edge-config.yaml --ref harbor.p03.local:5000/iiot/edge-config/WELD-EDGE-012:current --key /keys/cosign.key --plain-http
```

`push-bundle` 은 정책 위반이 있으면 올리지 않는다(`--no-policy` 로 끔). `push-config` 는 스키마 검증에 실패하면 올리지 않는다(`--no-validate`).
둘 다 표준 출력에 `<registry>/<repo>@sha256:…` 한 줄을 낸다.

## 6. 스펙과 다르게 한 것, 계약에 올릴 후보

### 헬스 감시 기본값 (S2-07 결정, 2026-12-01)

스펙 §6.5 는 "30초마다 확인, unhealthy 3회 연속이면 재시작"이고 §10 의 S2-07 은 "90초 이내 재시작"이다. 둘은 함께 지킬 수 없어서 기본값을 바꿨다.

| 단계 | 스펙 값 | 바꾼 값 | 걸리는 시간 (바꾼 뒤) |
|---|---|---|---|
| Docker 가 unhealthy 로 판정 (번들 헬스체크, 스펙 03) | 10초 × 6회 | 10초 × 3회 (로컬 버스는 5초 × 6회) | 30–40초 (검사마다 타임아웃 3초가 더해진다) |
| C15 가 재시작 결정 | 30초 × 3회 연속 | 20초 × 2회 연속 | 20–40초 |
| 재시작 실행 (`docker restart`) | | | 약 10초 (멈춘 프로세스는 종료 대기 10초를 다 쓴다) |
| 합계 | 120–150초 | | 60–90초. 실측 74초 |

- 연속 횟수를 줄여도 되는 이유: Docker 가 이미 여러 번 연속 실패를 확인한 뒤에 unhealthy 로 바꾼다.
- 지표 파일(`/run/iiot/host-metrics.json`)도 헬스 주기에 맞춰 20초마다 쓰인다. 스펙 00 §9 의 "30초"보다 잦다.
- `agent.yaml` 의 `intervals.health` 로 주기를 바꿀 수 있다. 연속 횟수는 코드 상수(`unhealthyRestart`)다.

| 항목 | 내용 |
|---|---|
| **엣지 설정 저장소 이름은 소문자** | OCI 저장소 이름은 소문자만 된다. `registry:2` 는 `iiot/edge-config/WELD-EDGE-012` 에 404 를 돌려준다(확인함). 에이전트와 `bundlectl` 은 저장소 이름을 소문자로 바꿔 `iiot/edge-config/weld-edge-012` 를 쓴다. **스펙 04 콘솔(Java)도 소문자로 올려야 한다.** 계약 라이브러리 `BundleSpec.configRepo()` 에 올릴 후보 |
| `current` 링크를 바꾸는 시점 | 스펙 §6.3 은 성공 뒤(5단계)에 바꾸지만, 번들이 `/opt/iiot/current/render/…` 를 마운트하므로 `up` 전에 새 릴리스를 가리켜야 컨테이너가 새 설정을 본다. `up` 직전에 바꾸고 실패하면 되돌린다. `deployRev`·`configRev` 기록은 성공 뒤에만 한다 |
| 프로파일에서 빠진 서비스 | `--remove-orphans` 는 compose 파일에 정의된 서비스를 지우지 않는다. `up` 뒤에 켜지지 않은 프로파일의 컨테이너를 에이전트가 지운다 |
| 설정만 바뀐 컨테이너 | 4장 참고: `/opt/iiot/` 를 마운트한 컨테이너를 재시작한다 |
| OCI 받기 | ORAS 라이브러리 대신 Distribution API 를 직접 부른다 (manifest·blob GET/PUT 만 필요). 의존성 2개로 끝난다 |
| 서명 검증 | cosign 라이브러리 대신 CONVENTIONS §8 의 정적 키 검증을 직접 구현했다. payload 의 `docker-reference` 는 보지 않는다(미러 주소가 다를 수 있다). 다이제스트와 서명만 본다 |
| 레지스트리 인증 | 익명 또는 Basic(`IIOT_REGISTRY_USER`/`IIOT_REGISTRY_PASSWORD` 환경변수)만. Harbor 의 토큰(Bearer) 인증 흐름은 없다 |
| CSR 의 SAN | 최초 등록 때 사람이 넣는 값은 4개라 그룹 ID 를 모른다. CSR 은 `CN={edge}` 만 담고, 받은 인증서의 CN 과 SAN URI(`urn:iiot:*:{edge}`), OU = SAN 의 그룹을 확인한다. 갱신 CSR 은 OU 와 SAN URI 를 담는다 |
| 409 | 로컬에 인증서가 있으면 `simplereenroll` 로 전환한다. 없으면 12 로 끝내고 RA 에서 폐기하라고 안내한다 |
| 503 (enroll) | CLI 는 기다리지 않고 12 로 끝낸다(운영자가 다시 실행). 데몬의 갱신은 5분 뒤 재시도한다 |
| `clockOffsetMs` | `chronyc -c tracking` 값. chrony 가 없으면 0 (edge-host 컨테이너는 0) |
| `host-metrics.json` 의 `containers[].name` | Compose 서비스 이름 (`uplink`). 스펙 예시와 같다 |

## 7. 수용 기준

"확인"은 `testkit/tests/acceptance.sh` 를 DinD 엣지 호스트에서 실제로 돌린 결과다. 시간을 줄이려고 간격을 줄였다
(health 5초, 헬스 게이트 30초, certCheck 15초, S2-09 에서 sync 10초). 운영 기본값(20초, 120초, 24시간, 5분)으로 돌린 것은 아니다.

| # | 시험 | 구현 | 확인 | 근거 (acceptance.sh, 단위 시험) |
|---|---|---|---|---|
| S2-01 | 새 PC에서 `enroll` 1회 | 예 | 확인 | 종료 0, RUNNING, 인증서 CN, 컨테이너 2개 healthy, 8초 (hello 번들 기준). `.env` 키·커넥터 파일·재실행·토큰 미저장도 확인 |
| S2-02 | 만료·재사용 토큰 | 예 | 확인 | 없는·만료·재사용 토큰 모두 종료 10, 인증서 없음 |
| S2-03 | 등록값과 다른 ID | 예 | 확인 | 종료 11, 인증서 없음 (PKI 가 다른 CN 을 돌려주는 경우는 단위 시험) |
| S2-04 | 서명 없는 번들 | 예 | 확인 | 종료 20, 릴리스 유지, 디스크에 풀지 않음 |
| S2-05 | 포트 게시 번들 | 예 | 확인 | 종료 20, `R2 … ports is forbidden`. 다른 레지스트리 이미지는 `R1` |
| S2-06 | 헬스 미통과 번들 | 예 | 확인 (게이트 30초) | 종료 21, ROLLED_BACK, 직전 릴리스 healthy, 같은 다이제스트 재시도 안 함. 120초 게이트로는 돌리지 않음 |
| S2-07 | 컨테이너 hang 주입 | 예 | 확인 (운영 기본값: health 20초, 2회 연속) | 2026-12-01 통합 환경에서 실제 런타임 번들의 `uplink` 프로세스를 정지(SIGSTOP)시켜 측정: 36초에 Docker가 unhealthy 판정, 63초에 C15가 재시작 결정, 74초에 재시작 완료. 기준 90초 이내 (6장) |
| S2-08 | 레지스트리 중단 | 예 | 확인 | 종료 20(unreachable), 릴리스·컨테이너 유지, 복구 뒤 새 릴리스 적용 (수동 `sync` 로 확인) |
| S2-09 | 컨테이너를 손으로 삭제 | 예 | 확인 (sync 10초) | 데몬의 주기 동기화가 다시 만든다 |
| S2-10 | 프로파일 변경 | 예 | 확인 | `conn-opcua` 를 끄면 그 컨테이너만 삭제, `uplink` 는 같은 컨테이너. 다시 켜면 추가 |
| S2-11 | 다른 엣지의 설정 번들 | 예 | 확인 | 종료 20, CONFIG_INVALID, `configRev` 유지, 컨테이너 계속 실행. 서명 없는 설정도 같다 |
| S2-12 | 잔여 30일 인증서 | 예 | 일부 확인 | 20일짜리 인증서 → 데몬이 `simplereenroll` 로 갱신, `uplink` 재시작. "데이터 유실 없음"은 hello 번들로 볼 수 없다 |
| S2-13 | 적용 도중 전원 차단 | 예 | 일부 확인 | 적용 중 에이전트와 compose 를 `kill -9` → state.json 이 SYNCING + pending → 다시 `sync` 하면 RUNNING, 링크 일치. 실제 전원 차단은 아님 |
| S2-14 | 지표 파일 | 예 | 확인 (health 5초) | 키·타입이 스펙 00 §9 와 일치, 주기 갱신, 임시 파일 없음 |

마지막 실행 결과: `PASS 78, FAIL 0` (Docker 28.5 호스트, 안쪽 Docker 27, 전체 약 4분). 단위 시험과 `gofmt`·`go vet` 는 `--target test` 빌드에서 통과. deb 는 `packaging/build-deb.sh` 로 만들어지는 것까지 확인 (설치는 해 보지 않음).

## 8. 하지 않은 것

- **TPM / PKCS#11 키 공급자**: 운영 모드(`--dev` 없음)는 `/dev/tpmrm0` 가 없으면 12 로 중단하고, 있어도 "TPM 공급자 미포함"으로 중단한다. `internal/keys` 의 `Provider` 인터페이스에 끼울 자리만 있다. 따라서 운영 빌드로는 등록할 수 없다 (1차 범위는 `--dev`).
- 골든 이미지 실제 빌드, systemd 유닛과 deb 를 실제 호스트에 설치해 돌려 보는 것 (deb 는 만들어지는 것만 확인).
- Harbor 토큰 인증, cosign keyless·투명성 로그.
- S2-12 의 "데이터 유실 없음": hello 번들에는 저널이 없어 볼 수 없다. 런타임 번들과의 통합에서 봐야 한다.
- 운영 기본 간격(120초 게이트, 5분 동기화)으로의 장시간 시험, 실제 전원 차단 시험(프로세스 강제 종료로 대신함).
- rpm 패키지.
