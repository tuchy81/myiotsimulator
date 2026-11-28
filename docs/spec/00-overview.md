# IIoT 메시지 브로커 MVP 개발 스펙 — 개요

> 기준 문서: `IIoT 엣지–DMZ–IT 연결·식별자 탐색기.html` (이하 "컨셉")
> 작성일: 2026-11-28 · 상태: 초안 v0.1

## 1. 목적

컨셉의 목표 아키텍처 중 **메시지 경로(엣지 → DMZ → IT, 그리고 명령의 역방향)**를 한 대의 개발 PC에서 docker compose로 돌릴 수 있는 MVP로 구현한다.
PLC 시뮬레이터부터 Kafka `iiot.std.{site}`까지 데이터가 흐르고, 장애 시 버퍼링·Rebirth·재전송이 동작하며, 허브와 사이트를 각각의 관리 페이지에서 운영할 수 있어야 한다.

## 2. 범위

| 구분 | 컴포넌트 | 스펙 문서 | MVP 포함 |
|---|---|---|---|
| ① 허브 · Kafka | Kafka 클러스터, 허브 서비스(C09 수집, C10 명령, C11 레지스트리, C12 상태, C13-lite 자산 매핑), **허브 콘솔** | [01-hub-kafka.md](01-hub-kafka.md) | 포함 |
| ② 사이트 | C06 사이트 브로커, C07 사이트 브리지, **사이트 콘솔**(site-admin) | [02-site-broker-bridge.md](02-site-broker-bridge.md) | 포함 |
| ③ 엣지 | C03 업링크 에이전트, C02 로컬 버스, C01 수집 커넥터, PLC 시뮬레이터 | [03-edge.md](03-edge.md) | 포함 |
| 공통 | 계약 라이브러리(토픽 규칙·페이로드·헤더), 메시지 스키마 | [04-contracts.md](04-contracts.md) | 포함 |
| 공통 | 배포(compose·네트워크·PKI), 마일스톤, 인수 시나리오 | [05-deploy-milestones.md](05-deploy-milestones.md) | 포함 |
| 제외 | C04 명령 에이전트(개발용 스텁만), C05 헬스·섀도, C16 UNS 퍼블리셔, UNS 브로커, 섀도, F2·F3·F5~F10 채널 | [06-phase2.md](06-phase2.md) | 2차 |

## 3. MVP 구성도

```
 L4 IT망 (net: it)
 ┌───────────────────────────────────────────────────────────────┐
 │  hub-console(웹) ──HTTP──▶ hub-service (C09·C10·C11·C12·C13-lite + Admin API)
 │                                 │  ▲            │
 │                                 ▼  │            ▼
 │                            Kafka (KRaft)     PostgreSQL
 └──────────────────────────────────▲────────────────────────────┘
                                    │ F4 (브리지가 연결을 엶)
 L3.5 DMZ (net: dmz)                │
 ┌──────────────────────────────────┴────────────────────────────┐
 │  site-console(웹) ─▶ site-admin ─▶ EMQX REST / bridge Admin API
 │                                                               │
 │  C07 bridge ──MQTT mTLS──▶ C06 EMQX (8883)                    │
 └──────────────────────────────────▲────────────────────────────┘
                                    │ F1 (C03이 연결을 엶, net: edge-uplink)
 L2 엣지 호스트                     │
 ┌──────────────────────────────────┴────────────────────────────┐
 │  C03 uplink ──▶ C02 Mosquitto ◀── C01 collector   (edge-internal, 외부 차단)
 │                                       │
 │                                       ▼ (edge-ot)
 │                                  plc-sim (Modbus TCP) / opc-plc (OPC UA)
 └───────────────────────────────────────────────────────────────┘
```

화살표는 **연결을 여는 방향**이다. 컨셉의 원칙을 MVP에서도 그대로 지킨다.

## 4. 반드시 지키는 설계 원칙 (컨셉 계승)

1. **연결은 아래에서 위로 연다.** 브로커와 Kafka는 누구에게도 먼저 연결하지 않는다. 하향 메시지(STATE, NCMD, cmd/req)는 이미 열린 연결의 응답 방향으로 내려온다.
2. **OT로 들어오는 인바운드 연결은 0개다.** compose 네트워크로 이를 재현한다(05 문서 §2).
3. **상위망으로 나가는 엣지 모듈은 C03 하나다.** C01은 edge-uplink 네트워크에 붙지 않는다.
4. **중간 구간은 신뢰하지 않는다.** 명령 서명은 C10만 만들고, 검증은 엣지(C04, MVP는 스텁)만 한다. C03·C07·C06은 명령 원문을 수정하지 않는다.
5. **식별자는 원본 한 곳에서 정한다.** 엣지 ID는 C11 등록값 → 인증서 SAN, 자산 ID는 C13. 엣지는 자산 ID를 모른다.
6. **브리지는 페이로드를 변환하지 않는다.** Sparkplug 원본 바이트 + Kafka 헤더로 중계하고, 해석은 허브가 한다.

## 5. 기술 스택 (공통)

| 영역 | 선택 | 비고 |
|---|---|---|
| 서버 언어 | Java 21, Spring Boot 3.3+ | 컨셉 지정 |
| 빌드 | Gradle (Kotlin DSL) 멀티 모듈 | |
| Sparkplug | Eclipse Tahu (`tahu-core`) | Sparkplug B 3.0 인코딩 |
| MQTT 클라이언트 | HiveMQ MQTT Client 1.3.x (MQTT 5) | C01·C03·C07·site-admin 공용 |
| Kafka 클라이언트 | Spring Kafka | |
| 사이트 브로커 | EMQX 5.8.x | REST API로 관리 페이지 구현. 5.9부터 라이선스가 바뀌므로 버전 고정, 운영 도입 전 라이선스 검토 |
| 로컬 버스 | Eclipse Mosquitto 2.0.x | |
| Kafka | Apache Kafka 3.9 (KRaft, `apache/kafka` 이미지) | |
| DB | PostgreSQL 16 | 허브 전용 |
| 산업 프로토콜 | Modbus TCP: digitalpetri modbus / OPC UA: Eclipse Milo | |
| 콘솔(웹) | React 18 + Vite + TypeScript, Mantine, TanStack Query, ECharts | 두 콘솔은 pnpm 워크스페이스로 UI 패키지 공유 |
| 실시간 갱신 | SSE (Server-Sent Events) | |
| 관측 | Micrometer + Prometheus 엔드포인트 (`/actuator/prometheus`) | 대시보드는 2차 |

## 6. 저장소 구조

```
myiotsimulator/
├─ contracts/                 # 공통 계약 라이브러리 (Java) — 04 문서
├─ edge/
│  ├─ collector/              # C01 수집 커넥터
│  ├─ uplink/                 # C03 업링크 에이전트
│  ├─ local-bus/              # C02 Mosquitto 설정 (conf, acl, passwd)
│  └─ cmd-stub/               # C04 개발용 스텁 (운영 배포 금지)
├─ site/
│  ├─ broker/                 # C06 EMQX 설정 (emqx.conf, acl.conf)
│  ├─ bridge/                 # C07 사이트 브리지
│  └─ site-admin/             # 사이트 콘솔 백엔드
├─ hub/
│  └─ hub-service/            # C09·C10·C11·C12·C13-lite + Admin API
├─ consoles/                  # pnpm workspace
│  ├─ packages/ui/            # 공통 컴포넌트 (테이블, 상태 배지, Sparkplug 뷰어)
│  ├─ hub-console/
│  └─ site-console/
├─ sim/
│  └─ plc-sim/                # Modbus TCP PLC 시뮬레이터
├─ deploy/
│  ├─ compose/                # docker-compose.yml, .env 템플릿
│  └─ pki/                    # dev CA 부트스트랩 스크립트
└─ docs/spec/
```

## 7. MVP에서 컨셉과 달리 단순화한 것

목표 아키텍처와 다르게 구현하는 부분은 아래 표에만 둔다. 코드에서 각 항목은 설정 또는 인터페이스로 분리해 2차에서 교체할 수 있게 한다.

| 컨셉 | MVP | 교체 지점 |
|---|---|---|
| Kafka 브로커 3 + 컨트롤러 3, RF=3, minISR=2 | 단일 노드 KRaft, RF=1 | 토픽 생성 설정값 |
| Kafka 9093 TLS + ACL | 내부 네트워크 PLAINTEXT, ACL 없음 | `spring.kafka.security.*` |
| C07 active-standby (K8s Lease) | 단일 인스턴스 | `LeaderElector` 인터페이스 |
| C03 mTLS 키 = TPM | 파일 키 (PEM) | `KeyMaterialProvider` 인터페이스 |
| C10 서명 = KMS/HSM Ed25519 | 로컬 Ed25519 키 파일 | `CommandSigner` 인터페이스 |
| C10 G2 OPA 정책, G3 승인 | G1(역할) + `write_policy` 범위 검사만 | `CommandGate` 체인 |
| 사내 PKI + C11 대조 | 허브 내장 dev CA (C11 등록값으로만 발급) | `CertificateIssuer` 인터페이스 |
| C04 명령 에이전트 | cmd-stub (서명·만료·중복 검증 후 ACK, PLC 쓰기 없음) | 2차에 실제 C04 |
| C05 헬스 | C03이 자체 `_sys/*` 일부를 NDATA로 발행 | 2차에 C05 |
| C13 그룹 원본 + 사업부 복제 | 허브 DB 단일 테이블 (asset, std_metric, metric_binding) | |
| Redis (섀도) | 사용 안 함, 섀도 기능 2차 | |
| CRL/OCSP | 미구현. 콘솔에서 클라이언트 강제 종료로 대체 | |

## 8. 구현 메모 (스펙과 다르게 구현한 부분)

MVP 구현 과정에서 아래처럼 바꿨다. 스펙 본문보다 이 표가 우선한다.

| 항목 | 스펙 | 구현 | 이유 |
|---|---|---|---|
| Sparkplug 인코딩 | Eclipse Tahu | Tahu `sparkplug_b.proto`와 필드 번호가 같은 부분집합을 protobuf로 직접 생성 (`contracts/src/main/proto`) | 라이브러리 API 의존 없이 와이어 호환 유지 |
| 명령 JWS | nimbus-jose-jwt | JDK 내장 Ed25519로 직접 구현 (`CommandJws`) | Ed25519에 추가 의존성(Tink)이 필요해서 |
| Modbus | digitalpetri modbus | j2mod 3.2.1 (C01 클라이언트, plc-sim 서버) | |
| OPC UA 수집 | 구독 방식 | `samplingMs` 주기 폴링 읽기 | 단순화. 2차에 구독으로 전환 |
| C07 Kafka 클라이언트 | Spring Kafka | `kafka-clients` 직접 사용 | PUBACK·오프셋 커밋 시점 제어 |
| C03 alias | 장치별 1부터 | 엣지 노드 전체에서 유일 | Sparkplug 권장 방식 |
| C03 `_sys/*` 메트릭 | — | NBIRTH·NDATA에서 이름으로 전송(alias 없음) | |
| C02 Mosquitto | — | `queue_qos0_messages true` 추가 | C03 재기동 중 raw 유실 방지 |
| EMQX 노드 이름 | `emqx@site-broker` | `emqx@127.0.0.1` | `emqx ctl status` 헬스체크 호환 |
| ACL | 규칙 4·5 분리 | 한 규칙으로 병합, site-admin용 `site-admin/authz/deny` 구독 허용 추가 | ACL 거부 이벤트를 룰 엔진으로 콘솔에 전달 |
| 사이트 콘솔 서빙 | site-admin이 정적 파일 서빙 | 허브 콘솔과 같이 nginx 컨테이너(`site-console`, 3001) | 두 콘솔 배포 방식 통일 |
| 시드 | `make seed` | hub-service가 `HUB_SEED=true`일 때 기동 시 멱등 시드 | `docker compose up` 한 번으로 시연 가능 |
| PKI 부트스트랩 | 호스트에서 `make pki` | compose `pki-init` 서비스가 최초 기동 시 생성 | |

알려진 한계: F1(엣지↔브로커) 네트워크가 끊긴 직후 keepalive가 끊김을 감지하기 전(약 30~45초)에 보낸 QoS 0 DDATA는 유실될 수 있다. 브리지·Kafka 장애는 STATE 기반 버퍼링으로 결손 없이 처리된다. 경보·미매핑 집계는 허브 메모리에만 있어 재시작 시 초기화된다.
