# 통합 실행 (Docker Compose)

파트 전체와 허브를 한 PC에서 올려, 설비 값이 Kafka를 지나 허브(C09 → `iiot.std` → C14, UNS·AAS 자리)까지 가는 것과 명령이 C04 명령 링크로 내려갔다 돌아오는 것을 확인한다. 계약 2.0 기준이다. 운영 환경 구성은 다루지 않는다.

```
plc-sim ─▶ C01 수집 ─▶ C02 로컬 버스 ◀─ C03 업링크 ──F1 mTLS──▶ C06 EMQX ◀── C07 브리지 ──F4 mTLS──▶ Kafka ──▶ 허브 C09·C11–C14 + stub(UNS·AAS)
 (스펙 01)  C04 명령 링크 (스펙 03, iiot-edge)                   (스펙 04, iiot-site)             (스펙 05, iiot-kafka)  (iiot-hub, iiot-hub-stubs)
```

## 요구 사항

- Docker Engine 24+, Docker Compose v2.20+, python3, curl. 빌드는 컨테이너 안에서 하므로 JDK·Node·Go는 필요 없다.
- 메모리 8GB 이상. 공용 스택이 약 3.5GB를 쓴다(허브 서비스 포함). 엣지 쌍은 쌍당 약 2.8GB 한도라 8GB PC는 1쌍(직접 실행 엣지를 내린 뒤), 16GB PC는 3–4쌍.
- 호스트 포트 8090, 3001–3008, 8181–8184, 8883–8885, 8443, 5000, 9093, 18083이 비어 있어야 한다. 엣지 쌍은 시뮬레이터 화면에 `8190 + n`을 쓴다.

## 올리기

```bash
integration/up.sh              # 최초 실행은 이미지 빌드 때문에 20분 넘게 걸릴 수 있다
integration/up.sh --no-build   # 이미지가 이미 있으면
integration/check.sh --cmd     # 흐름 확인 (명령 왕복 포함). 기대: 통과 9, 실패 0
integration/down.sh            # 내리기 (-v: 데이터까지 지움). 엣지 쌍은 edges.sh down 으로 따로
```

| 환경변수 | 기본 | 뜻 |
|---|---|---|
| `IIOT_BRIDGE_INSTANCES` | `1` | `2`면 브리지 이중화(B03): `bridge` + `bridge-b`, Kafka 컨슈머 그룹 리더 선출. `up.sh`를 다시 실행할 때마다 `.run/site.yaml`의 `bridge.instances` 한 줄만 이 값으로 맞춘다(나머지 줄, 곧 콘솔이 바꾼 한도 값은 그대로). 값을 주지 않으면 `1`로 되돌아간다. 사이트 콘솔은 아직 `bridge` 하나만 보므로 `bridge`가 스탠바이면 D6에 스탠바이 상태가 보인다 |
| `IIOT_HUB_SERVICES` | `1` | `1`이면 허브 서비스(C09·C11·C12·C13·C14)를 띄우고 stub의 C09·C14를 끈다. `0`이면 1차처럼 stub만 |

`up.sh`가 하는 일:

1. 개발 PKI 생성 (`shared/dev-pki/out`, 드라이버 서명 키·허브 클라이언트 인증서 포함).
2. Kafka 영역 설치 → 토픽 카탈로그 적용 → 사이트 `HHI-D01-P03` 온보딩(사이트별 토픽 8개, 리더 토픽 포함) → 접속 패키지(`contractVer 2.0`)를 `integration/.run/bridge-conn.json`에 받음.
3. DMZ 사이트 스택 설치 (`.run/site.yaml`, 브리지 수 = `IIOT_BRIDGE_INSTANCES`). `.run/site.yaml`이 없으면 `integration/site.yaml`에서 만들고, 있으면 `bridge.instances`만 고친다. 개발 설치(`--dev`)라서 EMQX 대시보드 18083과 브리지 리스너 8884가 호스트에 게시된다(운영 설치에서는 게시하지 않는다). 브리지만 IT망 `iiot-it`에 연결한다.
4. 시뮬레이터와 엣지 런타임을 개발 모드로 올린다 (C15 없이, 개발 CA의 파일 인증서, [edge.env](edge.env): 계약 2.0, 수집 `opcua`, C04 명령 링크 `DEV_CMD_LINKS=opcua`). 사이트 브로커를 엣지 업링크 망에 `mqtt.p03.local` 이름으로 연결한다.
5. 허브: 허브 서비스(`l4-it/hub-services`, 프로젝트 `iiot-hub`) + stub(`STUB_HUB_SERVICES=true STUB_C13_URL=http://c13-registry:8080`).
6. 사이트 콘솔 API의 헬스 엔드포인트(`console-api` 컨테이너의 `/actuator/health`)가 200을 줄 때까지 기다린 뒤(최대 120초, 준비돼 있으면 바로 넘어간다) 간이 레지스트리에 엣지 `WELD-EDGE-012`를 등록한다. 이미 등록돼 있으면 콘솔이 409를 주고 그대로 넘어간다.

`check.sh [--cmd]`가 보는 것: ① 시뮬레이터 PLC, ② 엣지 온라인·브리지 STATE online·Kafka mTLS, ③ Kafka 콘솔의 사이트 "수신 중"·카탈로그 차이 0, ④ stub의 raw·std·UNS 현재값·AAS Shell, ⑤ `--cmd`: 서명한 시험 명령 → `iiot.cmd.result`에 `VERIFIED`.

## 화면과 API

| 화면 | 주소 | 계정 |
|---|---|---|
| 설비 시뮬레이터 | http://localhost:8090 | 없음 |
| 사이트 콘솔 (D1–D11) | http://localhost:3001 | admin/admin, operator/operator, viewer/viewer |
| Kafka 콘솔 (K1–K10) | http://localhost:3002 | 같은 계정 |
| 허브 stub (UNS, AAS) | http://localhost:3003 | 없음 |
| 허브 서비스 REST | C13 :3004 · C09 :3005 · C11 :3006 · C12 :3007 · C14 :3008 | 조회는 열림, 변경은 HTTP Basic operator 이상 |
| EMQX 대시보드 (개발용) | http://localhost:18083 | admin / 파트 README 참고 |

## 해 볼 만한 시험

```bash
# 명령 왕복: Kafka → 브리지 → 엣지 C04 → opcua 명령 링크 → PLC 핸드셰이크 → ACK
l4-it/spec05-kafka-area/install/iiot-kafka testkit cmd-pub --dev --site HHI-D01-P03 --edge WELD-EDGE-012 \
  --device PLC-03 --tag weld/current_sp --value 245.0 --value-type Float

# 브리지 중지 → 엣지 HOLD(저널 적재) → 재기동 후 REPLAY
docker stop iiot-site-bridge-1 && sleep 60 && docker start iiot-site-bridge-1
curl -s localhost:8181/actuator/health        # journalState: HOLD → REPLAY → LIVE

# 허브: 표준 레코드와 시계열, 장치 상태
curl -s localhost:3005/api/overview; curl -s localhost:3008/api/overview; curl -s localhost:3007/api/state

# 브리지 이중화 (IIOT_BRIDGE_INSTANCES=2 로 올렸을 때): 액티브 강제 종료 → 다른 인스턴스가 액티브
docker kill -s KILL iiot-site-bridge-1

# PLC 끊김 → DDEATH → 복귀 후 DBIRTH: 시뮬레이터 화면의 "장애 주입"에서 disconnect
```

## C15로 엣지 쌍 올리기: `edges.sh` (B15)

엣지 PC(DinD, `iiot/edge-host:dev`, 안에서 `iiot-agent run`)와 전용 설비 호스트(DinD, 안에서 시뮬레이터)를 한 쌍으로 묶어 엣지 ID별로 띄우고 내린다. 바깥 컨테이너가 `privileged`라 개발·시험 전용이다. `up.sh`가 먼저 떠 있어야 한다.

```bash
integration/edges.sh stop-direct                 # up.sh 의 직접 실행 WELD-EDGE-012 를 내림 (같은 ID 충돌·메모리)
integration/edges.sh up WELD-EDGE-013            # 쌍 생성 → 콘솔 등록·설정 게시 → 등록 코드 → enroll --site (IIOT_ENROLL=pack 이면 꾸러미)
integration/edges.sh ls                          # 쌍 목록, 상태, 설비망 주소, 시뮬레이터 화면 포트
integration/edges.sh ui WELD-EDGE-013            # 대시보드 (iiot-agent ui)
integration/edges.sh status|sync|renew|ps WELD-EDGE-013
integration/edges.sh sh WELD-EDGE-013            # 엣지 PC 안으로 (iiot-agent 명령)
integration/edges.sh cmd-switch WELD-EDGE-013 on # 로컬 명령 스위치 (기본 꺼짐, --cmd-enabled 로 켠 채 시작 가능)
integration/edges.sh stop|start WELD-EDGE-013    # 전원 차단·재투입 흉내 (볼륨 유지)
integration/edges.sh down WELD-EDGE-013 [-v]     # -v: 볼륨·설비망·콘솔 등록까지 (삭제가 인증서를 폐기하므로 같은 ID로 다시 up 가능)
integration/edges.sh up-many WELD 13 15          # WELD-EDGE-013..015 (메모리 16GB 이상)
```

- `up` 옵션: `--ring`, `--org`, `--config FILE`(기본 [edge-config.yaml](edge-config.yaml)), `--sim-config PATH`, `--no-sim`, `--cmd-enabled`, `--mem SIZE`(기본 2g), `--force-enroll`.
- 설정 본 [edge-config.yaml](edge-config.yaml)은 계약 2.0(`apiVersion: iiot/v2`)이다: `profiles: [core, cmd]`, 수집 드라이버 `opcua`, 명령 링크 `opcua`, 프로토콜 고유 값은 `params`·`addr`에만. `edges.sh`가 엣지 ID·링·PLC 주소만 바꿔 쌍마다 게시한다. 콘솔이 미러의 팩 스키마로 검사하므로 스키마 위반 설정은 게시되지 않는다.
- 공통 배포 번들 3.0.0과 공식 팩(수집 `opcua`·`modbus`·`lora`·`demo`, 명령 링크 `opcua`·`modbus`·`demo`)이 레지스트리 링에 없으면 `bundle/ci/build-bundle.sh`로 빌드·서명·게시한다.
- 설비망은 쌍마다 `10.211.{n}.0/24`(설비 호스트 `.10`, 엣지 호스트 `.20`), 상위망은 `iiot-edge-dmz` `10.210.6.0/24`(브로커·C20·레지스트리에 사이트 DNS 별칭). PLC 주소는 이름이 아니라 IP로 적는다.
- 드라이버 하나 더 붙이기(예: `demo`): 콘솔 D4 또는 `iiot-site edge config put`으로 `drivers`와 장치를 더해 게시 → `edges.sh sync EDGE`. 그 드라이버 컨테이너만 생기고 다른 컨테이너는 재시작하지 않는다 (로컬 버스는 SIGHUP). 자세한 순서는 [driver-developer-guide](../docs/guides/driver-developer-guide.md) ② "4. 엣지 쌍에서 확인".
- 허브 C13 초기 바인딩은 `WELD-EDGE-012`/`PLC-03`만 매핑한다. 쌍의 값은 `iiot.unmapped`로 가고, C13에 바인딩을 등록하면 자동 재처리된다.

확인된 것 (2026-12-31, 계약 2.0): 쌍 `WELD-EDGE-013` 꾸러미 등록, 번들 3.0.0 + 수집 `opcua` + 명령 링크 `opcua`로 명령 `VERIFIED`, `demo` 드라이버 무재시작 추가, 스키마 위반 설정의 콘솔·C15 거부, 콘솔의 v1 설정 변환. 2쌍 이상(`up-many`)과 `stop`/`start` 뒤 유실 0 판정은 아직 돌리지 않았다.

## 단일 엣지 호스트 방식: `up-agent.sh` (예전 경로)

`up.sh` 다음에 실행하면 직접 올린 엣지 런타임을 내리고, 고정 이름 컨테이너 `iiot-edge-host` 1대와 공용 시뮬레이터로 `iiot-agent enroll` 한 번에 같은 런타임을 올린다. 여러 엣지·전용 설비 호스트가 필요하면 `edges.sh`를 쓴다.

```bash
integration/up-agent.sh
docker exec iiot-edge-host iiot-agent status
# 내릴 때: docker rm -f iiot-edge-host; docker compose -p iiot-sim down; docker network rm iiot-edge-dmz edge-ot; integration/down.sh
```

## 알아 둘 점

- 계약 2.0은 1.x와 섞어 쓰지 않는다 (N-1 없음). 예전에 저장한 `iiot/v1` 엣지 설정은 콘솔에서 읽히지만 게시를 거부하고 "2.0으로 변환"(`iiot-site edge config migrate EDGE --apply`)을 안내한다. 파일은 `bundlectl migrate-config`로 바꾼다.
- Docker 기본 주소 풀이 다른 프로젝트의 네트워크로 차 있으면 네트워크 생성이 실패한다. 엣지 쪽 네트워크는 `10.210.x.0/24`·`10.211.x.0/24`를 직접 지정해 피했다 ([edge.override.yaml](edge.override.yaml)). Kafka·DMZ 스택은 기본 풀에서 네트워크 2개를 쓴다.
- 파트 사이 연결은 `docker network connect`로 한다. 브리지나 사이트 브로커 컨테이너를 다시 만들면(`up` 재실행) 연결이 사라지므로 `up.sh`를 다시 돌린다.
- `edges.sh`와 `up-agent.sh`는 공용 잠금(`/tmp/iiot-docker.lock`) 안에서 부르지 않는다. 번들 CI가 안에서 같은 잠금을 잡는다.
- 개발 환경에서 대신한 것(Keycloak, TPM, Harbor, EMQX Enterprise, CRL·OCSP 등)은 [build-support/CONVENTIONS.md](../build-support/CONVENTIONS.md) §6과 아키텍처 §12.5에 있다.

### 사이트 스택만 다시 설치했을 때 (망 연결 복구)

`install/iiot-site install`로 사이트 스택만 다시 올리면, 다시 만들어진 컨테이너는 `up.sh`·`edges.sh`가 나중에 붙인 망을 잃는다. 브리지는 Kafka 망을, C20은 엣지 DMZ 망의 `est.p03.local` 별칭을 잃는다. 증상: 브리지 `waiting for Kafka topics`, 엣지 `renew`·`enroll` 실패.

```bash
docker network connect iiot-it "$(docker compose -p iiot-site ps -q bridge)"
docker network connect --alias est.p03.local iiot-edge-dmz "$(docker compose -p iiot-site ps -q est-proxy)"
# site-broker·registry를 다시 만들었으면: --alias mqtt.p03.local / harbor.p03.local 로 같은 방법 (edges.sh up 이 다시 붙이기도 한다)
```
