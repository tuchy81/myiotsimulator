# myiotsimulator — IIoT 메시지 브로커 MVP

PLC 시뮬레이터에서 Kafka까지, 엣지 → DMZ → IT 메시지 경로를 docker compose로 재현한다.
설계 배경은 `IIoT 엣지–DMZ–IT 연결·식별자 탐색기.html`, 개발 스펙은 [docs/spec](docs/spec/00-overview.md)에 있다.

```
plc-sim / opc-plc ─▶ C01 collector ─▶ C02 local-bus ◀─ C03 uplink ──F1 mTLS──▶ C06 EMQX ◀── C07 bridge ──F4──▶ Kafka ◀── hub-service
      (edge-ot)                    (edge-internal, 외부 차단)        (edge-uplink)        (dmz)              (it)
```

## 요구 사항

- Docker Engine 24+ / Docker Compose v2.20+ (빌드도 컨테이너 안에서 하므로 JDK·Node 설치 불필요)
- 메모리 8GB 이상 (전체 기동 시 약 4~5GB 사용)

## 실행

```bash
cd deploy/compose
docker compose up -d --build        # 최초 빌드는 수 분 걸린다
docker compose ps
```

| 화면 | 주소 | 계정 |
|---|---|---|
| 허브 콘솔 (① 허브 서비스·Kafka) | http://localhost:3000 | admin/admin, operator/operator, viewer/viewer |
| 사이트 콘솔 (② 사이트 브로커·브리지) | http://localhost:3001 | 위와 같음 |
| EMQX 대시보드 (개발용) | http://localhost:18083 | admin/public (최초 로그인 시 변경) |

최초 기동 시 `pki-init`이 `deploy/pki/out/`에 개발용 CA, 브로커·브리지·엣지 인증서, 명령 서명 키를 만든다. 허브는 `HUB_SEED=true`로 사이트 `HHI-D01-P03`, 엣지 `WELD-EDGE-012`, 자산·바인딩 시드 데이터를 넣고 Kafka 토픽을 만든다.

## 구성

| 디렉터리 | 내용 |
|---|---|
| `contracts/` | 공통 계약 라이브러리: 토픽 규칙, ID 규칙, 페이로드, Kafka 헤더, Sparkplug B 코덱, 명령 JWS, PEM/TLS |
| `hub/hub-service` | C09 수집, C10 명령, C11 레지스트리(dev CA), C12 상태, C13-lite 자산 매핑, 허브 Admin API |
| `site/broker` | C06 EMQX 설정 (mTLS, ACL) |
| `site/bridge` | C07 사이트 브리지 (Sparkplug Primary Host, MQTT ↔ Kafka) |
| `site/site-admin` | 사이트 콘솔 백엔드 (EMQX REST + 브리지 Admin API + 메시지 추적) |
| `edge/local-bus` | C02 Mosquitto (모듈별 계정·ACL) |
| `edge/collector` | C01 수집 커넥터 (Modbus TCP, OPC UA → 로컬 JSON) |
| `edge/uplink` | C03 업링크 에이전트 (Sparkplug 변환, 디스크 버퍼, 재전송) |
| `edge/cmd-stub` | C04 개발용 스텁 (명령 서명 검증 후 ACK, PLC 쓰기 없음) — 운영 배포 금지 |
| `sim/plc-sim` | Modbus TCP PLC 시뮬레이터 (파형, 장애 주입) |
| `consoles/` | 허브 콘솔, 사이트 콘솔 (React), 공통 UI 패키지 |
| `deploy/` | compose 파일(망 구간별), Java·콘솔 Dockerfile, dev CA 스크립트 |

## 자주 쓰는 명령

```bash
# 한 서비스만 다시 빌드·기동
docker compose up -d --build uplink

# 테스트 (컨테이너 안에서 Gradle 실행)
docker build -f deploy/docker/java.Dockerfile --target test --build-arg MODULE=edge:uplink .

# 로컬 버스 엿보기
docker compose exec local-bus mosquitto_sub -u c03 -P dev-c03 -t 'local/v1/#' -v

# Kafka 토픽 확인
docker compose exec kafka /opt/kafka/bin/kafka-topics.sh --bootstrap-server localhost:9092 --list

# 장애 시나리오: 브리지 중지 → 엣지 버퍼링 → 재기동 후 재전송
docker compose kill bridge && sleep 120 && docker compose start bridge

# 전체 정지 (데이터 유지) / 완전 초기화
docker compose down
docker compose down -v && rm -rf ../pki/out
```

## 범위

MVP 범위와 컨셉 대비 단순화 항목은 [docs/spec/00-overview.md §7](docs/spec/00-overview.md), 2차 구현 항목은 [docs/spec/06-phase2.md](docs/spec/06-phase2.md)를 본다.
