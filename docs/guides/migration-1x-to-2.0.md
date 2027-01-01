# 계약 1.x → 2.0 전환 절차서

| 항목 | 내용 |
|---|---|
| 대상 | 계약 1.0·1.1(v1.0–v2.2 코드)로 돌던 환경을 계약 2.0(현재)으로 올리는 운영자·통합 담당 |
| 결과 | 계약 2.0, 공통 배포 번들 3.1.0, C15 `iiot-agent` 2.1.0, 수집 호스트·C04 3.0.0, 공식 팩 2.0.0 |
| 근거 | `integration/README.md`, `docs/specs-v2.2/B16-collector-generalization.md` §B16-11(일괄 전환)·§4, `docs/specs-v2.2/INTERFACES-v2.3.md` §8–§9, 매뉴얼 3종, [점검 보고서](../specs-v2.3/AUDIT-2026-12-31.md) §5 |
| 확인 범위 | 개발 통합 스택과 엣지 쌍(DinD)에서 한 전환을 절차로 적었다. 운영 설치(골든 이미지, TPM, 사내 PKI)에서의 전환은 해 본 적이 없다 (구현 사양서 2부 B04·B07) |

명령은 모두 저장소 루트에서 실행한다고 본다. 무거운 Docker 작업의 잠금 규칙은 [개발 공통 규약 §2](../../build-support/CONVENTIONS.md)를 따른다.

---

## 0. 먼저 알아 둘 것

| 사실 | 뜻 |
|---|---|
| 계약 2.0은 1.x와 섞어 쓰지 않는다 (N-1 없음, B16 D-1a) | 구성요소를 하나씩 올리는 무중단 전환이 **안 된다**. 사이트 단위로 수집을 멈추는 **일괄 전환**이다 (MUST) |
| 엣지 설정이 `iiot/v1` → `iiot/v2`로 바뀐다 | 옛 필드(`nodeId`, `address`, `words`, `field`, `allowWrite` 등)와 `conn-*` 프로파일은 거부된다. 변환 도구가 있다 (2단계) |
| 수집 드라이버는 읽기 전용, PLC 쓰기는 명령 링크 | 명령을 쓰던 장치에는 `commandLinks`와 장치 `command.link`가 생긴다 (변환기가 넣는다) |
| 어긋난 쪽이 스스로 거부한다 | C15: 번들 `contractVer ≠ 2.0`·`minAgentVer` → 종료 20 (기존 것으로 계속 돔). 사이트 콘솔: `iiot/v1` 설정 게시 거부, 주 버전이 다른 접속 패키지 거부. C09: 헤더 `contractVer`가 다르면 DLQ `E_CONTRACT_VER` |
| 로컬 버스 계정이 엣지별로 바뀌었다 (번들 3.1.0) | 에이전트 2.1.0을 먼저 올려야 한다 (부록 A) |

전환 순서 (위에서 아래로. 되돌릴 수 있는 지점은 7장)

| # | 단계 | 수집 | 걸리는 시간 (개발 PC 기준) |
|---|---|---|---|
| 1 | 준비: 현황 조사, 저널 비우기, 스냅숏 | 유지 | — |
| 2 | 엣지 설정 변환 (미리보기) | 유지 | 엣지당 수 분 |
| 3 | 번들·팩 빌드와 게시 | 유지 | 20–40분 (이미지 빌드) |
| 4 | **수집 중지** → Kafka 영역·허브 전환, 접속 패키지 재발급 | **중지** | 10분 |
| 5 | 사이트 스택 전환, 엣지 설정 저장·게시 | 중지 | 10분 |
| 6 | 엣지 재등록 (에이전트 교체 → 등록 코드로 등록) | 엣지별 재개 | 엣지당 5–10분 |
| 7 | 확인 | 재개 | 10분 |

---

## 1. 준비

### 1.1 현황 조사

```bash
git log --oneline -1                                   # 전환 전 커밋을 적어 둔다 (되돌리기용)
cd l35-dmz/spec04-site-stack/install
export IIOT_SITE_USER=operator IIOT_SITE_PASSWORD=operator      # 개발 계정
./iiot-site edge list                                  # 엣지 ID, 링, 등록 상태
./iiot-site edge config get WELD-EDGE-012 -o /tmp/WELD-EDGE-012.v1.yaml   # 엣지마다 현재 설정을 받아 둔다
cd -
```

| 조사할 것 | 어디서 | 왜 |
|---|---|---|
| 엣지 목록과 각 엣지의 설정(`iiot/v1`) | `iiot-site edge list`, `edge config get` | 2단계 변환 대상 |
| 명령을 쓰는 장치 (`command` 블록, 프로파일 `cmd`) | 받은 설정 파일 | 명령 링크가 필요한 장치 |
| 사내·벤더가 만든 드라이버 (v2.2의 수집 SPI 1 팩) | 레지스트리 미러 `iiot/edge-driver/*` | 수집 SPI 2로 다시 만들어야 한다 ([수집 드라이버 개발자 안내서](driver-developer-guide.md)). 쓰기를 하던 드라이버는 명령 링크 팩으로 나눈다 ([명령 링크 개발자 안내서](cmdlink-developer-guide.md)) |
| 저널에 밀린 데이터 | 엣지 `iiot-agent status`의 `journal` 줄 | 1.3 |

### 1.2 스냅숏

전환은 콘솔 DB의 엣지 설정과 레지스트리 미러의 태그를 덮어쓴다. [백업·복구 안내서](backup-restore.md) §3의 방법으로 아래를 떠 둔다.

| 대상 | 내용 |
|---|---|
| 사이트 콘솔 DB (`iiot-site_pg-data`) | 엣지 등록, v1 엣지 설정, 인증서 이력 |
| 레지스트리 미러 (`iiot-site_registry-data`) | 1.x 번들·팩 (되돌릴 때 필요) |
| Kafka 콘솔 DB와 `catalog/sites.yaml` | 사이트 온보딩 상태 |
| 1.1에서 받아 둔 엣지 설정 파일 | 변환 전 원본 |

### 1.3 저널 비우기 (MUST)

재등록(6단계)은 엣지의 저널을 지운다. 전환 전에 밀린 데이터가 Kafka까지 올라갔는지 확인한다.

```bash
sudo iiot-agent status          # journal 줄: 상태 LIVE, 밀린 행 0 이어야 한다
```

- `HOLD`·`REPLAY`면 브리지·브로커를 정상으로 돌린 뒤 `LIVE`·밀린 행 0이 될 때까지 기다린다.
- 유실이 없었는지 건수로 확인하려면 [Kafka 영역 운영 매뉴얼](../manuals/kafka-manual.md) 6장의 `jid-check`를 쓴다 (계약 1.1 엣지만. 1.0 엣지는 `jid`가 없다).

---

## 2. 엣지 설정 변환 (`iiot/v1` → `iiot/v2`)

같은 규칙을 구현한 도구가 셋 있다 (공용 시험 벡터 `shared/spec00-contract/schemas/test-vectors/migrate`). 이 단계는 **미리보기와 파일 준비**만 한다. 저장·게시는 5단계에서 한다.

| 도구 | 쓰는 때 | 명령 |
|---|---|---|
| `bundlectl migrate-config` | 파일을 바꿀 때 (콘솔 없이, 저장소 안의 예시·시험 설정) | 아래 |
| `iiot-site edge config migrate` | 콘솔 DB에 저장된 설정을 바꿀 때 | 5단계 |
| 사이트 콘솔 D4 `2.0으로 변환` | 화면에서 | [사이트 브로커 운영 매뉴얼](../manuals/site-broker-manual.md) 4장 |

```bash
# bundlectl 이미지가 없으면 만든다
flock /tmp/iiot-docker.lock docker build -f l2-edge/host/spec02-deploy-agent/Dockerfile --target bundlectl -t iiot/bundlectl:dev .

# 파일 변환: 종료 코드 0 = 문제 없음, 3 = 사람이 고칠 곳 있음(출력에 목록), 1 = 오류
docker run --rm -v /tmp:/w iiot/bundlectl:dev \
  migrate-config --file /w/WELD-EDGE-012.v1.yaml -o /w/WELD-EDGE-012.v2.yaml
```

변환기가 하는 일과 사람이 볼 것

| 1.x | 2.0 | 확인할 것 |
|---|---|---|
| `apiVersion: iiot/v1` | `iiot/v2` | — |
| 프로파일 `conn-opcua`·`conn-modbus`·`conn-lora` | `drivers: [{name: opcua}, …]` (프로파일은 `core`, `cmd`만 남음) | 쓰지 않는 드라이버가 들어가지 않았는지 |
| 태그 `nodeId`·`address`·`field` | 태그 `addr` | 값이 그대로 옮겨졌는지 |
| 장치·태그의 프로토콜 고유 값 (`words`, `unitId`, `security` 등) | `params` 아래로 | 키 이름과 표기는 그 팩의 `schema/connector.schema.json`이 정한다 |
| 장치 `command` (명령 영역 주소) | `commandLinks: [{name: …}]` + 장치 `command.link`·`command.base` | 링크 이름이 장치 프로토콜과 맞는지 (`opcua`·`modbus`·`demo`) |
| `allowWrite`, 쓰기 대행 설정 (v2.2) | 삭제 | 그 드라이버로 쓰던 장치는 명령 링크로 바꿔야 한다 |
| 변환기가 정하지 못한 것 | 출력의 "문제" 목록 (종료 3) | **하나씩 손으로 고친다.** 문제가 남으면 5단계의 `--apply`가 저장하지 않는다 |

- 변환 결과는 팩 스키마 검사를 아직 받지 않았다. 스키마 검사는 미러에 2.0 팩이 올라간 뒤(3단계) 콘솔이 한다.
- 저장소 안의 설정(예시, 시험 키트)은 이미 v2다 (INTERFACES-v2.3 §9). 자체 브랜치에 v1 설정이 남아 있으면 같은 명령으로 바꾼다.

---

## 3. 번들·팩 빌드와 게시

코드를 계약 2.0 커밋으로 올린 뒤 번들 CI를 돌린다. 수집은 아직 1.x로 돌고 있다 — 링 태그가 옮겨져도 1.x 에이전트는 새 번들을 종료 20(`minAgentVer`)으로 거부하고 기존 것으로 계속 돈다.

```bash
git fetch && git checkout main          # 계약 2.0이 들어 있는 커밋 (ce5ed08 이후)

# 번들 CI: build → push → drivers → cmdlinks → assemble → check → publish (안에서 /tmp/iiot-docker.lock 을 잡는다)
REGISTRY=localhost:5000 RING=ring-5 \
  l2-edge/containers/spec03-edge-runtime/bundle/ci/build-bundle.sh
```

| 게시되는 것 | 저장소 | 서명 키 |
|---|---|---|
| 이미지 5종 (`collector-host` 3.0.0, `cmd-agent` 3.0.0 등) | `iiot/<이름>:<버전>` | — (번들이 다이제스트로 고정) |
| 공식 수집 드라이버 팩 2.0.0 `opcua`·`modbus`·`lora`·`demo` | `iiot/edge-driver/{이름}:2.0.0`, `:{RING}` | 드라이버 서명 키 |
| 공식 명령 링크 팩 2.0.0 `opcua`·`modbus`·`demo` | `iiot/edge-cmdlink/{이름}:2.0.0`, `:{RING}` | 드라이버 서명 키 |
| 공통 배포 번들 3.1.0 | `iiot/edge-bundle:v3.1.0`, `:{RING}` | 번들 서명 키 (`cosign`) |

- 엣지가 쓰는 링이 `ring-25`·`ring-100`·`ring-cmd`면 그 링으로도 게시한다: `RING=ring-25 …/build-bundle.sh drivers cmdlinks assemble check publish` (이미지는 다시 만들지 않는다).
- 사내·벤더 드라이버는 SPI 2로 다시 만든 팩을 `bundlectl push-driver`·`push-cmdlink`로 올린다 (안내서 2종의 "게시" 절).
- 확인:

```bash
curl -s http://localhost:5000/v2/iiot/edge-bundle/tags/list          # v3.1.0 과 링 태그
docker run --rm --network host -v "$PWD/shared/dev-pki/out/trust:/trust:ro" iiot/bundlectl:dev \
  verify --ref localhost:5000/iiot/edge-bundle:ring-5 --pub /trust/cosign.pub --plain-http
```

---

## 4. 수집 중지 → Kafka 영역·허브 전환

여기부터 수집이 멈춘다. 엣지는 그대로 두고(저널에 쌓인다 — 72시간 보존. 다만 6단계에서 지워지므로 길게 끌지 않는다) 위쪽부터 바꾼다.

### 4.1 개발 통합 스택 (한 PC)

통합 스택은 `up.sh`가 4–5단계를 한 번에 한다.

```bash
integration/edges.sh ls                       # 떠 있는 엣지 쌍 확인
integration/edges.sh down WELD-EDGE-013 -v    # 1.x로 등록된 쌍은 볼륨·콘솔 등록까지 지운다 (B16-11 3단계)
integration/down.sh                           # 데이터는 남기고 내린다 (콘솔 DB의 v1 설정을 변환하려면 -v 를 주지 않는다)
integration/up.sh                             # 계약 2.0 코드로 다시 올린다 (이미지 빌드 포함)
```

`up.sh`는 Kafka 카탈로그를 2.0으로 적용하고, 사이트를 다시 온보딩해(멱등) 접속 패키지(`contractVer 2.0`)를 `integration/.run/bridge-conn.json`에 받아 사이트 스택에 넘긴다. 이어서 5.2로 간다.

### 4.2 영역을 따로 운영할 때

```bash
# (1) Kafka 영역: 새 코드로 다시 설치하고 카탈로그를 적용한다 (토픽 데이터는 남는다)
cd l4-it/spec05-kafka-area/install
flock /tmp/iiot-docker.lock ./iiot-kafka install -f kafka-area.yaml --apply
./iiot-kafka check                             # 카탈로그 차이 0 이어야 한다 (차이가 있으면 종료 1)

# (2) 접속 패키지 재발급: onboard 는 멱등이라 이미 있는 사이트는 빠진 토픽·ACL만 채우고 패키지를 다시 준다
./iiot-kafka onboard HHI-D01-P03 -o kafka-connection-HHI-D01-P03.json
grep -o '"contractVer": *"[^"]*"' kafka-connection-HHI-D01-P03.json      # "2.0"
cd -
```

| 확인 | 기대 |
|---|---|
| Kafka 콘솔 K1 "계약 버전 일치" | `kafka-area.yaml`·`catalog/topics.yaml`의 `contractVer`가 `2.0` |
| 사이트별 토픽 | 8개 (v2.2에서 리더 토픽 `iiot.bridge.leader.{site}`이 더해졌다. 1.0에서 올라오면 7 → 8) |
| 접속 패키지 `topics` | 쓰기에 리더 토픽, 읽기에 리더 토픽과 `iiot.device.birth.{site}`가 들어 있다 |

```bash
# (3) 허브 서비스·stub: 새 이미지로 다시 올린다 (C09가 계약 2.0만 받는다)
IT_NETWORK=iiot-it docker compose -f l4-it/hub-services/deploy/compose.yaml up -d --build
STUB_HUB_SERVICES=true STUB_C13_URL=http://c13-registry:8080 IT_NETWORK=iiot-it \
  docker compose -f l4-it/hub-stubs/deploy/compose.yaml up -d --build
```

- 접속 패키지에는 개인 키가 없다. 브리지 인증서(`bridge-{site}`)는 그대로 쓴다.
- 전환 창 동안 1.x 브리지가 계속 보내면 C09가 `E_CONTRACT_VER`로 DLQ에 넣는다. 5단계를 바로 이어서 한다.

---

## 5. 사이트 스택 전환, 엣지 설정 저장·게시

### 5.1 사이트 스택 (영역을 따로 운영할 때)

```bash
cd l35-dmz/spec04-site-stack/install
# site.yaml 의 bridge.kafka.packageFile 이 4.2에서 받은 패키지를 가리키게 하거나, 설치 뒤 콘솔 D1 마법사 3단계에서 올린다
flock /tmp/iiot-docker.lock ./iiot-site install -f site.yaml --dev      # 개발 설치. 운영 설치는 --dev 없이 (아키텍처 §11.7)
./iiot-site status
cd -
```

- `--dev` 없이 설치하면 개발 비밀값·개발 계정·`--stubs`를 거부한다 (종료 2). 운영 설치는 `secretsFile`(0600)에 비밀값 5개와 `CONSOLE_USERS`(`{bcrypt}` 해시)가 있어야 한다 ([사이트 브로커 운영 매뉴얼](../manuals/site-broker-manual.md) 11.1). 개발 스택을 올리던 스크립트에 `--dev`가 빠져 있으면 여기서 멈춘다.
- 옛 접속 패키지(`contractVer: 1.x`)를 그대로 두면 마법사 3단계가 "호환 안 됨"으로 거부한다. 4.2의 새 패키지를 올린다.
- 사이트 스택만 다시 설치했으면 망 연결을 복구한다 (`integration/README.md` "사이트 스택만 다시 설치했을 때").

### 5.2 엣지 설정 변환·저장·게시 (엣지마다)

콘솔 DB에는 아직 `iiot/v1` 설정이 있다. 읽히지만 게시는 거부된다.

```bash
cd l35-dmz/spec04-site-stack/install
export IIOT_SITE_USER=operator IIOT_SITE_PASSWORD=operator

./iiot-site edge driver list --refresh         # 미러의 2.0 팩이 카탈로그에 보이는지 (3단계 결과)
./iiot-site cmdlink list --refresh

./iiot-site edge config migrate WELD-EDGE-012              # 미리보기 (저장하지 않음. 문제가 있으면 종료 1)
./iiot-site edge config migrate WELD-EDGE-012 --apply      # 문제가 없으면 저장 (게시는 따로)
# 2단계에서 손으로 고친 파일이 있으면 그것을 넣는다:
#   ./iiot-site edge config put WELD-EDGE-012 -f /tmp/WELD-EDGE-012.v2.yaml

./iiot-site edge validate WELD-EDGE-012        # 계약 2.0 + 팩 스키마. 장치·경로별 오류가 나오면 고친다
./iiot-site edge publish WELD-EDGE-012         # 서명해서 미러에 게시
cd -
```

| 오류 | 뜻 | 조치 |
|---|---|---|
| `field nodeId is not allowed in iiot/v2; use addr` 등 | 옛 필드가 남았다 | `migrate --apply`를 다시, 또는 파일을 고쳐 `config put` |
| `devices[PLC-07]` / `params.unitId` … | 팩 스키마 위반 | 그 팩의 스키마에 맞춘다 (D11 또는 `edge driver show NAME`) |
| 카탈로그에 없는 팩 | 미러에 그 드라이버·링크 팩이 없다 | 3단계 게시, `--refresh` |
| `commandLinks`는 `cmd` 프로파일 필요 | 명령 장치가 있는데 `cmd` 프로파일이 없다 | `profiles: [core, cmd]` |

---

## 6. 엣지 재등록

1.x로 등록된 엣지는 **에이전트를 바꾸고 새 등록 코드로 다시 등록**한다. 1.x 에이전트는 3.x 번들을 받지 못한다. 2.x 에이전트가 1.x의 릴리스·저널을 이어 쓰는 경로는 만들지도 시험하지도 않았으므로, 지우고 다시 등록한다 (B16-11 3단계).

### 6.1 개발 엣지 쌍

```bash
integration/edges.sh stop-direct                     # up.sh 가 직접 띄운 WELD-EDGE-012 런타임을 내린다 (같은 ID·메모리)
IIOT_REBUILD=1 integration/edges.sh up WELD-EDGE-013 # 엣지 호스트 이미지(에이전트 2.1.0)를 다시 만들고 → 콘솔 등록·설정 게시 → 등록 코드 → enroll --site
integration/edges.sh status WELD-EDGE-013
```

4.1에서 `down … -v`로 지우지 않은 쌍이 남아 있으면 먼저 `integration/edges.sh down EDGE -v`를 한다 (`-v`가 콘솔 등록을 지우며 인증서를 폐기하므로 같은 ID로 다시 올릴 수 있다).

### 6.2 엣지 PC (등록 코드)

```bash
# (사이트) 폐기 + 새 등록 코드. 옛 인증서가 살아 있으면 등록이 409 이므로 재발급을 쓴다
cd l35-dmz/spec04-site-stack/install
./iiot-site edge reissue WELD-EDGE-014               # 8자 등록 코드와 사이트 주소가 나온다 (콘솔 D4 `재발급`과 같다). 코드는 24시간
cd -

# (엣지 PC) 1) 옛 등록과 데이터를 지운다 — 엣지 ID를 그대로 입력해야 진행한다
sudo iiot-agent unenroll --purge

# 2) 에이전트를 2.1.0으로 바꾼다 (deb 만들기는 저장소에서)
#    flock /tmp/iiot-docker.lock l2-edge/host/spec02-deploy-agent/packaging/build-deb.sh
#    → packaging/pkg/iiot-agent_2.1.0_amd64.deb 를 엣지 PC로 옮겨 설치한다
sudo dpkg -i iiot-agent_2.1.0_amd64.deb
iiot-agent version                                   # 2.1.0

# 3) 등록 — 사이트 주소와 등록 코드만 넣는다 (사전 점검은 enroll 이 인증서를 받기 직전에 스스로 한다)
sudo iiot-agent enroll --site 10.30.1.10             # 주소는 재발급 결과에 나온 값. 코드는 물으면 입력

# 4) 명령을 받는 엣지면 현장 승인 뒤 스위치를 켠다 (설치·purge 뒤에는 disabled 다)
sudo iiot-agent local cmd-switch on
```

- 운영 빌드(deb, `-tags prod`)는 TPM 키 공급자가 없어 등록이 종료 12로 멈춘다. 지금 등록할 수 있는 것은 개발 빌드(`--dev`)뿐이다 ([엣지 운영 매뉴얼](../manuals/edge-manual.md) 2.1). deb 설치는 만들어지는 것까지만 확인했다.
- 등록 방법은 등록 코드 하나뿐이다. 예전의 등록 꾸러미(`enroll --pack`)와 토큰 직접 입력(`enroll --edge …`)은 2027-01-02에 없앴으므로, 그렇게 등록하던 엣지도 등록 코드로 바꾼다.
- `reenroll --site 주소`(저널·릴리스 유지)는 **2.x 안에서** 키·인증서만 바꿀 때 쓴다. 1.x → 2.0 전환에는 쓰지 않는다.

| `enroll` 종료 | 뜻 | 조치 |
|---|---|---|
| 0 | 등록·첫 적용 완료 | `status`가 `RUNNING` |
| 10 / 11 | 등록 코드가 틀림·만료·사용됨·무효 / 엣지 ID 불일치 | 새 등록 코드 / ID 확인 |
| 12 | 사이트에 닿지 않음·PKI 불가, 또는 옛 인증서가 살아 있음(409) | 주소·상위망·시계 확인. 409면 콘솔에서 `재발급` |
| 20 | 번들·설정·팩 거부 | `sync` 출력의 사유. 설정이면 5.2로, `minAgentVer`면 에이전트 버전 |
| 21 | 헬스 게이트 실패 | `iiot-agent logs`, 설비 연결 |
| 30 | 사전 점검 실패 (`enroll`이 스스로 점검) | 출력된 표의 FAIL 줄을 고치고 같은 코드로 다시 |

---

## 7. 확인

### 7.1 통합 스택

```bash
integration/check.sh --cmd         # 기대: 통과 9, 실패 0. 명령이 C04 opcua 명령 링크로 VERIFIED
```

### 7.2 구간별

| 구간 | 명령·화면 | 기대 |
|---|---|---|
| 엣지 | `sudo iiot-agent status` | `RUNNING`, 컨테이너 모두 healthy, `drivers`·`cmdlinks`에 2.0.0 팩 다이제스트 |
| 엣지 | `sudo iiot-agent driver ls`, `cmdlink ls` | 설정에 적은 팩이 healthy |
| 엣지 | `sudo iiot-agent version`, `status`의 번들 버전 | 2.1.0 / 3.1.0 |
| 사이트 | 콘솔 D3 | 엣지 온라인, D4 설정 `유효`·게시됨 |
| 사이트 | 콘솔 D1 마법사 3단계 | 접속 패키지 `contractVer 2.0`, 쓰기·읽기 토픽 모두 있음 |
| Kafka | 콘솔 K7에서 `iiot.raw.{site}` 조회 | 헤더 `contractVer` = `2.0`, `jid`·`tier` 있음 |
| Kafka | 콘솔 K1, `iiot-kafka check` | 계약 버전 일치, 카탈로그 차이 0 |
| 허브 | `curl -s localhost:3005/api/overview` | `birthReady: true`, `stdProduced` 증가, `dlqProduced`가 늘지 않음 |
| 허브 | 콘솔 K8 DLQ | 전환 뒤 시각의 `E_CONTRACT_VER`가 없음 (전환 창에 들어온 것은 남아 있을 수 있다) |
| 명령 | `l4-it/spec05-kafka-area/install/iiot-kafka testkit cmd-pub --dev --site HHI-D01-P03 --edge WELD-EDGE-013 --device PLC-03 --tag weld/current_sp --value 245.0 --value-type Float` | `iiot.cmd.result`에 `RECEIVED → EXECUTED → VERIFIED` (스위치가 꺼져 있으면 `E_LOCAL_DISABLED`) |
| 유실 | `jid-check` ([Kafka 영역 운영 매뉴얼](../manuals/kafka-manual.md) 6장) | `summary: OK` |

수용 기준으로는 S6-01(엣지 쌍 등록), S3-35(명령 링크 왕복), S4-26·S4-27(스키마 위반 거부, 2.0 변환), S6-07(드라이버 무재시작 추가)에 해당한다 (구현 사양서 §9.3).

---

## 8. 되돌리기

N-1 지원이 없으므로 **구성요소 하나만 1.x로 내릴 수 없다.** 되돌리기는 환경 전체를 전환 전 스냅숏으로 돌리는 것이다.

| 어디까지 했나 | 되돌리는 방법 | 잃는 것 |
|---|---|---|
| 1–2단계 (준비, 변환 미리보기) | 할 것 없음 | 없음 |
| 3단계 (번들·팩 게시) | 링 태그를 1.x 번들로 되돌린다: 1.x 커밋에서 번들 CI의 `publish` 단계를 다시 돌리거나, 레지스트리 미러 볼륨을 스냅숏으로 복구. 1.x 에이전트는 새 번들을 거부하고 있었으므로 엣지에는 영향이 없다 | 없음 |
| 4–5단계 (Kafka·허브·사이트 전환, 엣지는 아직 1.x) | 스택을 내리고(`integration/down.sh`) 코드를 전환 전 커밋으로 돌린 뒤, 사이트 콘솔 DB·레지스트리 미러·Kafka 콘솔 DB를 스냅숏으로 복구하고 다시 올린다 ([백업·복구 안내서](backup-restore.md) §4). 접속 패키지는 1.x 콘솔에서 다시 받는다 | 전환 창 동안의 수집 (엣지 저널에 남아 있으면 복귀 뒤 재전송) |
| 6단계 (엣지 재등록을 시작함) — **돌아올 수 없는 지점** | 재등록한 엣지는 저널·릴리스가 지워졌고 옛 인증서가 폐기됐다. 그 엣지를 1.x로 돌리려면 1.x 에이전트를 다시 설치하고 1.x 환경에서 새로 등록해야 한다 | 그 엣지의 저널, 인증서 |

| 규칙 | 수준 |
|---|---|
| 6단계는 4–5단계의 확인(7.2의 사이트·Kafka·허브 행)이 끝난 뒤, 엣지 한 대로 먼저 한다 | MUST |
| 첫 엣지의 7장 확인이 끝나기 전에는 나머지 엣지를 재등록하지 않는다 | MUST |
| 스냅숏은 전환이 끝나고 7장 확인을 마친 뒤 지운다 | SHOULD |
| 다른 사이트·다른 CA의 스냅숏을 가져다 복구하지 않는다 (백업·복구 안내서 §5) | MUST |

---

## 부록 A. 계약 2.0 안에서의 올림: 번들 3.0.0 → 3.1.0, 에이전트 2.0.0 → 2.1.0

이미 계약 2.0(번들 3.0.0, 에이전트 2.0.0)으로 돌고 있는 엣지는 재등록 없이 올린다. 바뀌는 것은 로컬 버스 계정뿐이다 (아키텍처 §11.5).

| # | 할 일 | 명령 | 확인 |
|---|---|---|---|
| 1 | **에이전트를 먼저 2.1.0으로** | 엣지 PC: 새 deb 설치(위 6.2의 2) 뒤 서비스 재시작. 개발 엣지 쌍: `integration/edges.sh down EDGE` → `IIOT_REBUILD=1 integration/edges.sh up EDGE` (볼륨이 남아 있어 재등록하지 않는다) | `iiot-agent version` = 2.1.0, `status` `RUNNING` (3.0.0 번들 그대로) |
| 2 | 번들 3.1.0 게시 | `REGISTRY=… RING=… …/bundle/ci/build-bundle.sh` | `iiot/edge-bundle:v3.1.0`, 번들 tar에 `credentials/` 없음 (CI `check` 단계가 본다) |
| 3 | 동기화 | 자동 5분 또는 `sudo iiot-agent sync` | 번들 교체라 서비스가 모두 다시 만들어진다 (수 초 끊김, 저널이 흡수). `/var/lib/iiot/agent/localbus/`에 `c03`·`c04`·`c05`·`c01-{드라이버}` 생성 |

- 순서를 바꾸면(번들 먼저) 2.0.0 에이전트가 3.1.0 번들을 종료 20(`minAgentVer`)으로 거부하고 3.0.0으로 계속 돈다. 해는 없고, 에이전트를 올리면 다음 동기화에서 적용된다.
- 2.1.0 에이전트는 3.0.0 번들도 돌린다. 링을 나눠 번들을 천천히 올려도 된다.
- 사이트 스택은 새 코드로 다시 설치한다 (`iiot-site install … --dev`). 운영 설치 거부 규칙과 접속 금지 규칙이 들어간다. 콘솔 DB는 그대로 쓴다.
- 되돌리기: 링 태그를 3.0.0 번들로 되돌리면 2.1.0 에이전트가 3.0.0을 적용한다 (번들의 고정 계정을 다시 쓴다). 에이전트는 내리지 않아도 된다.

## 부록 B. 전환 점검표

| ☐ | 항목 |
|---|---|
| ☐ | 전환 전 커밋과 엣지 목록을 적었다 |
| ☐ | 모든 엣지의 v1 설정을 파일로 받았다 |
| ☐ | 사이트 콘솔 DB, 레지스트리 미러, Kafka 콘솔 DB 스냅숏을 떴다 |
| ☐ | 모든 엣지의 저널이 `LIVE`·밀린 행 0이다 |
| ☐ | 사내·벤더 드라이버를 SPI 2 팩(+ 필요하면 명령 링크 팩)으로 다시 만들었다 |
| ☐ | 변환 미리보기의 "문제"가 0이거나 손으로 고친 파일이 있다 |
| ☐ | 번들 3.1.0과 2.0.0 팩이 엣지가 쓰는 링에 있다 |
| ☐ | Kafka 카탈로그 차이 0, 접속 패키지 `contractVer 2.0` |
| ☐ | 사이트 콘솔 마법사 3단계 통과, 모든 엣지 설정이 `유효`·게시됨 |
| ☐ | 첫 엣지 재등록 뒤 7장 확인을 마쳤다 |
| ☐ | 나머지 엣지 재등록, 명령 스위치는 현장 승인 뒤에만 켰다 |
| ☐ | `check.sh --cmd` 9/0 (통합 스택) 또는 7.2 표 전체 |
