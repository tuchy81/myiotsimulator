# 스펙 04. DMZ 사이트 스택과 사이트 콘솔 v1.1

> **이력 문서 (현재 기준 아님).** 스펙 04 v1.1 (1차 개발 기준). 내용은 현재 문서에 흡수됐고 어긋나면 현재 문서가 맞다. 현재 기준은 [아키텍처 v2.5](../specs-v2.3/iiot-platform-architecture.md)와 [구현 사양서 v2.4](../specs-v2.3/iiot-implementation-spec.md)(계약 2.0)이다.

| 항목 | 내용 |
|---|---|
| 버전 | 1.1 |
| 일자 | 2026-12-01 |
| 파트 | P4 |
| 상위 문서 | `iiot-architecture-v1.0.md`, `iiot-spec-00-interface-contract-v1.0.md` (IF-3, IF-4, IF-5, IF-6) |
| 맞물리는 파트 | P2 배포 모듈, P3 엣지 런타임, P5 Kafka 영역 |

## 1. 목적과 범위

- 사이트의 산업용 DMZ(L3.5)에 놓이는 구성요소를 한 묶음으로 설치하고, 화면에서 설정·점검·운영한다.
- 엣지나 Kafka가 없어도 스텁으로 단독 설치와 시험을 할 수 있어야 한다.

| 포함 | 제외 |
|---|---|
| C06 사이트 브로커 (EMQX Enterprise) 설정 | EMQX 제품 자체의 개발 |
| C07 사이트 브리지 | 엣지 런타임 (P3) |
| C20 인증서 등록 프록시 | 사내 PKI (연동만) |
| C08 예외 어댑터 (MQTT 인입형) | Kafka 클러스터 (P5) |
| Harbor 미러, NTP, 로그 수집기의 설치 정의 | 허브 서비스 (2차) |
| 사이트 콘솔 (설치 점검, 운영 화면, 간이 레지스트리) | |
| 설치 패키지, 시험 키트 (엣지 스텁) | |

## 2. 구성

```mermaid
%%{init: {"theme": "neutral"}}%%
flowchart BT
  EDGE["엣지 C03 · C15"]
  subgraph DMZ["L3.5 DMZ 사이트 스택"]
    EMQX["C06 사이트 브로커"]
    BR["C07 브리지 (active-standby)"]
    RA["C20 인증서 등록 프록시"]
    HAR["Harbor 미러"]
    AD["C08 예외 어댑터"]
    CON["사이트 콘솔"]
    DB[("콘솔 DB")]
  end
  KAF["사업부 Kafka"]
  PKI["사내 PKI"]
  EDGE -->|8883| EMQX
  EDGE -->|8443| RA
  EDGE -->|443| HAR
  BR -->|8884| EMQX
  AD -->|8884| EMQX
  BR -->|9093| KAF
  RA -->|443| PKI
  CON --> EMQX
  CON --> BR
  CON --> RA
  CON --> HAR
  CON --- DB
```

| 구성요소 | 구현 | 수량 | 포트 |
|---|---|---|---|
| C06 사이트 브로커 | EMQX Enterprise | 1 또는 3 | 8883 (edge), 8884 (bridge), 8885 (ext), 관리 API는 내부 전용 |
| C07 사이트 브리지 | Java 21, Spring Boot 3, Eclipse Tahu, Spring Kafka | 2 | 내부 관리 8081 |
| C20 인증서 등록 프록시 | Java 21, Spring Boot 3 | 2 | 8443 |
| C08 예외 어댑터 | Java 21, Spring Boot 3 | 0–2 | 내부 관리 8082 |
| Harbor 미러 | Harbor | 1 | 443 |
| NTP | chrony | 2 | 123/UDP |
| 로그 수집기 | Loki 게이트웨이 | 1 | 제품 기본 |
| 사이트 콘솔 | Spring Boot 3 (API) + Vue 3 (화면) | 1 | 443 (운영자용, IT 쪽에서 접속) |
| 콘솔 DB | PostgreSQL | 1 | 내부 전용 |

## 3. 설치

### 3.1 설치 방식

| 방식 | 대상 | 브리지 이중화 | 브로커 |
|---|---|---|---|
| Compose | 개발, 시험, 엣지 50대 미만 사이트 | 단일 인스턴스 (엣지 저널이 장애를 흡수) | 단일 노드 |
| Kubernetes (Helm) | 엣지 50대 이상, 무중단이 필요한 사이트 | active-standby (Lease 리더 선출) | 3노드 |

- 두 방식 모두 같은 설정 파일 `site.yaml`을 입력으로 쓴다 (MUST).
- 설치 명령은 하나다: `./iiot-site install -f site.yaml` (Compose) 또는 `helm install iiot-site … -f site.yaml`.

### 3.2 `site.yaml`

```yaml
apiVersion: iiot/v1
kind: SiteConfig
site: HHI-D01-P03
dns:
  broker: mqtt.p03.local
  ra: est.p03.local
  registry: harbor.p03.local
  console: site-console.p03.local
broker:
  nodes: 1
  licenseFile: /etc/iiot-site/emqx.lic
  bridgeQueueLen: 200000
  edgeMessagesRate: "2000/s"
  edgeMaxConnRate: "10/s"
bridge:
  hostId: bridge-HHI-D01-P03
  kafkaOfflineAfterMs: 5000
  kafka: { packageFile: /etc/iiot-site/bridge-conn.json }   # Kafka 콘솔이 내보낸 접속 패키지
ra:
  mode: pki            # pki | dev
  pkiUrl: https://pki.hd.local/api
  tokenTtlHours: 24
registry:
  upstream: harbor.hd.local
ext:
  enabled: false
console:
  oidcIssuer: https://sso.hd.local/realms/iiot
```

### 3.3 설치 뒤 초기 설정 (콘솔 마법사)

1. 사전 점검: DNS 해석, 방화벽(F4, F12 방향), 시각 동기, 디스크, 인증서 유효성.
2. 브로커 적용: 리스너 3개, zone, 클라이언트 속성, ACL, 한도.
3. Kafka 연결: 접속 패키지를 올려 토픽 쓰기·읽기 권한을 확인.
4. PKI 연결: 시험 CSR로 발급 경로 확인 (운영 모드).
5. Harbor 미러: 상위 저장소 복제 확인.
6. 사후 점검: 내장 엣지 스텁 1대로 등록 → BIRTH → `iiot.raw` 도착까지 확인.

- 각 단계는 결과(통과, 경고, 실패)와 원인을 남긴다. 실패한 단계부터 다시 실행할 수 있어야 한다 (MUST).

## 4. C06 사이트 브로커 설정

콘솔이 `site.yaml`에서 아래 설정을 만들어 적용한다.

### 4.1 리스너와 zone

| 리스너 | 포트 | zone | 인증 | 설정 |
|---|---|---|---|---|
| edge | 8883 | `edge` | mTLS, 인증서 CN을 사용자명으로 | 발행률 `edgeMessagesRate`, 접속률 `edgeMaxConnRate` |
| bridge | 8884 | `bridge` | mTLS (`bridge-{site}`, 콘솔, 어댑터) | 세션 큐 `bridgeQueueLen`, 세션 힙 한도 512MB 이상 |
| ext | 8885 | `ext` | mTLS 또는 TLS + 계정 | mountpoint `ext/v1/${username}/`, 발행률 한도, 메시지 64KB 이하 |

### 4.2 클라이언트 속성과 ACL

- 클라이언트 속성 `edge`는 인증서 CN에서, `grp`는 DN의 OU에서 뽑는다 (표현식은 아키텍처 O12에서 확정).

| 대상 | 동작 | 토픽 |
|---|---|---|
| 엣지 | publish | `spBv1.0/${grp}/{NBIRTH,NDATA,DBIRTH,DDATA,DDEATH}/${edge}/#` (타입별 규칙 5개) |
| 엣지 | publish | `iiot/v1/${grp}/${edge}/cmd/ack`, `iiot/v1/${grp}/${edge}/shadow/reported` |
| 엣지 | subscribe | `spBv1.0/STATE/bridge-${grp}`, `spBv1.0/${grp}/NCMD/${edge}` |
| 엣지 | subscribe | `iiot/v1/${grp}/${edge}/cmd/req`, `iiot/v1/${grp}/${edge}/shadow/desired` |
| 브리지 | publish | `spBv1.0/STATE/bridge-{site}`, `spBv1.0/{site}/NCMD/+`, `iiot/v1/{site}/+/cmd/req`, `iiot/v1/{site}/+/shadow/desired` |
| 브리지 | subscribe | `spBv1.0/{site}/#`, `iiot/v1/{site}/+/cmd/ack`, `iiot/v1/{site}/+/shadow/reported` |
| 콘솔 | subscribe | `spBv1.0/{site}/#`, `spBv1.0/STATE/#` (읽기 전용) |
| ext 장치 | publish | 자기 접두어 아래 (mountpoint 적용 전 기준 `#`) |
| 예외 어댑터 | subscribe | `ext/v1/#` |
| 예외 어댑터 | publish | `spBv1.0/{site}/+/EXT-+/#` (가상 엣지 ID는 `EXT-`로 시작) |
| 모두 | deny | `spBv1.0/+/DCMD/#` |
| 그 외 | deny | 전체 |

### 4.3 감시 항목

| 항목 | 경보 조건 |
|---|---|
| 브리지 세션 큐 길이 | 한도의 50% 초과 |
| 큐 드롭 건수 | 1건 이상 |
| 엣지 발행률 한도 도달 | 1회 이상 |
| 인증 실패 | 분당 10회 초과 |
| ACL 거부 | 엣지별 분당 1회 초과 |
| 설정 어긋남 | 1건 이상 |
| 라이선스 만료 | 30일 전부터 |
| 접속 수 | 라이선스 한도의 80% 초과 |

### 4.4 설정의 원본과 어긋남 검사

- 브로커 설정의 원본은 `site.yaml`이다. 리스너, zone, 클라이언트 속성, ACL, 한도는 콘솔이 이 파일에서 만들어 적용한다 (MUST).
- 콘솔은 5분마다 브로커의 실제 설정을 읽어 원본과 비교한다. Kafka 콘솔의 카탈로그 차이 검사와 같은 방식이다.

| 차이의 종류 | 예 | 처리 |
|---|---|---|
| 값이 다름 | 세션 큐 길이가 원본은 200,000인데 실제는 1,000 | 경보. 화면에서 "원본으로 되돌리기" |
| 원본에 없는 항목 | 누군가 추가한 ACL 규칙, 리스너 | 경보. 화면에서 삭제하거나 원본에 반영 |
| 실제에 없는 항목 | 적용이 빠진 규칙 | 경보. 화면에서 재적용 |

- 화면에서 한도를 바꾸면 `site.yaml`을 먼저 고치고 그다음 브로커에 적용한다. 순서를 뒤집지 않는다 (MUST).
- 설정 변경 이력은 변경 전후 값과 함께 감사 기록에 남긴다 (MUST).

### 4.5 EMQX 자체 대시보드와의 관계

| 항목 | 규칙 | 수준 |
|---|---|---|
| 용도 | 제품 대시보드와 관리 API는 장애 분석용으로만 쓴다 | MUST |
| 접근 | 운영망의 지정 단말에서만 접속. 계정은 admin 역할자에게만 개별 발급 | MUST |
| 설정 변경 | 제품 대시보드로 설정을 바꾸지 않는다. 변경은 사이트 콘솔로만 한다 | MUST |
| 긴급 변경 | 장애 대응으로 직접 바꿨다면 24시간 안에 `site.yaml`에 반영하거나 되돌린다. 그동안은 어긋남 경보가 유지된다 | MUST |
| 메시지 발행 | 제품 대시보드의 발행 도구는 운영 환경에서 쓰지 않는다. 콘솔 계정에도 발행 권한이 없다 | MUST |

## 5. C07 사이트 브리지

### 5.1 책임

- Sparkplug Primary Host로 동작하고, MQTT와 Kafka 사이를 스펙 00의 6장 라우팅대로 중계한다.
- 메트릭 값은 해석하지 않는다. seq, 메시지 타입, 노드 수준 메시지(lifecycle, health)만 읽는다.

### 5.2 동작 규칙

| 규칙 | 내용 | 수준 |
|---|---|---|
| STATE | 접속 시 Will(offline)을 걸고, 구독을 마친 뒤 online을 retain으로 발행 | MUST |
| Kafka 장애 | produce가 `kafkaOfflineAfterMs`(5초) 넘게 실패하면 STATE offline. 회복이 10초 유지되면 online | MUST |
| seq | 엣지별로 연속성을 확인. 끊기면 NCMD Rebirth를 보내고 60초 안에 같은 엣지에 다시 보내지 않음 | MUST |
| birth 토픽 | NBIRTH·DBIRTH를 `iiot.device.birth.{site}`에도 씀 | MUST |
| 순서 | 한 엣지의 메시지는 받은 순서대로 produce | MUST |
| 하향 | Kafka에서 읽은 명령을 MQTT에 발행한 뒤 오프셋 커밋. 대상 엣지가 다른 사이트면 버리고 기록 | MUST |
| 리더 | 액티브만 구독과 STATE 발행을 한다. 전환 30초 이내 | MUST (Kubernetes) |
| 배치 | 프로듀서 `linger.ms` 20, `batch.size` 256KB, 압축 lz4 | SHOULD |

### 5.3 관리 API (내부 전용)

| 메서드 | 경로 | 내용 |
|---|---|---|
| GET | `/admin/status` | 역할(active, standby), STATE, MQTT·Kafka 연결, 마지막 produce 지연 |
| GET | `/admin/edges` | 엣지별 마지막 BIRTH, seq 오류 수, 마지막 수신 시각, 장치 수 |
| GET | `/admin/edges/{edge}` | 장치 목록, 최근 lifecycle, 최근 헬스 값 |
| POST | `/admin/edges/{edge}/rebirth` | Rebirth 요청 |
| POST | `/admin/failover` | 액티브 양보 (Kubernetes) |
| POST, DELETE, GET | `/admin/edges/{edge}/trace` | 메시지 흐름 추적 시작·중지·조회. 엣지별 최근 200건의 머리 정보, 최대 5대, 30분 뒤 자동 중지 |
| GET | `/actuator/health`, `/actuator/prometheus` | 헬스, 지표 |

주요 지표: `iiot_bridge_mqtt_received_total`, `iiot_bridge_kafka_produced_total`, `iiot_bridge_produce_latency_seconds`, `iiot_bridge_seq_gap_total`, `iiot_bridge_state_offline_seconds_total`, `iiot_bridge_rebirth_sent_total`.

## 6. C20 인증서 등록 프록시

| 항목 | 내용 |
|---|---|
| 경로 | 스펙 00의 7장 (EST) |
| 최초 발급 | 토큰 검증(존재, 미사용, 미만료, 엣지 ID 일치) → CSR의 CN·SAN이 등록값과 같은지 확인 → PKI에 전달 |
| 갱신 | 클라이언트 인증서 검증(폐기 여부 포함) → CSR의 ID가 인증서와 같은지 확인 → PKI에 전달 |
| 기록 | 요청마다 엣지 ID, 결과, 사유, 인증서 일련번호, 만료일을 콘솔 DB에 저장 |
| 권한 | 발급 권한 없음. 서명은 PKI만 한다. 최종 대조도 PKI가 한다 |
| 개발 모드 | `ra.mode: dev`이면 내장 개발 CA로 발급. 운영 설치에서는 켤 수 없어야 한다 (MUST) |

- 등록값의 출처는 1차 개발에서는 콘솔의 간이 레지스트리(8.3), 2차부터는 C11이다.

## 7. C08 예외 어댑터 (MQTT 인입형)

- `ext/v1/#`을 구독해 소스별로 가상 엣지 노드(`EXT-{이름}-{번호}`)를 만들고, Sparkplug로 다시 발행한다.
- BIRTH, seq, DEATH, STATE 확인, 디스크 버퍼(24시간)를 엣지의 C03와 같은 규칙으로 구현한다. 공통 계약 라이브러리를 쓴다.
- 소스별 매핑(JSON 경로 → 태그, 타입, 단위)은 콘솔에서 등록한다.
- 수집 전용이다. 하향 토픽은 다루지 않는다 (MUST).
- 구독은 영속 세션, QoS 1이다.

## 8. 사이트 콘솔

### 8.1 기술 기준

| 항목 | 선택 |
|---|---|
| API | Java 21, Spring Boot 3, Springdoc OpenAPI |
| 화면 | Vue 3 |
| 인증 | Keycloak OIDC. 역할 `viewer`, `operator`, `admin` |
| 저장 | PostgreSQL (등록 정보, 토큰, 인증서 이력, 감사 기록) |
| 데이터 원천 | EMQX 관리 API, 브리지·어댑터 관리 API, C20, Harbor API, 브로커 읽기 전용 구독 |

### 8.2 화면

| # | 화면 | 볼 수 있는 것 | 할 수 있는 것 | 최소 역할 |
|---|---|---|---|---|
| D1 | 설치 점검 | 사전·사후 점검 결과, 구성요소 버전, 브로커 라이선스 만료일 | 초기 설정 마법사 실행, 단계 재실행 | admin |
| D2 | 대시보드 | 구성요소 상태, 온라인 엣지 수, 초당 메시지, STATE, 경보 | — | viewer |
| D3 | 엣지 | 목록(온라인, 마지막 BIRTH, seq 오류, 저널 상태, 인증서 잔여, 배포 리비전), 상세(장치, 헬스 추세, 최근 메시지 흐름) | Rebirth 요청, 접속 끊기, 메시지 흐름 추적 시작·중지 | operator |
| D4 | 엣지 온보딩 | 등록된 엣지, 토큰 상태, 설정 번들 이력 | 엣지 등록, 토큰 발급, 엣지 설정 편집·검증·게시 | operator |
| D5 | 브로커 | 리스너, 접속 수, 세션 큐 길이, 드롭, 발행률, ACL 거부, 설정 어긋남, retained 메시지 목록, 버전·라이선스(만료일, 접속 수 한도 대비 사용률) | 설정 재적용, 한도 변경, 어긋남 되돌리기, retained 메시지 삭제, 세션 큐 비우기 | admin |
| D6 | 브리지 | 역할, STATE, Kafka 연결과 지연, 처리율, Rebirth 이력 | 액티브 전환 | admin |
| D7 | 인증서 | 발급·갱신 이력, 만료 임박 목록, 실패 사유 | 폐기 요청 전달, 토큰 무효화 | operator |
| D8 | 배포 | 미러 복제 상태, 링 태그가 가리키는 리비전, 엣지별 적용 리비전 | 복제 재시도 | operator |
| D9 | 예외 소스 | ext 계정, 접두어, 매핑, 어댑터 상태 | 소스 등록·중지, 매핑 편집 | admin |
| D10 | 경보·감사 | 경보 목록, 변경 이력(누가, 언제, 무엇을) | 경보 확인 처리 | viewer |

- 엣지의 헬스와 저널 상태는 브리지 관리 API에서 받는다. 콘솔이 값을 직접 해석하지 않는다.
- 변경 동작은 모두 감사 기록을 남긴다 (MUST).

콘솔이 하지 않는 것

| 하지 않는 것 | 이유 |
|---|---|
| 토픽 생성 | MQTT는 토픽을 만들 필요가 없다 |
| 엣지별 ACL 편집 | 인증서 값을 쓰는 패턴 규칙이라 엣지가 늘어도 고치지 않는다. 개별 규칙은 어긋남으로 표시된다 |
| 메시지 발행 | 콘솔 계정은 읽기 전용 구독만 한다. 명령은 서명 경로(C10 → C04)로만 내려간다 |
| 메트릭 값 해석 | 헬스와 저널 상태는 브리지 관리 API에서 받는다 |

### 8.2.1 브로커 운영 조작 (D5)

| 조작 | 대상 | 조건 | 결과 |
|---|---|---|---|
| retained 메시지 조회 | `spBv1.0/STATE/#`, `iiot/v1/+/+/shadow/#` | viewer 이상 | 토픽, 크기, 저장 시각, 내용(JSON) |
| retained 메시지 삭제 | 위 두 범위만. 그 밖의 토픽은 삭제할 수 없다 | admin, 사유 입력 필수 | 삭제 전 내용을 감사 기록에 보관 |
| 세션 큐 비우기 | 브리지·어댑터 세션 | admin, 사유 입력 필수, 버려질 건수를 보여주고 다시 확인 | 큐의 메시지를 버리고 해당 사이트 엣지 전체에 Rebirth 요청 |

- 세션 큐 비우기는 큐에 있던 메시지를 잃는다. 엣지는 이미 보낸 것으로 알기 때문에 다시 보내지 않는다. 큐가 잘못된 메시지로 막혀 흐름이 멈춘 경우에만 쓴다 (MUST).
- 잘못 남은 STATE를 지운 뒤에는 브리지가 현재 상태를 다시 발행하는지 확인한다.

### 8.2.2 메시지 흐름 추적 (D3)

- 목적: 특정 엣지의 메시지가 브로커와 브리지를 지나는지, 어디서 끊기는지 확인한다.
- 브리지가 엣지별로 최근 200건의 머리 정보만 메모리에 둔다. 디스크에 남기지 않는다.

| 보여주는 것 | 보여주지 않는 것 |
|---|---|
| 수신 시각, 메시지 타입, 장치 ID, seq, 크기, `is_historical` 여부, Kafka 기록 결과와 지연 | 메트릭 이름과 값, 명령 봉투의 내용 |

- 평소에는 꺼져 있다. operator가 엣지를 지정해 켜면 30분 뒤 자동으로 꺼진다.
- 동시에 추적할 수 있는 엣지는 5대까지다. 브리지 부하를 막기 위해서다.

### 8.3 간이 레지스트리 (1차 한정)

2차에서 C11이 대신할 때까지 콘솔이 맡는 기능이다.

| 기능 | 내용 |
|---|---|
| 엣지 등록 | `edge_node_id`, 링, 담당 조직 |
| 토큰 발급 | 1회용, 24시간. 화면에 한 번만 보여주고 해시만 저장 |
| 엣지 설정 편집 | 스펙 00의 8.2 스키마. 장치와 태그는 표로 편집하거나 CSV로 올림 |
| 검증 | 스키마, `device_id` 형식, 태그 중복, 화이트리스트 범위 |
| 게시 | OCI 아티팩트로 만들어 서명하고 Harbor 미러에 올림 |

- 서명 키는 사이트 전용 키를 쓰고, 공개키는 골든 이미지의 신뢰 앵커에 추가한다. C11로 옮길 때 이 키를 폐기한다 (아키텍처 O29).
- 등록 정보는 2차에서 C11로 옮길 수 있게 JSON으로 내보낼 수 있어야 한다 (MUST).

### 8.4 콘솔 API (발췌)

| 메서드 | 경로 | 내용 |
|---|---|---|
| GET | `/api/overview` | 대시보드 요약 |
| GET | `/api/edges`, `/api/edges/{edge}` | 엣지 목록·상세 |
| POST | `/api/edges` | 엣지 등록 |
| POST | `/api/edges/{edge}/tokens` | 토큰 발급 |
| PUT | `/api/edges/{edge}/config` | 엣지 설정 저장 (검증 포함) |
| POST | `/api/edges/{edge}/config/publish` | 서명·게시 |
| POST | `/api/edges/{edge}/rebirth` | Rebirth 요청 |
| GET | `/api/broker/listeners`, `/api/broker/metrics` | 브로커 상태 |
| POST | `/api/broker/apply` | 설정 재적용 |
| GET | `/api/broker/diff` | 원본(`site.yaml`)과 실제 설정의 차이 |
| POST | `/api/broker/diff/revert` | 차이를 원본으로 되돌리기 |
| PUT | `/api/broker/limits` | 한도 변경 (원본을 먼저 고친 뒤 적용) |
| GET | `/api/broker/retained` | retained 메시지 목록 (허용 범위만) |
| DELETE | `/api/broker/retained` | retained 메시지 삭제 (topic, reason) |
| POST | `/api/broker/sessions/{clientId}/purge` | 세션 큐 비우기 (reason) |
| GET | `/api/broker/license` | 버전, 라이선스 만료일, 접속 수 한도와 사용량 |
| POST | `/api/edges/{edge}/trace` | 메시지 흐름 추적 시작 (30분) |
| DELETE | `/api/edges/{edge}/trace` | 추적 중지 |
| GET | `/api/edges/{edge}/trace` | 최근 200건의 머리 정보 |
| GET | `/api/bridge/status` | 브리지 상태 |
| GET | `/api/certs` | 인증서 이력 |
| POST | `/api/preflight/run`, `/api/postflight/run` | 점검 실행 |
| GET | `/api/audit` | 감사 기록 |

## 9. 독립 설치와 시험

| 없는 것 | 대신 쓰는 것 |
|---|---|
| 엣지 | 엣지 스텁: Sparkplug 엣지 N대를 흉내. BIRTH, DATA(태그 수·주기 지정), seq 누락 주입, 접속 폭주, 버퍼 재전송 흉내 |
| Kafka | P5의 Compose 설치(단일 노드) |
| 사내 PKI | C20 개발 모드 |
| 그룹 Harbor | 로컬 저장소에 `hello` 번들을 직접 올림 |

- 엣지 스텁은 성능 시험의 부하 생성기를 겸한다: 엣지 50대 × 태그 5,000개 × 1초.

## 10. 수용 기준

| # | 시험 | 기준 |
|---|---|---|
| S4-01 | 빈 서버에 Compose 설치 후 마법사 | 사후 점검 전 단계 통과, 30분 이내 |
| S4-02 | Sparkplug TCK host profile, 라우팅·헤더 검사 | 전 항목 통과 |
| S4-03 | 엣지가 다른 엣지의 토픽에 발행 | ACL 거부, 경보 |
| S4-04 | DCMD 발행 시도 | 거부 |
| S4-05 | 브리지 액티브 강제 종료 (아키텍처 F02) | 30초 이내 전환, STATE 재발행 (Kubernetes) |
| S4-06 | Kafka 연결 차단 (F04) | 5초 이내 STATE offline, 복구 후 online, 그 사이 produce 유실 0 |
| S4-07 | seq 누락 주입 (F07) | Rebirth 요청, 60초 안 중복 요청 없음 |
| S4-08 | BIRTH 수신 | `iiot.raw`와 `iiot.device.birth` 양쪽에 기록 |
| S4-09 | 엣지 스텁 50대 × 5,000태그 × 1초 | 브로커 수신 → Kafka 적재 p95 500ms 이내, 큐 드롭 0, 1시간 유지 |
| S4-10 | 50대 동시 재접속과 5배 재전송 | 큐 길이 한도 50% 이하, 드롭 0 |
| S4-11 | 등록: 정상 토큰, 만료 토큰, ID 불일치 | 발급, 401, 403 |
| S4-12 | 갱신: 폐기된 인증서로 요청 | 거부 |
| S4-13 | 콘솔에서 엣지 등록 → 토큰 → 설정 게시 → C15 등록 | 엣지 ONLINE 표시 |
| S4-14 | ext 리스너: 접두어 밖 발행, 구독 시도 | 거부 |
| S4-15 | 예외 어댑터: 일반 MQTT 소스 1개 | `EXT-` 가상 엣지의 BIRTH·DATA가 `iiot.raw`에 도착 |
| S4-16 | 콘솔 역할 | viewer는 변경 불가, 변경 동작은 감사 기록에 남음 |
| S4-17 | 제품 대시보드에서 세션 큐 길이를 직접 변경 | 5분 이내 어긋남 경보, 화면에서 되돌리기 성공 |
| S4-18 | 원본에 없는 ACL 규칙을 직접 추가 | 어긋남으로 표시, 삭제 후 차이 0건 |
| S4-19 | 한도를 콘솔에서 변경 | `site.yaml`과 브로커가 같은 값, 감사 기록에 변경 전후 값 |
| S4-20 | retained 삭제: 허용 범위(STATE), 범위 밖 토픽 | 삭제 성공과 감사 기록, 범위 밖은 거부 |
| S4-21 | 세션 큐 비우기 | 버려질 건수 표시와 재확인, 실행 후 사이트 엣지 전체에 Rebirth |
| S4-22 | 메시지 흐름 추적 | 머리 정보만 표시(값 없음), 30분 뒤 자동 중지, 6번째 엣지는 거부 |
| S4-23 | 라이선스 만료 30일 전, 접속 수 80% | 각각 경보 |

## 11. 개발 순서

| 순서 | 내용 |
|---|---|
| 1 | 설치 패키지(Compose), EMQX 설정 생성·적용, 엣지 스텁 (S4-03, 04). 어긋남 검사(4.4)는 설정 적용과 같은 코드를 쓰므로 이때 뼈대를 함께 만든다 |
| 2 | 브리지: STATE, 라우팅, seq, birth 토픽 (S4-02, 06–08) |
| 3 | C20과 간이 레지스트리 (S4-11–13) |
| 4 | 콘솔 화면 D1–D8, 점검 마법사 (S4-01, 16) |
| 5 | 성능·버스트 시험과 한도 조정 (S4-09, 10) |
| 6 | Helm 설치와 브리지 이중화 (S4-05) |
| 7 | ext 리스너와 예외 어댑터, 화면 D9 (S4-14, 15) |
| 8 | 브로커 운영 보강: 어긋남 검사, retained·세션 큐 조작, 흐름 추적, 라이선스 표시 (S4-17–23) |

## 부록. 변경 이력

| 버전 | 일자 | 내용 |
|---|---|---|
| 1.0 | 2026-11-30 | 최초 작성 |
| 1.1 | 2026-12-01 | 브로커 관리 기능 보강: 설정 어긋남 검사(4.4), EMQX 자체 대시보드 사용 규칙(4.5), retained 메시지 조회·삭제와 세션 큐 비우기(8.2.1), 메시지 흐름 추적(8.2.2), 버전·라이선스 표시와 경보. 콘솔이 하지 않는 것을 명시. API 11개, 수용 시험 S4-17–23 추가 |
