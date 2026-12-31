# 스펙 05. 사업부 Kafka 영역과 Kafka 콘솔 v1.0

> **이력 문서 (현재 기준 아님).** 스펙 05 v1.0. 같은 폴더의 v1.1이 이것을 고쳤고, 그 v1.1도 이력이다. 내용은 현재 문서에 흡수됐고 어긋나면 현재 문서가 맞다. 현재 기준은 [아키텍처 v2.5](../specs-v2.3/iiot-platform-architecture.md)와 [구현 사양서 v2.4](../specs-v2.3/iiot-implementation-spec.md)(계약 2.0)이다.

| 항목 | 내용 |
|---|---|
| 버전 | 1.0 |
| 일자 | 2026-11-30 |
| 파트 | P5 |
| 상위 문서 | `iiot-architecture-v1.0.md`, `iiot-spec-00-interface-contract-v1.0.md` (IF-4) |
| 맞물리는 파트 | P4 DMZ (브리지), 2차의 허브 서비스 |

## 1. 목적과 범위

- 사업부 IT(L4)의 Kafka 영역을 한 묶음으로 설치하고, 화면에서 토픽·계정·사이트를 관리하고 흐름을 확인한다.
- 브리지가 없어도 생성기로 단독 설치와 시험을 할 수 있어야 한다.

| 포함 | 제외 |
|---|---|
| Kafka 클러스터 (KRaft) 설치 정의 | 허브 서비스 C09–C19 (2차) |
| 토픽 카탈로그와 ACL 정의 | Kafka Connect 싱크 (2차) |
| 스키마 레지스트리 (사업부 복제) | 그룹 복제 MirrorMaker 2 (2차) |
| Kafka 콘솔 (설치 점검, 운영 화면) | |
| 사이트 온보딩과 접속 패키지 | |
| 시험 키트 (raw 생성기, 명령 시험 발행기) | |

## 2. 구성

```mermaid
%%{init: {"theme": "neutral"}}%%
flowchart BT
  BR["사이트 브리지 (DMZ)"]
  subgraph IT["L4 사업부 Kafka 영역"]
    K["Kafka (컨트롤러 3 + 브로커 3)"]
    SR["스키마 레지스트리"]
    CON["Kafka 콘솔"]
    DB[("콘솔 DB")]
    EXP["지표 수집기"]
  end
  HUB["허브 서비스 (2차)"]
  BR -->|9093| K
  HUB --> K
  CON --> K
  CON --> SR
  CON --- DB
  EXP --> K
```

| 구성요소 | 구현 | 수량 | 포트 |
|---|---|---|---|
| Kafka | Apache Kafka (KRaft) | 컨트롤러 3 + 브로커 3 이상 | 9093 (TLS), 컨트롤러 9094 (내부) |
| 스키마 레지스트리 | Apicurio Registry | 2 | 443 |
| Kafka 콘솔 | Spring Boot 3 (API) + Vue 3 (화면) | 1 | 443 |
| 콘솔 DB | PostgreSQL | 1 | 내부 전용 |
| 지표 | JMX exporter, 랙 수집기, Prometheus | — | 내부 전용 |

## 3. 설치

### 3.1 설치 방식

| 방식 | 대상 | 구성 |
|---|---|---|
| Compose | 개발, 시험 | KRaft 3노드를 한 호스트에. 단일 노드 변형도 제공 (복제 계수 1) |
| Kubernetes (Strimzi) | 운영 | 컨트롤러 3 + 브로커 3 이상, 노드 분산 |

- 두 방식 모두 같은 `kafka-area.yaml`과 같은 토픽 카탈로그를 쓴다 (MUST).
- 설치 명령은 하나다: `./iiot-kafka install -f kafka-area.yaml` 또는 `helm install iiot-kafka … -f kafka-area.yaml`.

### 3.2 `kafka-area.yaml`

```yaml
apiVersion: iiot/v1
kind: KafkaAreaConfig
division: D01
bootstrap: kafka-d01.hhi.local:9093
cluster:
  controllers: 3
  brokers: 3
  storageGbPerBroker: 500
  defaults: { replicationFactor: 3, minInsyncReplicas: 2 }
auth:
  mode: mtls              # mtls | oauthbearer
  caFile: /etc/iiot-kafka/ca.pem
schemaRegistry:
  upstream: https://schema.hd.local   # 그룹 원본
console:
  oidcIssuer: https://sso.hd.local/realms/iiot
contractVer: "1.0"
```

### 3.3 클러스터 기준

| 항목 | 값 | 수준 |
|---|---|---|
| 복제 | RF=3, `min.insync.replicas=2` | MUST |
| 리스너 | 클라이언트 9093은 TLS만 | MUST |
| 인가 | 기본 거부. ACL에 없는 접근은 거부 | MUST |
| 토픽 자동 생성 | 끔 | MUST |
| 프로듀서 요구 | `acks=all`, idempotence | MUST |
| 디스크 | 브로커당 사용률 70%에서 경보 | SHOULD |

### 3.4 저장 용량 산정

```
토픽 용량 = 초당 바이트 × 보존 초 × 복제 계수
```

| 예시 (사이트 1곳: 엣지 50대 × 태그 5,000개 × 1초, 메트릭당 50B) | 값 |
|---|---|
| 초당 유입 | 50 × 5,000 × 50B = 12.5MB/초 |
| `iiot.raw` 7일, RF=3 | 12.5MB × 604,800 × 3 ≈ 22.7TB |
| lz4 압축과 변경분 전송을 감안한 계획값 (1/4 가정) | 약 5.7TB |

- 위는 변경분 전송을 쓰지 않는 최악 조건이다. 압축률과 변경 비율은 1차 통합 시험에서 실측해 다시 잡는다.

## 4. 토픽 카탈로그

토픽은 손으로 만들지 않는다. 카탈로그 파일이 원본이고 콘솔이 적용한다 (MUST).

```yaml
# catalog/topics.yaml
contractVer: "1.0"
shared:                                # 사업부에 1개
  - { name: iiot.device.lifecycle,       partitions: 6,  retention: 7d,   cleanup: delete }
  - { name: iiot.device.health,          partitions: 6,  retention: 7d,   cleanup: delete }
  - { name: iiot.device.state,           partitions: 6,  cleanup: compact }
  - { name: iiot.device.shadow.reported, partitions: 6,  cleanup: compact }
  - { name: iiot.cmd.result,             partitions: 6,  retention: 30d,  cleanup: delete }
  - { name: iiot.cmd.audit,              partitions: 6,  retention: 365d, cleanup: delete }
  - { name: iiot.uns.state,              partitions: 12, cleanup: compact }
  - { name: iiot.registry.change,        partitions: 3,  retention: 7d,   cleanup: delete }
perSite:                               # 사이트마다 1개, {site}를 치환
  - { name: "iiot.raw.{site}",                   partitions: 12, retention: 7d,  cleanup: delete }
  - { name: "iiot.device.birth.{site}",          partitions: 6,  cleanup: compact }
  - { name: "iiot.std.{site}",                   partitions: 12, retention: 30d, cleanup: delete }
  - { name: "iiot.unmapped.{site}",              partitions: 6,  retention: 30d, cleanup: delete }
  - { name: "iiot.dlq.{site}",                   partitions: 3,  retention: 14d, cleanup: delete }
  - { name: "iiot.cmd.request.{site}",           partitions: 3,  retention: 1d,  cleanup: delete }
  - { name: "iiot.device.shadow.desired.{site}", partitions: 3,  cleanup: compact }
```

- 키, 값, 헤더는 스펙 00의 6장을 따른다.
- 파티션 수는 초기값이다. 늘릴 수만 있고 줄일 수 없으므로, 변경은 콘솔에서 영향(키 재분배)을 보여준 뒤 승인받아 적용한다.

## 5. 계정과 ACL

```yaml
# catalog/acls.yaml
principals:
  - name: "bridge-{site}"            # 사이트마다
    write: ["iiot.raw.{site}", "iiot.device.birth.{site}", iiot.device.lifecycle,
            iiot.device.health, iiot.cmd.result, iiot.device.shadow.reported]
    read:  ["iiot.cmd.request.{site}", "iiot.device.shadow.desired.{site}"]
    group: "bridge-{site}"
  - name: c09-ingest                 # 2차
    read:  ["iiot.raw.*", "iiot.device.birth.*", iiot.registry.change]
    write: ["iiot.std.*", "iiot.unmapped.*", "iiot.dlq.*"]
  - name: c10-command                # 3차
    write: ["iiot.cmd.request.*", iiot.cmd.audit]
    read:  [iiot.cmd.result, iiot.device.state]
  - name: kafka-console
    describe: ["*"]
    read: ["iiot.*"]                 # 레코드 뷰어용. 쓰기 권한 없음
```

- `iiot.cmd.request.*` 쓰기 권한은 C10만 가진다 (MUST). 콘솔 계정에는 쓰기 권한을 주지 않는다.
- 개발 환경의 시험 발행기는 별도 계정 `dev-test`를 쓰고, 운영 카탈로그에는 이 계정이 없어야 한다 (MUST).

## 6. Kafka 콘솔

### 6.1 기술 기준

| 항목 | 선택 |
|---|---|
| API | Java 21, Spring Boot 3, Kafka AdminClient, Springdoc OpenAPI |
| 화면 | Vue 3 |
| 인증 | Keycloak OIDC. 역할 `viewer`, `operator`, `admin` |
| 저장 | PostgreSQL (사이트, 적용 이력, 감사 기록) |
| 디코딩 | 공통 계약 라이브러리로 Sparkplug와 StdRecord를 읽기 쉽게 표시 |

### 6.2 화면

| # | 화면 | 볼 수 있는 것 | 할 수 있는 것 | 최소 역할 |
|---|---|---|---|---|
| K1 | 설치 점검 | 클러스터 연결, 브로커 수, 설정 기준 충족 여부, 카탈로그 적용 상태 | 초기 설정 마법사, 카탈로그 최초 적용 | admin |
| K2 | 대시보드 | 브로커 상태, 복제 부족 파티션, 디스크, 초당 유입, 랙 상위 5개, 경보 | — | viewer |
| K3 | 토픽 카탈로그 | 카탈로그와 실제의 차이(없음, 설정 다름, 카탈로그 밖 토픽) | 차이 적용, 파티션 증가 요청 | admin |
| K4 | 사이트 온보딩 | 사이트 목록, 사이트별 토픽·계정 상태, 마지막 수신 시각 | 사이트 추가, 접속 패키지 내보내기, 사이트 중지 | operator |
| K5 | 계정·ACL | 주체별 권한, 카탈로그와의 차이 | 차이 적용, 인증서 교체 안내 | admin |
| K6 | 컨슈머 그룹 | 그룹별 랙(건수와 초), 멤버, 추세 | — | viewer |
| K7 | 레코드 뷰어 | 토픽·파티션·오프셋·시간 범위·키로 조회. raw는 Sparkplug를 풀어서 표시 | 조회 결과 내보내기 | operator |
| K8 | DLQ·미매핑 | 사유별·엣지별 건수, 추세, 표본 레코드 | 내보내기 (재처리는 2차) | operator |
| K9 | 스키마 | 계약 버전별 스키마, 그룹 원본과의 동기화 상태 | 동기화 재시도 | viewer |
| K10 | 경보·감사 | 경보 목록, 변경 이력 | 경보 확인 처리 | viewer |

레코드 뷰어의 raw 표시

- 같은 key의 최신 BIRTH를 `iiot.device.birth.{site}`에서 찾아 alias를 이름으로 바꿔 보여준다.
- 헤더(`msgType`, `seq`, `brokerRecvTs`)와 수집 지연(`brokerRecvTs` − 메트릭 timestamp)을 함께 보여준다.
- 한 번에 최대 500건, 조회 시간 범위는 최대 1시간이다. 운영 부하를 막기 위해서다.

### 6.3 사이트 온보딩 절차

1. 사이트 코드를 넣는다 (형식 검사: `{법인}-{사업부코드}-{위치코드}`).
2. 콘솔이 사이트별 토픽 7개와 `bridge-{site}` 계정·ACL을 만든다.
3. 브리지 인증서를 발급받는 방법을 안내하고(사내 PKI), 접속 패키지(스펙 00의 6.5)를 내보낸다.
4. 사이트 콘솔이 패키지를 가져가 브리지를 연결한다.
5. 첫 레코드가 `iiot.raw.{site}`에 도착하면 사이트 상태가 "수신 중"으로 바뀐다.

- 사이트 중지는 계정의 권한을 거두는 것이고, 토픽은 보존 기간이 지날 때까지 남긴다.

### 6.4 경보 규칙

| 항목 | 조건 |
|---|---|
| 복제 부족 파티션 | 1개 이상 5분 지속 |
| 브로커 중단 | 1대 이상 |
| 디스크 사용률 | 70% 초과 |
| 컨슈머 랙 | 60초 초과 |
| 사이트 무수신 | `iiot.device.health`에 5분간 그 사이트 레코드 없음 |
| DLQ 비율, 미매핑 비율 | 5분 창에서 1% 초과 (2차부터 의미 있음) |
| 카탈로그 차이 | 1건 이상 |

### 6.5 콘솔 API (발췌)

| 메서드 | 경로 | 내용 |
|---|---|---|
| GET | `/api/overview` | 대시보드 요약 |
| GET | `/api/catalog/diff` | 카탈로그와 실제의 차이 |
| POST | `/api/catalog/apply` | 차이 적용 |
| GET | `/api/sites`, `/api/sites/{site}` | 사이트 목록·상태 |
| POST | `/api/sites` | 사이트 추가 |
| GET | `/api/sites/{site}/package` | 접속 패키지 |
| GET | `/api/groups`, `/api/groups/{id}/lag` | 컨슈머 그룹과 랙 |
| GET | `/api/records` | 레코드 조회 (topic, partition, from, to, key, limit) |
| GET | `/api/dlq/summary`, `/api/unmapped/summary` | 사유별 집계 |
| GET | `/api/audit` | 감사 기록 |

## 7. 독립 설치와 시험

| 도구 | 내용 |
|---|---|
| raw 생성기 | 브리지를 흉내 내 `iiot.raw`, birth, lifecycle, health에 스펙 00 형식의 레코드를 씀. 사이트 수, 엣지 수, 태그 수, 주기 지정 |
| 명령 시험 발행기 | 개발 키로 서명한 명령을 `iiot.cmd.request.{site}`에 씀. `dev-test` 계정, 개발 환경 전용 |
| 카탈로그 검사기 | 실제 클러스터와 카탈로그의 차이를 명령줄로 출력. CI에서 사용 |

## 8. 수용 기준

| # | 시험 | 기준 |
|---|---|---|
| S5-01 | 빈 서버에 Compose 설치 후 마법사 | 카탈로그 적용 완료, 차이 0건, 20분 이내 |
| S5-02 | 사이트 온보딩 | 토픽 7개와 계정·ACL 생성, 접속 패키지 내보내기 |
| S5-03 | 접속 패키지로 P4 브리지 연결 | 첫 레코드 도착, 사이트 상태 "수신 중" |
| S5-04 | `bridge-A` 계정으로 사이트 B 토픽에 쓰기 | 거부 |
| S5-05 | 카탈로그에 없는 토픽을 손으로 생성 | K3에 차이로 표시, 경보 |
| S5-06 | 브로커 1대 중단 (아키텍처 F03) | 발행·소비 지속, 복제 부족 경보 |
| S5-07 | raw 생성기: 사이트 1곳 최악 부하 (12.5MB/초) | 유실 0, 프로듀서 지연 p95 100ms 이내, 1시간 유지 |
| S5-08 | 레코드 뷰어: raw 조회 | alias가 이름으로 표시, 수집 지연 표시 |
| S5-09 | 레코드 뷰어: 범위 초과 조회 | 거부 (500건, 1시간 한도) |
| S5-10 | compact 토픽 (birth) | 같은 key의 최신 1건 유지 |
| S5-11 | 콘솔 역할 | viewer는 변경 불가, 변경 동작은 감사 기록에 남음 |
| S5-12 | 운영 카탈로그 검사 | `dev-test` 계정 없음, `iiot.cmd.request.*` 쓰기는 C10만 |

## 9. 개발 순서

| 순서 | 내용 |
|---|---|
| 1 | Compose 설치, 클러스터 기준 설정, 카탈로그 파일과 검사기 (S5-05, 10) |
| 2 | 콘솔: 설치 점검, 카탈로그 적용, 계정·ACL (S5-01, 04, 12) |
| 3 | 사이트 온보딩과 접속 패키지 (S5-02, 03) |
| 4 | 대시보드, 컨슈머 그룹, 경보 (S5-06) |
| 5 | 레코드 뷰어와 raw 디코딩, raw 생성기 (S5-07–09) |
| 6 | Strimzi 설치, 스키마 화면, DLQ·미매핑 화면 |

## 부록. 변경 이력

| 버전 | 일자 | 내용 |
|---|---|---|
| 1.0 | 2026-11-30 | 최초 작성. v0.2-C의 토픽 11개에 birth, unmapped, uns.state, registry.change를 더함 |
