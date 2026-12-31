# 스펙 05. 사업부 Kafka 영역과 Kafka 콘솔 v1.1

> **이력 문서 (현재 기준 아님).** 스펙 05 v1.1 (1차 개발 기준). 내용은 현재 문서에 흡수됐고 어긋나면 현재 문서가 맞다. 현재 기준은 [아키텍처 v2.5](../specs-v2.3/iiot-platform-architecture.md)와 [구현 사양서 v2.4](../specs-v2.3/iiot-implementation-spec.md)(계약 2.0)이다.

| 항목 | 내용 |
|---|---|
| 버전 | 1.1 |
| 일자 | 2026-12-01 |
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
  - name: kafka-console-maint        # 운영 조작 전용 (6.6절)
    write:  ["iiot.device.birth.*"]            # 폐기 엣지의 키 정리(빈 값 기록)만
    delete: ["iiot.dlq.*", "iiot.unmapped.*"]  # 레코드 삭제는 이 두 종류만
```

- `iiot.cmd.request.*` 쓰기 권한은 C10만 가진다 (MUST). 콘솔 계정에는 쓰기 권한을 주지 않는다.
- 개발 환경의 시험 발행기는 별도 계정 `dev-test`를 쓰고, 운영 카탈로그에는 이 계정이 없어야 한다 (MUST).
- 콘솔은 평소 `kafka-console`(읽기 전용)로 동작한다. `kafka-console-maint`는 6.6절의 조작을 실행하는 순간에만 쓴다 (MUST).

### 5.1 설정의 원본과 어긋남 검사

- 원본은 세 가지다: 클러스터 기준은 `kafka-area.yaml`, 토픽은 `catalog/topics.yaml`, 계정과 권한은 `catalog/acls.yaml`.
- 콘솔은 5분마다 실제 상태를 읽어 원본과 비교한다.

| 대상 | 어긋남의 예 | 처리 |
|---|---|---|
| 클러스터 기준 | 토픽 자동 생성이 켜짐, `min.insync.replicas`가 1 | 경보. 화면에서 원본으로 되돌리기 |
| 토픽 설정 | 보존 기간이나 정리 방식이 다름 | 경보. 화면에서 되돌리기 |
| 카탈로그 밖 토픽 | 누군가 손으로 만든 토픽 | 경보. 자동으로 지우지 않는다. 카탈로그에 넣거나 승인 후 삭제 |
| 없는 토픽 | 적용이 빠짐 | 경보. 화면에서 생성 |
| 계정·권한 | 원본에 없는 ACL, 넓어진 권한 | 경보. 화면에서 회수 |
| 파티션 수 | 원본보다 많음 | 줄일 수 없으므로 원본을 실제에 맞춰 고치고 사유를 남김 |

- 변경은 원본 파일을 먼저 고치고 그다음 클러스터에 적용한다. 순서를 뒤집지 않는다 (MUST).
- 변경 이력은 변경 전후 값과 함께 감사 기록에 남긴다 (MUST).

### 5.2 Kafka 제공 도구와의 관계

| 항목 | 규칙 | 수준 |
|---|---|---|
| 용도 | `kafka-topics`, `kafka-acls`, `kafka-configs` 같은 명령줄 도구와 타사 관리 화면은 장애 분석용으로만 쓴다 | MUST |
| 설정 변경 | 토픽, 권한, 클러스터 설정의 변경은 Kafka 콘솔(카탈로그)로만 한다 | MUST |
| 긴급 변경 | 장애 대응으로 직접 바꿨다면 24시간 안에 원본에 반영하거나 되돌린다. 그동안은 어긋남 경보가 유지된다 | MUST |
| 관리자 계정 | 클러스터 관리자(슈퍼유저) 인증서는 비상용으로만 보관한다. 꺼내 쓰면 사용자, 시각, 사유를 기록하고 사용이 감지되면 경보한다 | MUST |
| 메시지 발행 | 운영 환경에서 명령줄 프로듀서로 `iiot.*` 토픽에 쓰지 않는다. 시험 데이터는 개발 환경의 생성기로만 만든다 | MUST |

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
| K1 | 설치 점검 | 클러스터 연결, 브로커 수, 설정 기준 충족 여부, 카탈로그 적용 상태, Kafka·스키마 레지스트리 버전, 인증서 만료일 | 초기 설정 마법사, 카탈로그 최초 적용, 클러스터 기준 되돌리기 | admin |
| K2 | 대시보드 | 브로커 상태, 복제 부족 파티션, 디스크, 초당 유입, 랙 상위 5개, 경보 | — | viewer |
| K3 | 토픽 카탈로그 | 카탈로그와 실제의 차이(없음, 설정 다름, 카탈로그 밖 토픽), 토픽별 크기와 7일 추세 | 차이 적용, 파티션 증가 요청, 카탈로그 밖 토픽 삭제(승인 후) | admin |
| K4 | 사이트 온보딩 | 사이트 목록, 사이트별 토픽·계정 상태, 마지막 수신 시각, 브리지 인증서 만료일 | 사이트 추가, 접속 패키지 내보내기, 사이트 중지, 사이트 폐기(admin) | operator |
| K5 | 계정·ACL | 주체별 권한, 카탈로그와의 차이 | 차이 적용, 인증서 교체 안내 | admin |
| K6 | 컨슈머 그룹 | 그룹별 랙(건수와 초), 멤버, 추세 | 오프셋 재설정(admin, 6.6절) | viewer |
| K7 | 레코드 뷰어 | 토픽·파티션·오프셋·시간 범위·키로 조회. raw는 Sparkplug를 풀어서 표시. 키 흐름 추적(6.7절) | 조회 결과 내보내기 | operator |
| K8 | DLQ·미매핑 | 사유별·엣지별 건수, 추세, 표본 레코드 | 내보내기 (재처리는 2차), 레코드 삭제(admin, 6.6절) | operator |
| K9 | 스키마 | 계약 버전별 스키마, 그룹 원본과의 동기화 상태 | 동기화 재시도 | viewer |
| K10 | 경보·감사 | 경보 목록, 변경 이력 | 경보 확인 처리 | viewer |

콘솔이 하지 않는 것

| 하지 않는 것 | 이유 |
|---|---|
| 메시지 발행 | 콘솔의 평소 계정은 읽기 전용이다. 운영 데이터는 브리지와 허브 서비스만 쓴다 |
| 엣지·장치별 토픽 생성 | 토픽은 사이트 단위다. 엣지와 장치는 레코드의 key로 구분한다 |
| 파티션 줄이기 | Kafka가 지원하지 않는다 |
| 카탈로그 밖 토픽 자동 삭제 | 데이터가 사라지므로 사람이 승인한 뒤에만 지운다 |
| 브로커 증설, 파티션 재배치 | 설치 패키지와 운영 도구(Strimzi 등)로 한다. 콘솔은 상태만 보여준다 |
| 레코드 내용 수정 | 기록은 고치지 않는다. 잘못된 데이터는 원인을 고친 뒤 다시 처리한다 |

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

사이트 폐기 (admin)

1. 사이트를 중지하고 `iiot.raw.{site}`의 유입이 0인 것을 확인한다.
2. 가장 긴 보존 기간(30일)이 지날 때까지 기다린다. 그 전에 지우려면 사유를 남기고 승인받는다.
3. 사이트별 토픽 7개를 지우고 `bridge-{site}` 계정과 ACL을 지운다. 카탈로그의 사이트 목록에서도 뺀다.
4. 브리지 인증서의 폐기를 사내 PKI에 요청한다.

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
| 클러스터 기준 어긋남 | 1건 이상 |
| 인증서 만료 (브로커 리스너, 브리지) | 30일 전부터 |
| 관리자 계정 사용 | 1회 이상 |
| 토픽 크기 급증 | 7일 평균의 2배 초과 |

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
| GET | `/api/cluster/diff` | 클러스터 기준과 실제의 차이 |
| POST | `/api/cluster/diff/revert` | 차이를 원본으로 되돌리기 |
| GET | `/api/cluster/info` | Kafka·스키마 레지스트리 버전, 인증서 만료일 |
| GET | `/api/topics/usage` | 토픽별 크기와 추세 |
| DELETE | `/api/topics/{name}` | 카탈로그 밖 토픽 삭제 (reason, 승인자) |
| DELETE | `/api/sites/{site}` | 사이트 폐기 (reason) |
| POST | `/api/groups/{id}/offsets/preview` | 오프셋 재설정 미리 보기 (영향 건수) |
| POST | `/api/groups/{id}/offsets/reset` | 오프셋 재설정 (reason) |
| POST | `/api/dlq/purge`, `/api/unmapped/purge` | 레코드 삭제 (site, before, reason) |
| POST | `/api/edges/{site}/{edge}/retire` | 폐기 엣지의 birth 키 정리 (reason) |
| GET | `/api/trace` | 키 흐름 추적 (site, key) |

### 6.6 운영 조작

모두 admin 전용이고 사유 입력이 필수다. 실행 전에 영향 범위를 보여주고 다시 확인받는다. 실행 내용은 감사 기록에 남긴다 (MUST).

| 조작 | 대상 | 조건 | 결과 |
|---|---|---|---|
| 오프셋 재설정 | 허브 서비스의 컨슈머 그룹 | 그룹의 멤버가 0명(서비스 정지)일 때만. `bridge-*` 그룹은 대상이 아니다 | 지정 시각 또는 오프셋으로 이동. 다시 읽게 될 건수 또는 건너뛸 건수를 미리 보여줌 |
| 레코드 삭제 | `iiot.dlq.*`, `iiot.unmapped.*` | 지정 시각 이전만. 그 밖의 토픽은 삭제할 수 없다 | 삭제 전 사유별 건수를 감사 기록에 보관 |
| 폐기 엣지의 키 정리 | `iiot.device.birth.{site}` | 그 엣지의 lifecycle에 7일 이상 사건이 없을 때 | 해당 엣지 키에 빈 값을 기록해 compact로 지워지게 함 |
| 카탈로그 밖 토픽 삭제 | 카탈로그에 없는 토픽 | 승인자 지정 | 토픽 삭제 |

- 오프셋을 뒤로 돌리면 같은 레코드가 다시 처리된다. 적재가 upsert여서 중복은 남지 않지만, 처리량이 일시적으로 늘어난다.
- 오프셋을 앞으로 건너뛰면 그 사이 레코드는 처리되지 않는다. 화면에 "건너뛰는 건수"를 유실로 표시한다 (MUST).
- `bridge-*` 그룹의 오프셋을 건드리면 명령이 다시 내려가거나 빠진다. 그래서 대상에서 뺐다.

### 6.7 키 흐름 추적

- 목적: 특정 엣지나 장치의 데이터가 Kafka의 어디까지 왔는지 확인한다. 사이트 콘솔의 메시지 흐름 추적(스펙 04의 8.2.2)과 이어서 본다.
- 입력: 사이트와 key(`엣지` 또는 `엣지/장치`). 조회는 읽기 권한만 쓴다.

| 보여주는 것 | 출처 |
|---|---|
| key가 들어가는 파티션 번호 | key 해시 |
| 최근 200건의 머리 정보: 오프셋, 기록 시각, `msgType`, `seq`, 크기, `brokerRecvTs`, 수집 지연 | `iiot.raw.{site}` (최근 1시간) |
| 최신 BIRTH의 유무와 기록 시각 | `iiot.device.birth.{site}` |
| 마지막 접속·끊김 사건, 마지막 헬스 시각 | `iiot.device.lifecycle`, `iiot.device.health` |
| 그 파티션에서 각 컨슈머 그룹이 읽은 위치와 랙 | 컨슈머 그룹 오프셋 |
| 표준·미매핑·DLQ 쪽 도착 여부 | `iiot.std`, `iiot.unmapped`, `iiot.dlq` (2차부터) |

- 메트릭 이름과 값은 보여주지 않는다. 값이 필요하면 레코드 뷰어(K7)를 쓴다.
- seq가 건너뛴 곳은 표시해 준다. 브리지 이전 구간의 유실을 찾는 단서다.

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
| S5-13 | 명령줄 도구로 토픽 보존 기간을 직접 변경 | 5분 이내 어긋남 경보, 화면에서 되돌리기 성공 |
| S5-14 | 토픽 자동 생성을 켬 | 클러스터 기준 어긋남 경보, 되돌리기 성공 |
| S5-15 | 원본에 없는 ACL을 직접 추가 | 어긋남으로 표시, 회수 후 차이 0건 |
| S5-16 | 오프셋 재설정: 멤버가 있는 그룹, `bridge-*` 그룹 | 둘 다 거부 |
| S5-17 | 오프셋 재설정: 정지한 그룹을 1시간 전으로 | 다시 읽을 건수 표시, 실행 후 그 위치에서 재개 |
| S5-18 | 레코드 삭제: DLQ, raw | DLQ는 성공과 감사 기록, raw는 거부 |
| S5-19 | 폐기 엣지 키 정리 | compact 뒤 그 엣지의 BIRTH가 남지 않음 |
| S5-20 | 키 흐름 추적 | 파티션, 최근 머리 정보, 그룹별 위치 표시. 값은 표시하지 않음 |
| S5-21 | 사이트 폐기 | 토픽 7개와 계정·ACL 삭제, 카탈로그 차이 0건 |
| S5-22 | 인증서 만료 30일 전, 관리자 계정 사용 | 각각 경보 |

## 9. 개발 순서

| 순서 | 내용 |
|---|---|
| 1 | Compose 설치, 클러스터 기준 설정, 카탈로그 파일과 검사기 (S5-05, 10) |
| 2 | 콘솔: 설치 점검, 카탈로그 적용, 계정·ACL (S5-01, 04, 12) |
| 3 | 사이트 온보딩과 접속 패키지 (S5-02, 03) |
| 4 | 대시보드, 컨슈머 그룹, 경보 (S5-06) |
| 5 | 레코드 뷰어와 raw 디코딩, raw 생성기 (S5-07–09) |
| 6 | Strimzi 설치, 스키마 화면, DLQ·미매핑 화면 |
| 7 | 운영 보강: 클러스터 기준 어긋남 검사, 운영 조작 4종, 키 흐름 추적, 사이트 폐기 (S5-13–22) |

## 부록. 변경 이력

| 버전 | 일자 | 내용 |
|---|---|---|
| 1.0 | 2026-11-30 | 최초 작성. v0.2-C의 토픽 11개에 birth, unmapped, uns.state, registry.change를 더함 |
| 1.1 | 2026-12-01 | 운영 기능 보강: 설정의 원본과 어긋남 검사(5.1), Kafka 제공 도구 사용 규칙(5.2), 운영 조작 4종(6.6), 키 흐름 추적(6.7), 사이트 폐기 절차, 버전·인증서 만료 표시와 경보. 콘솔이 하지 않는 것을 명시. 유지보수 계정 `kafka-console-maint`, API 11개, 수용 시험 S5-13–22 추가 |
