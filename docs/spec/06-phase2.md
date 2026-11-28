# 2차 구현 범위

> MVP(00~05 문서)에서 제외하거나 단순화한 항목을 모아 둔 문서. 각 항목은 MVP 코드의 어느 지점을 교체·확장하는지, 무엇이 끝나면 완료인지를 함께 적는다.
> 우선순위: **P1** 운영 투입 전 필수 · **P2** 운영 초기 · **P3** 확장

## 1. 요약

| # | 항목 | 영역 | 우선순위 | MVP 상태 | 교체·확장 지점 |
|---|---|---|---|---|---|
| 1 | C04 명령 에이전트 (PLC 핸드셰이크) | 엣지 | P1 | cmd-stub | `edge/cmd-agent` 신규, cmd-stub 제거 |
| 2 | C05 헬스·섀도 | 엣지 | P1 | C03가 `_sys/*` 일부 발행 | `edge/health-shadow` 신규, C03 헬스 코드 제거 |
| 3 | 섀도 (desired / reported) | 전 구간 | P2 | 토픽만 예약 | C11, C07, C03, C05 |
| 4 | 브리지 active-standby | 사이트 | P1 | 단일 인스턴스 | `LeaderElector` 구현 교체 |
| 5 | Kafka 3+3 클러스터, TLS, ACL | 허브 | P1 | 단일 노드 PLAINTEXT | compose/K8s, `spring.kafka.security.*` |
| 6 | 사내 PKI 연동 · 엣지 발급/갱신 경로 | 공통 | P1 | 허브 내장 dev CA, 서버측 키 생성 | `CertificateIssuer` 교체, CSR 기반 |
| 7 | CRL / OCSP | 사이트 | P1 | 강제 종료로 대체 | EMQX 리스너 설정 |
| 8 | TPM 키 보관 (C03) | 엣지 | P1 | PEM 파일 | `KeyMaterialProvider` 교체 |
| 9 | KMS/HSM 명령 서명 (C10) | 허브 | P1 | 로컬 Ed25519 파일 | `CommandSigner` 교체 |
| 10 | G2 정책(OPA) · G3 승인 | 허브 | P1 | G1 + write_policy | `CommandGate` 체인에 추가 |
| 11 | Keycloak OIDC (콘솔·API) | 공통 | P1 | 설정 파일 사용자 | Spring Security 설정 교체 |
| 12 | SAN 기반 `{G}` ACL | 사이트 | P2 | ACL 리터럴 | EMQX 인증 확장 또는 OU 대안 |
| 13 | C16 UNS 퍼블리셔 · UNS 브로커 | 허브 | P2 | 없음 | `hub/uns-publisher` 신규 |
| 14 | C13 그룹 원본 + 사업부 복제 | 허브 | P2 | 허브 DB 단일 테이블 | `hub/asset-registry` 분리 |
| 15 | 허브 서비스 앱 분리 | 허브 | P2 | 단일 배포 단위 | 패키지별 앱 분리 |
| 16 | S7 · MC 드라이버, B형 쓰기 | 엣지 | P2 | Modbus·OPC UA | `ProtocolDriver` SPI |
| 17 | OPC UA 보안 정책 | 엣지 | P2 | `security: none` | Milo 클라이언트 설정 |
| 18 | 시계열 DB 연동 | 허브 | P2 | 메모리 최신값 캐시 | 신규 싱크 |
| 19 | 관측 (Grafana · 알림) | 공통 | P2 | Prometheus 엔드포인트만 | 신규 스택 |
| 20 | K8s 배포 · 다중 사이트 운영 | 공통 | P3 | docker compose, 사이트 1개 | Helm 차트 |
| 21 | 엣지 원격 배포 (Harbor 미러, F3·F6) | 엣지 | P3 | 수동 compose | 신규 |
| 22 | 기타 채널 (F2 NTP, F5 스키마 레지스트리, F7·F8 예외 어댑터, F10 로그) | 공통 | P3 | 없음 | 신규 |

## 2. 항목별 상세

### 2.1 C04 명령 에이전트 (P1)

- Java 21 / Spring Boot 3, 사내 개발. 네트워크 `edge-internal` + `edge-ot`.
- G4 검증: 서명·kid, 대상 ID, 만료(TTL), 중복 commandId(영속 저장, 재기동 후에도 유지), **로컬 화이트리스트**(설비·태그·값 범위, 엣지 로컬 파일), **로컬 비활성 스위치**(원격 변경 불가, 물리 스위치 또는 로컬 파일), 사전조건(예: RUN_STATE).
- PLC 핸드셰이크: 명령 전용 영역에 `CMD_SEQ`·`CMD_CODE`·`CMD_VALUE` 쓰기 → `CMD_REQ=1` → 2초 내 `CMD_ACK` 또는 `CMD_NAK + CMD_REASON`. 설정값 레지스터에 직접 쓰지 않는다.
- ACK: `RECEIVED → EXECUTED → VERIFIED`(readback 비교), 거부는 `REJECTED + reasonCode`.
- B형(상용 SW가 쓰기 대행): `local/v1/cmd/write/{deviceId}` 발행, C01이 구독.
- HA: L3 명령 대상 설비를 맡은 엣지는 C04 2대 active-standby.
- 2단계: ACK에 TPM 서명 추가.
- plc-sim에 명령 영역·인터록 시뮬레이션 추가.
- **완료 기준**: 컨셉 ⑤⑥ 시퀀스가 실제 PLC 쓰기까지 동작하고, 인터록 거부·타임아웃·로컬 스위치 거부가 reasonCode로 돌아온다.

### 2.2 C05 헬스·섀도 (P1)

- 60초 주기 `local/v1/sys`: CPU·메모리·디스크 %, 버퍼 적재량·잔여 시간, NTP 시각 오차, PLC 연결 상태, 인증서 잔여 일수.
- 호스트·컨테이너 지표는 C15가 기록한 `/run/iiot/host-metrics.json`을 읽기 전용으로 읽는다(Docker 소켓 접근 금지).
- C03는 자체 헬스 발행을 멈추고 `local/v1/sys`를 NDATA `_sys/*`로 변환만 한다.
- 시각 오차 100ms 초과 경보.
- **완료 기준**: 허브 C12가 C05 메트릭으로 상태를 판정하고, 허브 콘솔 H7에 표시된다.

### 2.3 섀도 (P2)

- 흐름: 허브 C11 desired 변경 → `iiot.device.shadow.desired.{site}` → C07 → `iiot/v1/{G}/{E}/shadow/desired`(retain) → C03 → `local/v1/shadow/desired` → C05 적용 → reported 역방향 → `iiot.device.shadow.reported` → C11 저장(Redis + PostgreSQL).
- 명령 서명 공개키는 섀도로 바꿀 수 없다(서명된 배포 번들로만 변경).
- 허브 콘솔에 섀도 편집·차이(desired vs reported) 화면 추가.
- **완료 기준**: desired 변경이 엣지에 반영되고 reported가 일치하면 콘솔에 "동기화됨"으로 표시된다.

### 2.4 브리지 active-standby (P1)

- K8s Lease 기반 리더 선출(compose 환경은 PostgreSQL advisory lock 또는 Redis 락 대안).
- 리더만 MQTT 구독·STATE 발행·하향 컨슈머 실행. standby는 Kafka·브로커 연결만 준비.
- 장애 전환 30초 이내. 같은 clientId(`bridge-{G}`)를 쓰므로 새 리더 접속 시 이전 세션이 밀려난다.
- 처리량 한계 시 group_id를 나눠 브리지 쌍 추가.
- **완료 기준**: 리더 강제 종료 후 30초 내 standby가 STATE online을 재발행하고, 엣지 버퍼 재전송으로 결손 0.

### 2.5 Kafka 클러스터 · 보안 (P1)

- KRaft 컨트롤러 3 + 브로커 3, RF=3, `min.insync.replicas=2`.
- 9093 TLS, 클라이언트 인증 mTLS 또는 SASL/OAUTHBEARER(서비스별 ID).
- ACL: 브리지는 자기 사이트 토픽만, `iiot.cmd.request.*` 쓰기는 C10만, 서비스별 최소 권한. C11 사이트 등록 시 ACL도 함께 프로비저닝.
- **완료 기준**: 브로커 1대 정지 중에도 발행·소비가 계속되고, 권한 없는 주체의 쓰기가 거부된다.

### 2.6 사내 PKI 연동 · 발급/갱신 경로 (P1)

- 엣지가 TPM에서 키를 만들고 CSR 제출 → PKI가 C11 등록값과 대조 → CN·SAN 기입 후 서명. 서버는 개인키를 보지 않는다.
- 컨셉 F 표에 없는 **엣지 ↔ PKI 발급·갱신 채널 정의**(EST 또는 SCEP 검토).
- 유효기간 1년, 만료 30일 전 자동 갱신, 7일 전 경보. C03는 갱신 후 재접속.
- **완료 기준**: 사람 개입 없이 인증서가 갱신되고, 등록되지 않은 값의 CSR은 거부된다.

### 2.7 CRL / OCSP (P1)

- 사이트 브로커에 CRL 배포 지점 또는 OCSP stapling 설정, 폐기 반영 1시간 이내.
- 허브 콘솔에서 인증서 폐기 → CRL 갱신 → 브로커 반영 → 해당 클라이언트 강제 종료.
- **완료 기준**: 폐기된 엣지 인증서로 재접속이 1시간 내 거부된다.

### 2.8 TPM 키 (P1) · 2.9 KMS/HSM 서명 (P1)

- C03: PKCS#11(tpm2-pkcs11)로 TLS 키 사용, 키 반출 불가.
- C10: KMS/HSM의 Ed25519 키로 서명, 허브 서비스는 개인키를 갖지 않음. kid 교체(키 롤오버) 절차와 엣지 공개키 번들 배포 절차 정의.
- **완료 기준**: 파일 키가 저장소·이미지·볼륨 어디에도 없다.

### 2.10 G2 정책 · G3 승인 (P1)

- G2: OPA(Rego) 정책 — 시간대, 설비 상태, 값 변화량, 요청자 조직 등.
- G3: 위험 등급 높은 명령은 2인 승인(요청 → 승인 → 발행). 승인 대기 중 TTL 시작 안 함.
- 허브 콘솔에 승인함 화면 추가.
- **완료 기준**: 정책 위반 명령은 `REJECTED_HUB (E_POLICY_OPA)`, 승인 필요 명령은 승인 전 발행되지 않는다.

### 2.11 Keycloak OIDC (P1)

- 허브·사이트 콘솔 로그인, API는 JWT 검증. 역할(VIEWER/OPERATOR/ADMIN)을 Keycloak 클라이언트 역할로 매핑.
- 사이트 콘솔은 DMZ에서 접근 가능한 IdP 경로 확인 필요.

### 2.12 SAN 기반 `{G}` ACL (P2)

- 브로커 ACL이 인증서 SAN URI의 `{G}`까지 검사. EMQX가 SAN 변수를 지원하지 않으면 DN의 `OU={G}`로 대안 적용.
- 하나의 브로커가 여러 group_id를 받는 구성(대형 사이트)에서 필요.

### 2.13 C16 UNS 퍼블리셔 · UNS 브로커 (P2)

- 컨셉 "식별자·토픽 흐름 ④" 전체: `iiot.std` + `iiot.device.state` → ISA-95 경로(`hhi/{site}/{area}/{line}/{asset}/{metric}`) → `iiot.uns.state`(compacted) 먼저, UNS 브로커(EMQX, Keycloak JWT ACL) 다음.
- `uns_policy`(deadband, 최소 간격, retain, 보안 등급), 신선도(`stale`, `q:"BAD"`), 경로 변경 시 구 경로 retain 삭제, 무변화 10분 재발행, Message Expiry 30분, LWT `hhi/_uns/{BU}/status`.
- 보안 등급별 루트 분리(`hhi/…`, `int/hhi/…`, restricted 미발행).
- C13에 `asset_node`(5단 계층), `std_metric.uns_name`, `uns_policy` 추가.
- **완료 기준**: MES 역할 클라이언트가 사이트 범위 구독으로 retained 초기값을 받고, 자산 이동 시 경로가 바뀐다.

### 2.14 C13 그룹 원본 + 사업부 복제 (P2) · 2.15 허브 앱 분리 (P2)

- C13을 별도 서비스로 분리, 그룹(데이터표준 담당 조직) 원본 → 사업부 읽기 전용 복제(변경 이벤트 전파).
- hub-service를 ingest / command / registry / state 앱으로 분리. MVP에서 패키지 간 직접 테이블 접근을 금지했으므로 API 경계 그대로 분리.

### 2.16 S7 · MC 드라이버, B형 쓰기 (P2) · 2.17 OPC UA 보안 (P2)

- `ProtocolDriver` 구현 추가: Siemens S7(PLC4X 또는 Moka7), Mitsubishi MC 프로토콜(3E 프레임).
- 상용 SW 사용 시: 클라우드 연결·원격 쓰기 기능 끔(운영 가이드), C04 지시만 쓰기.
- OPC UA: Basic256Sha256 + 인증서 신뢰 목록.
- 수집 설정 무중단 반영(hot reload).

### 2.18 시계열 DB (P2) · 2.19 관측 (P2)

- `iiot.std` → TimescaleDB 또는 InfluxDB 싱크, 허브 콘솔 데이터 탐색 화면을 시계열 DB 조회로 전환.
- Prometheus + Grafana 대시보드(수집량, lag, 버퍼, seq gap, 명령 성공률), Alertmanager 경보(엣지 OFFLINE, 버퍼 90%, lag 임계, 인증서 만료 7일 전).

### 2.20 K8s · 다중 사이트 (P3) · 2.21 엣지 원격 배포 (P3) · 2.22 기타 채널 (P3)

- Helm 차트(허브·사이트), 사이트별 values. 다중 사이트 동시 운영 시험.
- 엣지 배포 번들 서명, Harbor 미러(F3)·복제(F6)로 이미지 배포.
- F2 NTP, F5 스키마 레지스트리(계약 버전 관리), F7·F8 예외 어댑터, F10 로그 수집.

## 3. 권장 순서

```
1단계(운영 전 필수): 5 Kafka 보안 → 6·7·8 PKI/CRL/TPM → 9·10·11 서명·정책·인증 → 4 브리지 HA → 1 C04 → 2 C05
2단계(운영 초기):    3 섀도 → 16·17 드라이버 → 18·19 시계열·관측 → 12 SAN ACL
3단계(확장):         14·15 분리 → 13 UNS → 20·21·22
```
