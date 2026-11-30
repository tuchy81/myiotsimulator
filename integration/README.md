# 통합 실행 (Docker Compose)

다섯 파트와 허브 stub을 한 PC에서 한 번에 올려, 설비 값이 Kafka를 지나 UNS·AAS 자리까지 가는 것과 명령이 내려갔다 돌아오는 것을 확인한다. 운영 환경 구성은 다루지 않는다.

```
plc-sim ─▶ C01 수집 ─▶ C02 로컬 버스 ◀─ C03 업링크 ──F1 mTLS──▶ C06 EMQX ◀── C07 브리지 ──F4 mTLS──▶ Kafka ◀── 허브 stub (C09·UNS·AAS)
 (스펙 01)        (스펙 03, iiot-edge)                          (스펙 04, iiot-site)            (스펙 05, iiot-kafka)
```

## 요구 사항

- Docker Engine 24+, Docker Compose v2.20+, python3, curl. 빌드는 컨테이너 안에서 하므로 JDK·Node·Go는 필요 없다.
- 메모리 8GB 이상. 전체 기동 시 약 3.5GB를 쓴다. 다른 스택은 내려 두는 편이 좋다.
- 호스트 포트 8090, 3001, 3002, 3003, 8181–8184, 8883–8885, 8443, 5000, 9093, 18083이 비어 있어야 한다.

## 올리기

```bash
integration/up.sh              # 최초 실행은 이미지 빌드 때문에 20분 넘게 걸릴 수 있다
integration/up.sh --no-build   # 이미지가 이미 있으면
integration/check.sh --cmd     # 흐름 확인 (명령 왕복 포함)
integration/down.sh            # 내리기 (-v: 데이터까지 지움)
```

`up.sh`가 하는 일:

1. 개발 PKI 생성 (`shared/dev-pki/out`).
2. Kafka 영역 설치 → 토픽 카탈로그 적용 → 사이트 `HHI-D01-P03` 온보딩 → 접속 패키지를 `integration/.run/bridge-conn.json`에 받음.
3. DMZ 사이트 스택 설치 (그 접속 패키지로 브리지가 Kafka에 mTLS로 붙는다). 브리지만 IT망 `iiot-it`에 연결한다.
4. 시뮬레이터와 엣지 런타임을 개발 모드로 올린다 (C15 없이, 개발 CA의 파일 인증서). 사이트 브로커를 엣지 업링크 망에 `mqtt.p03.local` 이름으로 연결한다.
5. 허브 stub을 올린다.
6. 사이트 콘솔의 간이 레지스트리에 엣지 `WELD-EDGE-012`를 등록한다.

## 화면

| 화면 | 주소 | 계정 |
|---|---|---|
| 설비 시뮬레이터 | http://localhost:8090 | 없음 |
| 사이트 콘솔 (D1–D10) | http://localhost:3001 | admin/admin, operator/operator, viewer/viewer |
| Kafka 콘솔 (K1–K10) | http://localhost:3002 | 같은 계정 |
| 허브 stub (표준 레코드, UNS, AAS) | http://localhost:3003 | 없음 |
| EMQX 대시보드 (개발용) | http://localhost:18083 | admin / 파트 README 참고 |

## 해 볼 만한 시험

```bash
# 명령 왕복: Kafka → 브리지 → 엣지 C04 → PLC 핸드셰이크 → ACK
l4-it/spec05-kafka-area/install/iiot-kafka testkit cmd-pub --dev --site HHI-D01-P03 --edge WELD-EDGE-012 \
  --device PLC-03 --tag weld/current_sp --value 245.0 --value-type Float

# 브리지 중지 → 엣지 HOLD(저널 적재) → 재기동 후 REPLAY
docker stop iiot-site-bridge-1 && sleep 60 && docker start iiot-site-bridge-1
curl -s localhost:8181/actuator/health        # journalState: HOLD → REPLAY → LIVE

# PLC 끊김 → DDEATH → 복귀 후 DBIRTH: 시뮬레이터 화면의 "장애 주입"에서 disconnect
```

## C15로 올리기 (통합 순서 4)

`up.sh` 다음에 실행한다. 직접 올린 엣지 런타임을 내리고, 엣지 PC를 흉내 내는 Docker-in-Docker 컨테이너에서 `iiot-agent enroll` 한 번으로 같은 런타임을 올린다.

```bash
integration/up-agent.sh
docker exec iiot-edge-host iiot-agent status
docker exec iiot-edge-host docker ps
```

스크립트가 하는 일: 공통 배포 번들을 빌드·서명해 레지스트리에 `ring-25`로 게시 → 사이트 콘솔에 [edge-config.yaml](edge-config.yaml)을 저장·게시하고 토큰 발급 → 엣지 호스트 기동 → `enroll` (C20에서 인증서 발급, 번들 2종 받기·서명 검증·적용).

- 엣지 호스트 컨테이너는 `privileged`다. 개발 환경 전용이다.
- 이 스크립트는 공용 잠금(`/tmp/iiot-docker.lock`) 안에서 부르지 않는다. 번들 CI가 안에서 같은 잠금을 잡는다.
- 내릴 때: `docker rm -f iiot-edge-host; docker compose -p iiot-sim down; docker network rm iiot-edge-dmz edge-ot` 뒤 `integration/down.sh`.

## 알아 둘 점

- Docker 기본 주소 풀이 다른 프로젝트의 네트워크로 차 있으면 네트워크 생성이 실패한다. 엣지 쪽 네트워크는 `10.210.x.0/24`를 직접 지정해 피했다 ([edge.override.yaml](edge.override.yaml)). Kafka·DMZ 스택은 기본 풀에서 네트워크 2개를 쓴다.
- 파트 사이 연결은 `docker network connect`로 한다. 브리지나 사이트 브로커 컨테이너를 다시 만들면(`up` 재실행) 연결이 사라지므로 `up.sh`를 다시 돌린다.
- 개발 환경에서 대신한 것(Keycloak, TPM, Harbor, EMQX Enterprise 등)은 [build-support/CONVENTIONS.md](../build-support/CONVENTIONS.md) §6에 있다.
