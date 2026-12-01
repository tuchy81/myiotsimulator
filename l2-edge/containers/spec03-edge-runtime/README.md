# 스펙 03. 엣지 런타임 (C01–C05, 업링크 저널)

기준 문서: `docs/specs-v1.0/iiot-spec-03-edge-runtime-v1.0.md`, `iiot-spec-00-interface-contract-v1.0.md` (IF-1, IF-2, IF-3, IF-6, IF-7), `build-support/CONVENTIONS.md`.

설비 값을 읽어 Sparkplug B로 사이트 브로커에 올리고, 검증된 명령만 설비에 쓴다. 산출물은 컨테이너 이미지 5종과 공통 배포 번들이다.

## 1. 구성

```
spec03-edge-runtime/
  settings.gradle.kts, build.gradle.kts   Gradle 빌드 (계약 라이브러리는 includeBuild)
  edge-common/     서비스 공용: LocalBus(로컬 버스 클라이언트), ConnectorFiles(커넥터 설정 읽기), ModbusCodec, InternalApi
  localbus/        C02 로컬 버스 이미지 (Mosquitto 설정, ACL, 계정 생성 entrypoint)
  collector/       C01 수집 커넥터 (드라이버 opcua · modbus · lora, 이미지 하나)
  uplink/          C03 업링크 에이전트 + 업링크 저널 (journal/, UplinkEngine 상태 기계)
  cmd-agent/       C04 명령 에이전트 (G4Verifier, plc/Handshake, OPC UA·Modbus PlcLink, History)
  health-agent/    C05 헬스·섀도 에이전트 (SysBuilder, ShadowPolicy)
  testkit/         시험 키트: 사이트 스텁, 명령 시험 서명기, 저널 검사기, 번들 정책 검사, 가짜 PLC
    site-broker/   사이트 스텁 브로커(Mosquitto mTLS) 설정과 ACL
  docker/          edge-java.Dockerfile(서비스 이미지), entrypoint.sh(쓰기 디렉터리 소유권 → uid 1001)
  bundle/          공통 배포 번들 원본: bundle.yaml, compose.yaml, config/, trust/, ci/build-bundle.sh
  dev/             개발 모드: compose.dev.yaml, .env.example(가짜 PLC)·.env.sim.example(시뮬레이터), 커넥터 설정 예, up.sh, smoke.sh
```

| 서비스 | 이미지 | 프로파일 | 모듈 | 하는 일 |
|---|---|---|---|---|
| `localbus` | `iiot/mosquitto:dev` | `core` | `localbus/` | 1883, 서비스별 계정(c01·c03·c04·c05), 스펙 00 §4 표대로 ACL, 영속, 큐 10,000 |
| `uplink` | `iiot/uplink-agent:dev` | `core` | `uplink` | 인증서 SAN에서 ID → 로컬 버스 구독 → 저널 → Sparkplug 전송 (LIVE·HOLD·REPLAY) |
| `health` | `iiot/health-agent:dev` | `core` | `health-agent` | 60초마다 `local/v1/sys`, 섀도 desired 적용·reported 발행 |
| `cmd` | `iiot/cmd-agent:dev` | `cmd` | `cmd-agent` | G4 검증 1–7, PLC 핸드셰이크, HB_EDGE, 재읽기, 이력 24시간 |
| `collector-opcua` · `-modbus` · `-lora` | `iiot/collector:dev` | `conn-*` | `collector` | 드라이버별 수집, birth → conn → raw(변경분) |
| (시험 키트) | `iiot/edge-testkit:dev` | — | `testkit` | 개발 환경 전용 |

모든 Java 서비스는 컨테이너 안 8080에서 `/actuator/health`(준비 전 503)와 `/actuator/prometheus`를 제공한다.

### 동작 요약

- **C01**: 커넥터 설정 디렉터리에서 자기 드라이버(`COLLECTOR_DRIVER`)의 장치만 골라 장치마다 전용 스레드로 수집한다. 기동·재연결 때 `birth` → `conn(true)`, 주기마다 변경된 태그만 `raw` 1건, 끊기면 `conn(false, reason)` 뒤 1초–30초 지수 백오프. `ts`는 엣지 수신 시각이다. OPC UA는 구독(samplingInterval = scanIntervalMs), Modbus는 폴링(연속 주소 묶음), LoRa는 LNS 브로커 구독(devEUI 대문자 = device_id, 등록된 devEUI만, `ts` = LNS 수신 시각, `rssi`·`snr`·`battery` 태그, 기대 주기 × 3 무수신이면 `conn(false)`).
- **C03**: 로컬 버스에서 받은 raw·birth·conn·sys를 모두 저널에 쓴 뒤 상태에 따라 보낸다. 명령·ACK·섀도는 저널을 거치지 않는다.
  - 저널: `/var/lib/iiot/buffer/seg-YYYYMMDDHH.db`(UTC 1시간에 1개) + `cursor.db`. WAL, synchronous NORMAL, 1초 또는 500건마다 커밋, `retainHours` 보존, 파티션 95%(또는 개발용 `UPLINK_JOURNAL_MAX_BYTES`)를 넘으면 오래된 세그먼트부터 삭제하고 `buffer_dropped_total` 증가.
  - LIVE: 쓰고 바로 전송. HOLD(연결 끊김·STATE offline): 쓰기만, 커서 정지. REPLAY(복귀): NBIRTH·DBIRTH → 커서를 끊긴 시각 − `rewindSeconds`로 되감음 → 새 기록은 바로, 밀린 기록은 `is_historical=true`로 (실시간 유입률 × `replayFactor`) 이하 속도로 전송. 커서는 1초마다 저장.
  - Sparkplug: NBIRTH(seq 0, bdSeq, `Node Control/Rebirth`, `_sys/*` 정의) → DBIRTH(alias, engUnit, Quality) → DDATA(alias만, 256KB 초과 시 분할) → DDEATH. NCMD Rebirth면 전부 재발행. client id `edge-{E}`, Will = NDEATH(QoS 1), 재접속 1–60초 + 지터 ±20%.
- **C04**: `RECEIVED` → G4(1 서명·kid, 2 대상, 3 만료, 4 중복, 5 로컬 스위치, 6 화이트리스트, 7 precondition) → 스펙 00 §3.3 핸드셰이크(ACK·NAK 2초) → `EXECUTED` → 대상 태그 재읽기 → `VERIFIED` 또는 `E_READBACK`. 장치마다 직렬 실행기라 한 번에 한 명령만 실행하고, 기다리다 TTL이 지나면 `EXPIRED`. `HB_EDGE`는 장치마다 1초에 한 번.
- **C05**: `/run/iiot/host-metrics.json`(C15) + C03 저널 지표 + `local/v1/conn` + C01 오류 수·수집 시각 + C04 스위치 상태를 모아 `local/v1/sys`로 낸다. 섀도는 `scanIntervalMs`와 `logLevel`만 적용하고 나머지 키는 `NOT_ALLOWED`로 보고한다.

## 2. 빌드와 단위 시험

호스트에 Gradle이 없다. 규약대로 컨테이너에서, 잠금을 잡고 한다 (컨텍스트는 저장소 루트).

```bash
# 단위 시험 (모듈: edge-common 제외 5개)
for m in uplink collector cmd-agent health-agent testkit; do
  flock /tmp/iiot-docker.lock docker build -f build-support/docker/java.Dockerfile --target test \
    --build-arg SPEC_DIR=l2-edge/containers/spec03-edge-runtime --build-arg MODULE=$m .
done

# 이미지 5종 + 시험 키트
l2-edge/containers/spec03-edge-runtime/bundle/ci/build-bundle.sh build
```

서비스 이미지는 `docker/edge-java.Dockerfile`로 만든다. 공용 `java.Dockerfile`과 같은 구조에 (1) 진입점이 root로 시작해 `/var/lib/iiot/buffer`, `/var/lib/iiot/cmd`의 소유권을 맞춘 뒤 uid 1001로 내려가고 (2) 실행 인자를 jar에 넘기는 것만 다르다.

| 단위 시험 | 내용 |
|---|---|
| `uplink` `JournalTest` | 시간별 세그먼트, 경계 넘어 읽기, 500건 커밋, 커서·메타 재기동 유지, 되감기, 보존 삭제, 용량 삭제와 `dropped` 누적 |
| `uplink` `UplinkEngineTest` | STATE online 전 발행 없음, BIRTH 순서·alias·seq(순환·Rebirth 0), HOLD → REPLAY(`is_historical`, 유실·중복 0), 재접속 10초 재전송, 재전송 속도 한도, DDEATH·DBIRTH, 태그 구성 변경, NDATA, 명령·ACK 저널 우회, 재기동 복원, 256KB 분할 |
| `collector` `CollectorTest` | 변경 감지, StatusCode → 품질, Modbus 묶음·big-endian, 커넥터 파일 읽기, birth → conn → raw 순서, LoRa 등록 devEUI·LNS 시각·무수신 감시 |
| `cmd-agent` `CommandAgentTest` | 수락 흐름과 핸드셰이크 쓰기 순서, 사유 코드 10종, G4 검사 순서, 동시 실행 제한·EXPIRED, 가짜 PLC 인터록(NAK 4·5·9, 같은 SEQ), 신뢰 키·스위치·이력 24시간 |
| `health-agent` `HealthAgentTest` | 지표 조립(시각 오차 반영), 없는 출처는 생략, 섀도 허용 항목 |
| `testkit` `TestkitTest` | **번들 정책 검사(S3-16)**: `bundle/compose.yaml` 위반 0건, 규칙별 위반 감지, `compose.dev.yaml` 비포함. 명령 서명기, 저널 검사기 |

## 3. 개발 모드 (C15 없이 실행)

```bash
cd l2-edge/containers/spec03-edge-runtime
docker compose -f shared/dev-pki/compose.yaml run --rm pki-init        # (저장소 루트에서, 한 번만) 개발 PKI
bundle/ci/build-bundle.sh build                                       # :dev 이미지

flock /tmp/iiot-docker.lock dev/smoke.sh                              # 가짜 PLC(Modbus): 올리기 → 확인 → down -v (약 5분)
SMOKE_TARGET=sim flock /tmp/iiot-docker.lock dev/smoke.sh             # 스펙 01 시뮬레이터(OPC UA, iiot/equipment-simulator:dev)
# 또는 직접
dev/up.sh up -d      # = docker compose --env-file dev/.env.example -f bundle/compose.yaml -f dev/compose.dev.yaml up -d
dev/up.sh down -v
```

| 항목 | 개발 모드 (`dev/compose.dev.yaml`) | 운영 (`bundle/compose.yaml`) |
|---|---|---|
| 이미지 | `iiot/<name>:dev` | `${IIOT_REGISTRY}/iiot/<name>@sha256:…` |
| 인증서·키 | `shared/dev-pki/out/edges/WELD-EDGE-012/client.{crt,key}`, `ca.crt` → `/etc/iiot/certs/edge.{crt,key}`, `ca.crt` | `/etc/iiot/certs` (C15가 `edge.crt`, `ca.crt`, 개발 모드 `edge.key`를 둔다) |
| 신뢰 키 | `shared/dev-pki/out/trust` | `/etc/iiot/trust` |
| 로컬 스위치 | `dev/local/cmd-switch` | `/etc/iiot/local/cmd-switch` |
| 커넥터 설정 | `DEV_RENDER_DIR`(`dev/render` 또는 `dev/render-fakeplc`)의 `connectors/` | `/opt/iiot/current/render/connectors` |
| 저널 | 이름 있는 볼륨 `uplink-journal` | `/var/lib/iiot/buffer` (호스트. 진입점이 소유권을 uid 1001로 맞춘다) |
| 호스트 지표 | `dev/run-iiot/host-metrics.json` (예시) | `/run/iiot/host-metrics.json` (C15) |
| 포트 | 8181 uplink, 8182 health, 8183 cmd, 8184 collector-opcua, 8185 사이트 스텁, 18883 스텁 브로커 | 게시 금지 |
| 메모리 한도 | 64–320MB (개발 PC 8GB) | 스펙 03 §2 표 |
| 설비 | `dev-fakeplc`(시험 키트 가짜 PLC, Modbus) 또는 `dev-sim`(스펙 01 시뮬레이터, OPC UA) | 실제 설비 |

`dev/.env.example`의 `COMPOSE_PROFILES`로 구성을 고른다.

- 엣지 단독(기본, `dev/.env.example`): `core,cmd,conn-modbus,dev-stub,dev-fakeplc` + `DEV_RENDER_DIR=../dev/render-fakeplc`
- 스펙 01 시뮬레이터(`dev/.env.sim.example`, `iiot/equipment-simulator:dev`, DNS `plc-sim`): `core,cmd,conn-opcua,dev-stub,dev-sim` + `DEV_RENDER_DIR=../dev/render`. `DEV_ENV_FILE=dev/.env.sim.example dev/up.sh up -d`
- LoRa: `conn-lora,dev-lora` 추가. `docker compose exec lns mosquitto_pub -t application/1/device/a84041000181c061/event/up -m '{"deviceInfo":{"devEui":"a84041000181c061"},"rxInfo":[{"rssi":-97,"snr":7.5}],"object":{"temperature":21.5,"humidity":40}}'`

`compose.dev.yaml`은 번들에 넣지 않는다. CI 조립 단계와 단위 시험이 이를 확인한다.

## 4. 시험 키트 (`iiot/edge-testkit:dev`, 개발 환경 전용)

### 사이트 스텁 (`TESTKIT_MODE=site-stub`, 호스트 8185)

Mosquitto 1개(mTLS 8883, `shared/dev-pki/out/broker`, 별칭 `mqtt.p03.local`)와 스텁 서비스다. 스텁은 `bridge-HHI-D01-P03` 인증서로 붙어 `spBv1.0/STATE/bridge-{G}`를 retain으로 낸다 (Will = offline).

| 호출 | 내용 |
|---|---|
| `POST /state/online`, `POST /state/offline` | STATE 수동 전환 |
| `POST /rebirth/{edge}` | NCMD `Node Control/Rebirth = true` |
| `POST /auto-rebirth?on=true` | seq 누락을 보면 자동으로 Rebirth 요청 |
| `POST /cmd` | **명령 시험 서명기**: 개발 키로 서명해 `iiot/v1/{G}/{E}/cmd/req`로 발행. 본문 `{deviceId, commandCode, tag, value, ttlMs, precondition{tag,equals,tolerance}, commandId, mutate}`. `mutate`: `badSig`, `unknownKid`, `wrongSite`, `wrongEdge`, `expired` |
| `POST /cmd/raw/{edge}` | 만들어 둔 JWS를 그대로 다시 발행 (`E_DUP` 시험) |
| `POST /shadow/{edge}` | `shadow/desired`(retain) 발행 |
| `GET /stats` | 엣지별 메시지 수, seq 누락 수, `is_historical` 메트릭 수, BIRTH 전 DATA 수, STATE offline 중 발행 수, 마지막 `_sys/*` |
| `GET /messages`, `GET /acks`, `GET /shadow` | 최근 메시지, 받은 `cmd/ack`, 받은 `shadow/reported` |
| `GET /received` | 받은 값 목록 `장치\|메트릭\|ts\|횟수\|재전송 횟수` (저널 검사기 입력) |
| `POST /reset` | 통계 초기화 |

### 명령 시험 서명기 (CLI)

```bash
docker run --rm -v $PWD/shared/dev-pki/out:/pki:ro iiot/edge-testkit:dev sign-cmd \
  --key /pki/cmd-sign/cmd-sign-2026q4.key --site HHI-D01-P03 --edge WELD-EDGE-012 --device PLC-03 \
  --code 1201 --tag weld/current_sp --value 245 --pre-tag weld/current_sp --pre-equals 240 --pre-tolerance 0.5
```

JWS compact 문자열을 표준 출력으로 낸다 (kid = 키 파일 이름). 운영 키로는 쓰지 않는다.

### 저널 검사기

```bash
curl -s localhost:8185/received > /tmp/received.txt
docker run --rm -v iiot-edge_uplink-journal:/var/lib/iiot/buffer -v /tmp/received.txt:/received.txt:ro \
  iiot/edge-testkit:dev journal-inspect --dir /var/lib/iiot/buffer --received /received.txt
```

세그먼트 안의 id 빈틈(유실), 같은 기록 반복(중복), 장치별 수집 시각 역전(순서), 커서 위치와 미전송 건수를 본다. `--received`를 주면 커서 이전의 data 기록 가운데 스텁이 받지 못한 값(유실)과 두 번 이상 받은 값(재전송 중복, 허용)을 센다. 유실이나 순서 위반이 있으면 종료 코드 1.

기록 내용을 풀어서 보려면 `--dump N`을 준다. 이때는 판정을 하지 않고 기록만 보여 준다.

```bash
# 가장 최근 세그먼트의 마지막 3건
docker run --rm -v iiot-edge_uplink-journal:/var/lib/iiot/buffer iiot/edge-testkit:dev journal-inspect --dump 3
# 특정 세그먼트의 16번부터 헬스 기록 1건
docker run --rm -v iiot-edge_uplink-journal:/var/lib/iiot/buffer iiot/edge-testkit:dev \
  journal-inspect --dump 1 --segment seg-2026120114 --from-id 16 --kind sys
```

```
seg-2026120115#855  2026-12-01T15:13:59.769Z  kind=1(data)  device=PLC-03  103B
    weld/current                 Float    180.89032      2026-12-01T15:13:59.769Z quality=GOOD
    weld/voltage                 Float    23.241533      2026-12-01T15:13:59.769Z quality=GOOD
```

| 옵션 | 뜻 | 기본값 |
|---|---|---|
| `--dump N` | 보여 줄 기록 수 | (없으면 판정 모드) |
| `--segment` | 세그먼트 이름 (`seg-2026120114`) | 가장 최근 |
| `--from-id` | 이 id부터 N건 | 조건에 맞는 마지막 N건 |
| `--device` | 장치 ID | 전체 |
| `--kind` | `data`, `birth`, `conn`, `sys` | 전체 |

- 저널에는 alias와 seq가 없다. 보낼 때 붙인다 (스펙 03 §7.1). 들어 있으면 `!` 표시가 붙는다.
- 메트릭 값이 그대로 나오므로 개발·시험 환경에서만 쓴다.
- 엣지 호스트(C15) 안의 저널은 `docker cp iiot-edge-host:/var/lib/iiot/buffer/. <디렉터리>`로 꺼내서 그 디렉터리를 마운트한다.

### 번들 정책 검사, 가짜 PLC

- `policy-check --compose compose.yaml [--bundle bundle.yaml] [--final]`: 계약의 `BundlePolicy`(R1–R11) + 스펙 03 §2 표 + `edge-internal` internal + 허용 `.env` 키 + `bundle.yaml` 형식. `--final`은 다이제스트 자리 표시(0…0)가 남아 있으면 실패.
- `TESTKIT_MODE=fake-plc`: Modbus TCP 504. 스펙 01 PLC-03과 같은 주소(100 Current, 102 Voltage, 104 CurrentSp, 110 Run.State(2워드), 명령 영역 2000)와 인터록(NAK 4·5·9, 같은 SEQ 재실행 안 함). `POST /fakeplc/fault/{none|timeout|reject|drift}`.

## 5. 공통 배포 번들과 CI

```bash
REGISTRY=localhost:5000 bundle/ci/build-bundle.sh                 # build → push → assemble → check → publish
REGISTRY=localhost:5000 bundle/ci/build-bundle.sh push assemble check   # 단계만 골라서
```

| 단계 | 내용 |
|---|---|
| `build` | 이미지 5종과 시험 키트를 빌드 (`flock`) |
| `push` | `$REGISTRY/iiot/<name>:<version>`으로 올리고 레지스트리가 정한 다이제스트를 `out/digests.env`에 기록 |
| `assemble` | `out/bundle/`에 `bundle.yaml`, 다이제스트를 넣은 `compose.yaml`, `config/`, `trust/cmd-sign-*.pub`(최대 2개) |
| `check` | `policy-check --final`, (있으면) `bundlectl policy`. 위반이면 중단 |
| `publish` | `bundlectl push-bundle`로 `iiot/edge-bundle:v<version>`과 `:ring-5`에 서명해 올리고 `bundlectl verify`. 서명 키 `shared/dev-pki/out/cosign/cosign.key` |

환경변수: `REGISTRY`(기본 `localhost:5000`), `RING`(기본 `ring-5`), `COSIGN_KEY`, `TRUST_DIR`, `BUNDLECTL`, `PLAIN_HTTP`(기본 1), `OUT`. `bundlectl`은 스펙 02 시험 키트의 `iiot/bundlectl:dev`를 쓴다.

번들이 풀리는 곳(`/opt/iiot/current/`)을 기준으로 `compose.yaml`은 `./config/localbus/credentials/…`를 상대 경로로 마운트한다.

## 6. 서비스별 환경변수·마운트 (통합 담당용)

`.env`의 허용 키만 `compose.yaml`에서 변수로 쓴다. 나머지는 이미지 기본값이다.

| 서비스 | 환경변수 (기본값) | 마운트 |
|---|---|---|
| `localbus` | `LOCAL_BUS_CREDENTIALS_DIR`(`/etc/iiot-localbus`) | `/etc/iiot-localbus/{c01,c03,c04,c05}`(ro, 파일 내용 = 비밀번호), `/mosquitto/data` |
| `uplink` | `IIOT_BROKER_URL`(필수, `mqtts://`), `IIOT_JOURNAL_RETAIN_HOURS`(72), `IIOT_JOURNAL_REPLAY_FACTOR`(5), `IIOT_JOURNAL_REWIND_SECONDS`(10), `IIOT_CONTRACT_VER`(1.0), `IIOT_LOCAL_BUS_URL`(`tcp://localbus:1883`), `UPLINK_CERT`·`UPLINK_KEY`·`UPLINK_CA`(`/etc/iiot/certs/edge.crt`·`edge.key`·`ca.crt`), `UPLINK_JOURNAL_DIR`(`/var/lib/iiot/buffer`), 시험용 `UPLINK_JOURNAL_MAX_BYTES`(0), `UPLINK_REPLAY_MIN_RATE`(1), `UPLINK_TEST_SEQ_SKIP_EVERY`(0) | `/etc/iiot/certs`(ro), `/var/lib/iiot/buffer`(rw), `/etc/iiot-localbus/c03`(ro) |
| `health` | `IIOT_CONTRACT_VER`, `HEALTH_INTERVAL_SEC`(60), `HEALTH_HOST_METRICS`(`/run/iiot/host-metrics.json`), `HEALTH_UPLINK_URL`(`http://uplink:8080`), `HEALTH_CMD_URL`(`http://cmd:8080`), `HEALTH_COLLECTOR_URLS`(`http://collector-{opcua,modbus,lora}:8080`) | `/run/iiot`(ro), `/etc/iiot-localbus/c05`(ro) |
| `cmd` | `CMD_EDGE_CERT`(`/etc/iiot/certs/edge.crt`), `CMD_TRUST_DIR`(`/etc/iiot/trust`), `CMD_SWITCH_FILE`(`/etc/iiot/local/cmd-switch`), `CMD_CONFIG_DIR`(`/opt/iiot/current/render/connectors`), `CMD_DATA_DIR`(`/var/lib/iiot/cmd`), `CMD_ACK_TIMEOUT_MS`(2000), `CMD_DONE_TIMEOUT_MS`(10000), `CMD_READBACK_TIMEOUT_MS`(2000) | `/etc/iiot/trust`(ro), `/etc/iiot/local`(ro, 디렉터리), `/etc/iiot/certs/edge.crt`(ro), 커넥터 설정(ro), 볼륨 `cmd-data`, `/etc/iiot-localbus/c04`(ro) |
| `collector-*` | `COLLECTOR_DRIVER`(필수: `opcua`·`modbus`·`lora`), `COLLECTOR_CONFIG_DIR`(`/opt/iiot/current/render/connectors`), `LORA_MISS_FACTOR`(3) | 커넥터 설정(ro), `/etc/iiot-localbus/c01`(ro) |
| 사이트 스텁 | `TESTKIT_MODE=site-stub`, `STUB_BROKER_URL`, `STUB_SITE`, `STUB_STATE_INITIAL`(online), `STUB_AUTO_REBIRTH`(false), `STUB_CERT`·`STUB_KEY`·`STUB_CA`(`/pki/bridge/client.*`, `/pki/ca.crt`), `STUB_CMD_KEY`(`/pki/cmd-sign/cmd-sign-2026q4.key`) | `shared/dev-pki/out` → `/pki`(ro) |

파일 형식

- **커넥터 설정** `connectors/{deviceId}.yaml`: `edge-config.yaml`의 `devices[]` 원소 하나(`EdgeConfig.Device`의 키) 그대로. 파일 이름이 `deviceId`와 다르면 읽지 않는다. 예: `dev/render/connectors/PLC-03.yaml`(OPC UA), `dev/render-fakeplc/connectors/PLC-03.yaml`(Modbus), `A84041000181C061.yaml`(LoRa).
  - Modbus 명령 영역 베이스는 `command.base`(숫자 문자열) 또는 `command.options.modbusBase`. 재읽기 허용오차는 `precondition.tolerance` → `command.options.readbackTolerance` → 목표값의 0.1%.
  - Modbus `words` 기본값: Boolean 1, Int32 2(1이면 16비트 INT), Float 2, Int64·Double 4.
- **로컬 스위치** `/etc/iiot/local/cmd-switch`: 내용이 `enabled`일 때만 켜짐. 파일이 없으면 꺼짐.
- **신뢰 키** `/etc/iiot/trust/{kid}.pub`: Ed25519 SPKI PEM. 다른 종류의 키(`cosign.pub`)는 건너뛴다. 명령마다 다시 읽는다.
- **섀도** desired `{"version":3,"scanIntervalMs":{"PLC-03":500},"logLevel":"DEBUG"}` → reported `{"version":3,"ts":…,"applied":{…},"rejected":[{"key":"…","reason":"NOT_ALLOWED|INVALID"}],"agentVersion":"1.0.0"}`.
- **cmd/ack**: 스펙 00 §5.5 필드 + `plcReason`(`E_PLC_REJECT`일 때 PLC의 `CMD_REASON`).

네트워크: `edge-internal`(internal), `edge-ot`, `edge-uplink`. Compose 프로젝트 `iiot-edge`의 네트워크이므로 다른 스택에서는 `iiot-edge_edge-ot`, `iiot-edge_edge-uplink`를 external로 붙인다. 시뮬레이터는 `edge-ot`에 `plc-sim`, 사이트 브로커는 `edge-uplink`에 `mqtt.p03.local`로 보여야 한다 (서버 인증서 SAN 검증).

edge-internal 안의 서비스 간 HTTP (`InternalApi`): `GET /internal/stats`(C05가 C03·C01·C04에서 지표 수집), `POST /internal/settings`(C05가 수집 주기·로그 수준 적용). 호스트로 게시하지 않는다.

## 7. 수용 기준

확인 방법: **단위** = 모듈 단위 시험(Docker 안 Gradle), **연기** = `dev/smoke.sh`(개발 모드 compose. 가짜 PLC(Modbus)와 스펙 01 시뮬레이터(OPC UA) 두 구성 모두 전 항목 PASS, 2026-11-30).

| # | 시험 | 구현 | 확인 |
|---|---|---|---|
| S3-01 | Sparkplug TCK edge profile + 사내 확장 | 규칙 구현 (BIRTH 순서, alias, seq, bdSeq, Will, STATE 대기, Rebirth) | **미확인**. TCK는 실행하지 않았다. 단위 시험과 스텁의 seq·BIRTH 검사로만 봤다 |
| S3-02 | PLC 20대 × 태그 250개, 1초 주기, p95 500ms, 1시간 유실 0 | 장치별 수집 루프, 저널 배치 커밋 | **미확인** (성능 시험 제외). 장치 1대 × 태그 4개로만 돌렸다 |
| S3-03 | 사이트 스텁 72시간 중단 | 저널 보존 72시간, REPLAY | **미확인** (장시간 시험 제외). 40초 중단으로 같은 경로를 확인했다 |
| S3-04 | STATE offline → 발행 중지, 저널 적재, online 뒤 REPLAY | 예 | **확인** (연기 3·4: offline 중 발행 0건, `buffer_bytes` 증가, online 뒤 `is_historical` 재전송 → LIVE. 10분이 아니라 40초). 단위 `stateOfflineHoldsThenReplaysHistorical` |
| S3-05 | REPLAY 속도 실시간의 5배 이하, 실시간 지연 p95 1초 | 토큰 버킷(유입률 × replayFactor), 실시간은 재전송과 별도로 즉시 전송 | 속도 한도는 **확인** (단위 `replayRateIsLimitedToFactorTimesInflow`). 지연 p95는 **미확인** |
| S3-06 | 연결 강제 끊김 뒤 직전 10초분 재전송, 유실 0 | 예 | **확인** (연기 4b: 스텁 브로커 재시작 → `is_historical` 증가, 저널 검사기 유실 0). 단위 `reconnectResendsLastTenSecondsAsHistorical` |
| S3-07 | seq 누락 주입 뒤 NCMD → BIRTH 재발행 | NCMD Rebirth 처리, 주입 장치 `UPLINK_TEST_SEQ_SKIP_EVERY`, 스텁 seq 누락 감지·자동 Rebirth | NCMD → NBIRTH·DBIRTH 재발행은 **확인** (연기 9, 단위). seq 누락 주입 → 자동 Rebirth의 연결 동작은 **미확인** (기능은 있으나 돌려 보지 않았다) |
| S3-08 | `uplink` 재기동, 로컬 버스 큐로 유실 0 | 영속 세션(3,600초), 장치 정의·커서·bdSeq 복원 | **확인** (연기 4c: 재기동 뒤 LIVE, 1초 주기 태그의 수집 시각 최대 간격 1.5–2.0초, 저널 검사기 유실 0). 단위 `restartKeepsDefinitionsCursorAndBdSeq` |
| S3-09 | 저널 기록 중 전원 차단 | WAL, 1초 커밋, 커밋 뒤 커서 저장 | **미확인** (실행하지 않음) |
| S3-10 | 저널 파티션 가득 참 | 오래된 세그먼트 삭제, `buffer_dropped_total` | 단위로만 **확인** (`capacityDropsOldestAndCountsUnsent`, `maxBytesLimitDropsOldest`). 실제 파티션으로는 미확인 |
| S3-11 | PLC 끊김 → DDEATH, 복귀 → DBIRTH | 예 | **확인** (연기 7b: 가짜 PLC 정지·시뮬레이터 `disconnect` 장애 14초. 10분이 아니다). 단위 `connLossSendsDdeathAndReturnSendsDbirth` |
| S3-12 | 명령 수락 RECEIVED → EXECUTED → VERIFIED | 예 | **확인** (연기 6: Modbus 가짜 PLC와 OPC UA 시뮬레이터 양쪽, readback 245.0). 단위 `acceptedCommandGoesReceivedExecutedVerified` |
| S3-13 | 명령 거부 10종, G4 실패분은 PLC에 쓰지 않음 | 예 | **확인** (연기 7: `E_SIG`×2, `E_TARGET`×2, `E_EXPIRED`, `E_DUP`, `E_WHITELIST`×2, `E_PRECONDITION`, `E_LOCAL_DISABLED`, `E_PLC_REJECT`, `E_PLC_TIMEOUT`, `E_READBACK`). "PLC에 쓰지 않음"은 단위 시험에서 가짜 PLC의 쓰기 기록으로 확인 |
| S3-14 | 만료 명령, 같은 `commandId` 재전송 | 예 | **확인** (연기 7, 단위 `rejectsExpiredAndDuplicate`) |
| S3-15 | 로컬 스위치 끔 → 모든 명령 `E_LOCAL_DISABLED` | 예 | **확인** (연기 7: `dev/local/cmd-switch`를 `disabled`로, 단위) |
| S3-16 | 번들 정책 검사 위반 0건 | 예 | **확인** (단위 `bundleComposePassesPolicyWithZeroViolations`; CI에서 조립한 번들에 `policy-check --final` 0건, `bundlectl policy` OK, 서명 게시·`bundlectl verify` OK) |
| S3-17 | 시각 오차 500ms 주입 → 헬스 지표 반영 | `host-metrics.json`의 `clockOffsetMs` → `_sys/clock_offset_ms` | 단위로만 **확인** (`sysCombinesAllSources`). 연기에서는 예시 파일의 값 3이 `_sys/clock_offset_ms`로 스텁에 도착하는 것까지 봤다. 실제 오차 주입은 미확인 |
| S3-18 | LoRa 센서 100개, 5분 주기 | 드라이버 구현 | 단위로만 **확인** (등록 devEUI만 수신, LNS 시각, 무수신 `conn=false`). 브로커를 띄운 실행과 100개 규모는 **미확인** |

그 밖에 연기 시험에서 본 것: STATE online 전 발행 0건, BIRTH 전 DATA 0건, seq 누락 0건, `_sys/*` NDATA(저널 상태·스위치·`plc_conn`), 섀도(`scanIntervalMs` 적용·`trustKeys` 거부·커넥터 주기 500ms 반영), Prometheus `iiot_uplink_*`.

## 8. 하지 않은 것, 스펙과 다른 점

### 하지 않은 것

- **TPM·PKCS#11**: 개인키는 PEM 파일(`/etc/iiot/certs/edge.key`)만 지원한다 (규약 §6). `key.ref`를 읽어 PKCS#11로 TLS를 맺는 코드는 없고, 그래서 `bundle/compose.yaml`의 `devices: /dev/tpmrm0`도 주석으로 막아 두었다 (TPM 없는 개발 호스트·dind에서는 그 매핑 때문에 컨테이너가 만들어지지 않는다). 키 파일이 없으면 C03는 기동하지 않는다.
- **OPC UA 보안**: 보안 정책 None만 쓴다. Basic256Sha256 + 사용자 인증은 구현하지 않았다 (`security`가 `none`이 아니면 연결을 거부한다).
- **상용 SW 연결** (스펙 03 §5.3): `vendor-*` 프로파일과 `local/vendor/#` → 계약 JSON 어댑터는 없다. C04의 대행 쓰기는 `connector: vendor` 장치에 `local/v1/cmd/write/{deviceId}`를 내고 `EXECUTED`로 끝내는 데까지만 있고, C01이 이를 받아 쓰는 쪽과 `VERIFIED` 판정은 없다.
- **Sparkplug TCK(S3-01), 성능·장시간 시험(S3-02, S3-03, S3-05의 지연 p95)**: 실행하지 않았다 (규약 §6).
- **전원 차단 시험(S3-09)**: 실행하지 않았다. WAL + 1초 커밋 + "세그먼트 커밋 뒤 커서 저장" 순서로 설계만 맞췄다.
- **링 승격·자동 롤백**: CI는 `ring-5` 태그를 옮기는 데까지다.
- **스키마 검사**: `bundle.yaml`은 필드 검사만 한다. JSON Schema 파일은 쓰지 않는다.
- **Eclipse Tahu 라이브러리**: 쓰지 않는다. 계약 라이브러리가 Tahu의 `sparkplug_b.proto`로 만든 클래스(`org.eclipse.tahu.protobuf`)와 `SparkplugCodec`으로 인코딩한다.

### 스펙과 다르거나 스펙이 정하지 않아 정한 것

| 항목 | 내용 |
|---|---|
| 헬스체크 재시도 | 번들의 서비스 헬스체크를 10초 × 3회(로컬 버스는 5초 × 6회)로 줄였다. 처음에는 10초 × 6회였다. 정지한 컨테이너를 Docker가 약 30초 만에 unhealthy로 판정해야, C15의 재시작(20초 × 2회 연속)과 합쳐 스펙 02의 S2-07 "90초 이내"를 지킨다. 기동 직후는 `start_period` 60초가 막아 준다 (2026-12-01 결정, 스펙 02 README 6장) |
| C04의 엣지 ID | 스펙 00 §9 표는 인증서를 C03에만 마운트한다. C04도 대상 검사(G4-2)에 `{G}`·`{E}`가 필요하고 ID는 인증서에서만 읽어야 하므로 공개 인증서 `edge.crt` 한 파일만 읽기 전용으로 마운트했다 |
| C05의 지표 수집·섀도 적용 경로 | 스펙은 "C03에서", "C05에 전달"만 정한다. `edge-internal` 안의 HTTP(`/internal/stats`, `/internal/settings`)로 했다. 로컬 버스 토픽은 더하지 않았다 |
| 로컬 버스 계정 | 번들 `config/localbus/credentials/`의 파일이다 (모든 엣지가 같은 값). `.env` 허용 키에 비밀번호가 없고 R11 취지에 맞춰 환경변수 대신 파일로 넘긴다 |
| REPLAY 속도 하한 | 실시간 유입이 0이면 한도도 0이 되어 재전송이 끝나지 않는다. 하한 1건/초(`UPLINK_REPLAY_MIN_RATE`)를 두었다. 유입이 0.2건/초보다 많으면 스펙대로 유입률 × `replayFactor`다 |
| 되감기 기준 | "끊기기 직전 10초"는 HOLD에 들어간 시각 − `rewindSeconds` 이후의 기록이다. 재기동 뒤에는 마지막으로 보낸 기록의 시각을 끊긴 시각으로 본다 |
| REPLAY 중 다시 HOLD | 커서는 밀린 분량의 위치에 남는다. 그 사이 실시간으로 보낸 기록은 다음 복귀 때 `is_historical`로 한 번 더 간다 (중복 허용 원칙) |
| 재전송 대상 | data와 sys만 다시 보낸다. 저널의 birth 정의·conn 기록은 현재 상태를 BIRTH·DEATH로 알리므로 재전송하지 않는다. 재전송 때문에 DBIRTH를 낸 장치가 지금 끊겨 있으면 재전송이 끝난 뒤 DDEATH를 낸다 |
| `buffer_bytes` | 저널 파일 크기가 아니라 아직 보내지 않은 페이로드 바이트다 (LIVE면 0). 파일 크기는 Prometheus `iiot_uplink_journal_bytes` |
| 사이트 브로커 세션 | Sparkplug 3.0대로 clean start다. 엣지가 끊긴 동안의 `cmd/req`(QoS 1)는 브로커에 쌓이지 않는다 (명령은 TTL이 짧다) |
| `quality` property | 계약 `SparkplugCodec`대로 키 `Quality`, Int32 코드(192·64·0)로 싣는다. DATA에도 항상 싣는다 |
| NDATA의 새 메트릭 | NBIRTH에 없는 `_sys/*` 이름(새 장치의 `plc_conn/{id}` 등)이 나오면 BIRTH를 다시 낸 뒤 NDATA를 보낸다 |
| ACK의 `plcReason` | `E_PLC_REJECT`의 PLC 사유 코드를 계약 `CmdAck`에 없는 필드 `plcReason`으로 더했다 |
| `EXPIRED` | 수신 때 이미 만료면 `REJECTED/E_EXPIRED`, 앞 명령을 기다리다 TTL이 지나면 `EXPIRED`(reasonCode `E_EXPIRED`) |
| 중복 기록 시점 | 검사 1–3을 통과한 `commandId`를 바로 이력에 남긴다. 5–7에서 거부된 명령을 같은 ID로 다시 보내면 `E_DUP`다 |
| `commandId`를 읽을 수 없는 요청 | ACK를 낼 ID가 없어 버리고 지표(`iiot_cmd_rejected_total`)만 올린다 |
| `edge-ot` 네트워크 | internal로 두지 않았다 (설비 망으로 나가야 한다). 운영의 물리 망 연결(macvlan 등)은 C15·설치 쪽 몫이다 |
| 개발 모드 한도 | 메모리 한도를 표보다 낮췄다 (개발 PC). `bundle/compose.yaml`은 표 그대로다 |
| 이미지 Dockerfile | 공용 `java.Dockerfile` 대신 파트 안 `docker/edge-java.Dockerfile`. 진입점(`docker/entrypoint.sh`)이 root로 시작해 `/var/lib/iiot/buffer`·`/var/lib/iiot/cmd`의 소유권을 맞춘 뒤 uid 1001로 내려간다 (C15가 root로 만든 호스트 디렉터리에도 저널을 쓸 수 있게). 인자를 jar에 넘긴다 |
| 재읽기 | 다시 읽은 대상 태그뿐 아니라 PLC가 돌려준 `CMD_RESULT`(적용 후 값)도 목표값 ± 허용오차 안이어야 `VERIFIED`다 (스펙 01의 `readbackDrift` 장애는 `CMD_RESULT`만 바꾼다) |
| LoRa | LNS 접속은 MQTT 3.1.1, 인증 없음 또는 `mqtts` 기본 TLS. 배터리는 `object.battery`·`batteryLevel`·`bat`에서 찾는다. 수집 주기 섀도는 적용하지 않는다 |

### 계약 라이브러리에 올릴 후보

- `SysTypes`(uplink): `_sys/*` 메트릭별 Sparkplug datatype 표. 브리지·허브가 같은 표를 쓰면 좋다.
- 섀도 desired·reported JSON 형식 (`ShadowPolicy`의 키 `version`, `scanIntervalMs`, `logLevel`, `applied`, `rejected`).
- `CmdAck.plcReason` 필드.
- `CmdField`(cmd-agent): 명령 영역 필드 이름·오프셋 enum (`CommandArea`의 상수를 enum으로).
- `ModbusCodec`(edge-common): REAL 2워드 big-endian 인코딩·디코딩, 타입별 기본 워드 수. 시뮬레이터(`WordCodec`)와 같은 규칙이다.
- `ConnectorFiles`(edge-common): `connectors/{deviceId}.yaml` 읽기 규칙 (C15가 쓰고 C01·C04가 읽는다).
- `PolicyCheck`(testkit): 스펙 03 §2 서비스 표, 허용 `.env` 키 변수 검사, `bundle.yaml` 형식 검사. `BundlePolicy` 옆에 둘 만하다.
- `CommandSigner.Request`(testkit): 명령 시험 서명기 입력 (P4도 쓴다).
- `LoraUplink`(collector): ChirpStack 계열 uplink JSON 모델 (스펙 01 LNS 흉내와 공유).
- MQTT client id 조립(`edge-{E}`)과 사이트 스텁 ACL 패턴: `Topics`에 도우미가 없다.
