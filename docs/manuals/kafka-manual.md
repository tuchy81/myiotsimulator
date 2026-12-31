# 사업부 IT · Kafka 영역 운영 매뉴얼 (L4)

이 매뉴얼은 사업부 IT 계층(L4)의 Kafka 영역을 운영하는 사람을 위한 것이다. Kafka 클러스터, 토픽·ACL 카탈로그, Kafka 콘솔(K1–K10), 시험 키트, `iiot-kafka` 설치 도구, 허브 서비스(C09·C11·C12·C13·C14)와 허브 stub(UNS·AAS)을 다룬다.

- 읽는 사람: Kafka·플랫폼 운영 담당(operator), 관리자(admin), 상태만 보는 담당(viewer)
- 근거: `l4-it/spec05-kafka-area/README.md`(스펙 05 v1.1 + v2.2 변경), `l4-it/hub-services/README.md`(B09), `l4-it/hub-stubs/README.md`, 아키텍처 v2.5(`docs/specs-v2.3/iiot-platform-architecture.md`) §8·§9, 각 모듈의 코드
- 화면과 명령 출력은 2026-12-31에 통합 스택을 올린 상태에서 찍었다. 사이트 `HHI-D01-P03`, 엣지 `WELD-EDGE-013`(살아 있음), `WELD-EDGE-012`(꺼짐). 사이트 온보딩·폐기는 시험 사이트 `HHI-D01-P99`로 했고, 찍은 뒤 폐기했다.
- 캡처를 다시 찍는 법은 부록 D에 있다.

> 역할(viewer·operator·admin)에 따라 다른 점은 각 절의 "역할별로 할 수 있는 것" 표에 적었다. 예전의 역할별 매뉴얼(v1.1 화면 기준)은 이 문서로 합치고 지웠다.
>
> 2026-12-31 점검 뒤 바뀐 것: K8 미매핑의 메트릭 이름 표시(3.8), C09의 DLQ 건수·늦은 BIRTH 재처리(8장), C12 상태 복귀(8장), `iiot-kafka` 사용법의 `jid-check`(9장). 화면은 그 전에 찍은 것이다.

---

## 1. Kafka 영역 한눈에 보기

### 1.1 구성 요소

| 구성 | 무엇 | 어디 (개발 환경) |
|---|---|---|
| Kafka 클러스터 | `apache/kafka:3.9.0` KRaft. 단일 노드(기본) 또는 겸용 노드 3개. TLS + mTLS, 기본 거부, 토픽 자동 생성 끔 | `kafka-d01.hhi.local:9093` |
| 토픽 카탈로그 | 공용 8개 + 사이트별 8개. `catalog/topics.yaml`이 원본 | `l4-it/spec05-kafka-area/catalog/` |
| 계정·ACL 카탈로그 | 인증서 CN = Kafka 주체. `catalog/acls.yaml`이 원본, 개발 덧씌움 `acls.dev.yaml` | 같은 곳 |
| 사이트 목록 | 온보딩한 사이트. 콘솔이 만들고 고친다 (git 제외) | `catalog/sites.yaml` |
| Kafka 콘솔 | 설치 점검, 카탈로그 적용, 사이트 온보딩, 레코드 조회, 경보 (K1–K10) | http://localhost:3002 |
| 시험 키트 | `raw-gen`, `cmd-pub`, `catalog-check`, `jid-check` | `iiot-kafka testkit …` |
| 설치 도구 | `iiot-kafka install/onboard/check/testkit/status/down` | `l4-it/spec05-kafka-area/install/iiot-kafka` |
| 허브 서비스 | C13 자산·태그 레지스트리, C09 수집, C11 장치 레지스트리·섀도, C12 장치 상태, C14 시계열 싱크 (REST만, 화면 없음) | 호스트 포트 3004–3008 |
| 허브 stub | C16(UNS)·C18(AAS) 자리. hub-services 모드에서는 C09·C14를 끈다 | http://localhost:3003 |

### 1.2 데이터가 지나가는 길

```
설비 ─ 엣지(업링크 저널, jid) ─MQTT─ 사이트 브로커 ─ 브리지 bridge-{site} ─mTLS─▶ Kafka
                                                                              │
  iiot.raw.{site} (Sparkplug, 헤더 9종 + jid·tier) ──▶ C09 수집 ──▶ iiot.std.{site} (Protobuf StdRecord)
  iiot.device.birth.{site} (compact, alias 표)    ──▶ C09           ├─▶ C14 → c14.std_value (PostgreSQL)
                                                     │              └─▶ hub-stub UNS·AAS (3003)
                                                     ├─▶ iiot.unmapped.{site}  (바인딩 없음, 30일)
                                                     └─▶ iiot.dlq.{site}       (계약 위반, 14일)
  C13 레지스트리 ─ iiot.registry.change ─▶ C09 (바인딩 다시 읽기 → 그 원천의 미매핑만 재처리)
  iiot.device.lifecycle / health ─▶ C12 ─▶ iiot.device.state (compact)
  C11 ─▶ iiot.device.shadow.desired.{site} ─▶ 브리지 ─▶ 엣지
  엣지 ─▶ 브리지 ─▶ iiot.device.shadow.reported ─▶ C11
  (명령) C10 또는 시험 발행기 ─▶ iiot.cmd.request.{site} ─▶ 브리지 ─▶ 엣지 ─▶ iiot.cmd.result
```

구간별로 멈췄을 때 어디에 남는지 (아키텍처 §9.1):

| 멈춘 곳 | 보관하는 곳 | 한도 | 복구 |
|---|---|---|---|
| F1 단절, 브로커·브리지·Kafka 장애 | 엣지 업링크 저널 | 72시간 | 되감기 + REPLAY (`tier=backfill`) |
| C09 중단 | `iiot.raw.{site}` | 7일 | 오프셋에서 재개 |
| 바인딩 없음 | `iiot.unmapped.{site}` | 30일 | 바인딩 등록 이벤트로 자동 재처리 |
| C14·UNS·AAS 중단 | `iiot.std.{site}` | 30일 | 오프셋에서 재개 |

### 1.3 운영 원칙

- **원본이 먼저다.** 클러스터 기준은 `install/kafka-area.yaml`, 토픽은 `catalog/topics.yaml` + `catalog/sites.yaml`, 권한은 `catalog/acls.yaml`이다. 콘솔은 원본 파일을 먼저 고치고(`CATALOG_SOURCE_EDIT` 감사 기록) 그다음 클러스터에 적용한다. 원본을 못 고치면(`SOURCE_READONLY`, 409) 클러스터도 건드리지 않는다.
- **명령줄 도구(`kafka-topics`, `kafka-acls`, `kafka-configs`)로 설정을 바꾸지 않는다.** 장애 분석용으로만 쓰고, 조회는 읽기 전용 인증서 `kafka-console`로 한다. 직접 바꾼 것은 5분(어긋남 검사 주기) 안에 경보로 드러나고, 24시간 안에 원본에 반영하거나 되돌려야 한다.
- **운영 환경에서 명령줄 프로듀서로 `iiot.*`에 쓰지 않는다.** 시험 데이터는 개발 환경의 시험 키트로만 만든다. 운영 카탈로그에는 사람이 쓰는 쓰기 계정이 없다.
- **관리자(슈퍼유저) 인증서 `iiot-kafka-admin`은 비상용이다.** 콘솔은 카탈로그 적용, 온보딩, 오프셋 재설정처럼 꼭 필요한 동작을 하는 동안만 열고 `ADMIN_CREDENTIAL_USE`로 기록한다. 콘솔 밖에서 쓰이면 `ADMIN_ACCOUNT_USE` 경보(CRIT)가 24시간 유지된다.
- **콘솔이 하지 않는 것**: 메시지 발행(쓰기 경로는 폐기 엣지 키 정리의 빈 값 기록 하나뿐), 엣지·장치별 토픽 생성, 파티션 줄이기, 카탈로그 밖 토픽 자동 삭제, 브로커 증설·재배치, 레코드 내용 수정.

---

## 2. 로그인과 역할

![로그인](img/kafka/login.png)

- 주소 http://localhost:3002. 개발 계정은 `viewer/viewer`, `operator/operator`, `admin/admin`이다 (Keycloak 대신 설정 파일 사용자). 왼쪽 위에 사업부(`D01`)와 계약 버전(`2.0`), 왼쪽 아래에 부트스트랩 주소와 로그인한 역할이 나온다.
- 권한 없는 화면은 메뉴에 나오지 않는다. 주소를 직접 넣으면 대시보드로 돌아가고 "'…' 화면을 볼 권한이 없습니다"가 뜬다.

![viewer가 K7 주소를 직접 넣은 경우](img/kafka/viewer-denied.png)

### 2.1 역할별로 할 수 있는 것

상위 역할은 하위 역할이 하는 일을 모두 한다. 규칙은 `console/api/.../auth/RoleRules.java` 한 곳에 있고, 권한 밖의 변경 시도는 `DENIED`로 감사 기록에 남는다.

| 화면 | viewer | operator | admin |
|---|---|---|---|
| K1 설치 점검 | — | — | 점검, 카탈로그 적용, 클러스터 기준 되돌리기, 관리자 계정 사용 확인 |
| K2 대시보드 | 보기 | 보기 | 보기 |
| K3 토픽 카탈로그 | — | — | 차이 적용, 파티션 증가, 원본을 실제에 맞추기, 카탈로그 밖 토픽 승인 후 삭제 |
| K4 사이트 온보딩 | — | 사이트 추가, 접속 패키지, 중지·재개, 브리지 인증서 등록, 후속 조치 완료 | + 사이트 폐기 |
| K5 계정·ACL | — | — | 차이 적용, 카탈로그 밖 ACL 회수 |
| K6 컨슈머 그룹 | 랙·멤버·추세 | 같음 | + 오프셋 재설정 (미리 보기 → 실행) |
| K7 레코드 뷰어 | — | 조회, JSON·CSV 내보내기, 키 흐름 추적 | 같음 |
| K8 DLQ·미매핑 | — | 집계, 표본, 내보내기 | + 레코드 삭제, 폐기 엣지의 키 정리 |
| K9 스키마 | 보기 | + 동기화 재시도 | 같음 |
| K10 경보·감사 | 보기 | + 확인 처리, 지금 평가 | 같음 |

viewer의 메뉴는 K2·K6·K9·K10이다.

![viewer로 로그인한 화면 (메뉴 4개)](img/kafka/viewer-K2-dashboard.png)

operator는 여기에 K4·K7·K8이 더해진다. operator가 K1 주소를 넣은 경우:

![operator가 K1에 들어가려 한 경우](img/kafka/operator-denied.png)

- viewer는 레코드 내용(K7)을 볼 수 없다. 값이 필요하면 operator에게 요청한다.
- 스펙 표는 K10 "경보 확인 처리"를 viewer 화면에 두었지만, "viewer는 변경 불가"(S5-11)와 맞추려고 operator 이상으로 했다.

---

## 3. 콘솔 화면 K1–K10

### 3.1 K1 설치 점검 (admin)

설치 직후의 마법사이자, 클러스터가 기준대로인지 보는 화면이다.

![K1 설치 점검](img/kafka/admin-K1-install.png)

| 구역 | 내용 | 할 일 |
|---|---|---|
| 단계 표시 | 연결 점검 → 클러스터 기준 → 카탈로그 적용 → 완료 | 모두 초록이고 "설치 완료 — 카탈로그와 클러스터가 같습니다"면 끝 |
| 설치 설정 | `kafka-area.yaml`: 사업부, 부트스트랩, 컨트롤러/브로커, RF/min.insync, 인증, 계약 버전, 카탈로그 위치, 개발 덧씌움 | 운영에서는 덧씌움이 "없음"이어야 한다 |
| 버전과 인증서 만료일 | Kafka 3.9(`3.9-IV0`, metadata.version 21), 브로커 리스너·콘솔 계정 3개·CA·브리지 인증서 만료일 | 30일 전부터 `CERT_EXPIRY` 경보 |
| 클러스터 기준 어긋남 | `auto.create.topics.enable`, `min.insync.replicas`, `default.replication.factor`, `authorizer.class.name`, `ssl.client.auth`의 기준과 브로커별 실제 값·출처 | `원본으로 되돌리기`는 동적 설정만 지운다. `STATIC_BROKER_CONFIG`가 다르면 다시 설치해야 한다 |
| 관리자 계정 사용 | 위 표: 콘솔 밖에서 관리자 인증서로 온 요청(분·주소·요청 종류·횟수). 아래 표: 콘솔이 관리자 인증서를 연 기록(사용자·동작·사유) | 콘솔 밖 사용이 있으면 누가·왜 썼는지 확인해 기록한다 |
| 연결·클러스터·클러스터 기준·카탈로그 | MUST/SHOULD 점검 항목. 기본 거부는 `kafka-console`로 토픽 생성을 시도해 `TopicAuthorizationException`이 나는지로 본다 | "권고" 항목(개발 덧씌움 사용)은 개발 환경에서는 정상 |

- `카탈로그 적용`은 토픽과 계정·ACL을 처음 만든다. 이미 있는 것은 두고, 파티션은 늘리지 않는다. 적용이 끝나면 버튼이 꺼진다. 같은 일을 `iiot-kafka install … --apply` 또는 `iiot-kafka apply`가 한다.
- 찍은 시점에 "콘솔 밖 사용 400건"이 있다. 통합 스크립트가 관리자 인증서로 직접 붙었던 흔적(192.168.176.4, CreateTopics·CreateAcls)이고, 그래서 K10에 `ADMIN_ACCOUNT_USE` 경보가 떠 있다. 읽기만 하는 스크립트는 `kafka-console` 인증서를 쓰게 고쳐야 경보가 나지 않는다.

### 3.2 K2 대시보드 (viewer 이상)

![K2 대시보드](img/kafka/admin-K2-dashboard.png)

| 카드·표 | 정상 | 이상일 때의 뜻 |
|---|---|---|
| 브로커 | 1 / 1, 중단 0대 | 브로커가 내려갔다 (`BROKER_DOWN`) |
| 복제 부족 파티션 | 0 (오프라인 0) | 브로커가 따라오지 못한다. 5분 지속이면 경보 |
| 초당 유입 (`iiot.raw.*`) | 사이트 규모에 맞게 일정 | 0이면 브리지가 멈췄거나 사이트가 끊겼다. 바이트는 로그 디렉터리 증가분(압축 뒤) |
| 카탈로그 차이 | 토픽 0 · ACL 0 · 클러스터 기준 0 | 누군가 직접 바꿨다 → K3·K5·K1 |
| 경보 | 발생 중인 수 | K10 |
| 사이트 | 수신 중 / 대기 / 무수신 / 중지 | 무수신이면 사이트 콘솔에서 브리지를 본다 |
| 브로커와 디스크 | 디스크 70% 미만 | 보존 기간에 비해 유입이 많다 |
| 컨슈머 랙 상위 5개 | 60초 미만 | 소비 서비스가 느리거나 멈췄다 |

- 10초마다 갱신된다. 찍은 시점의 `c09-ingest-stub`(Empty, 랙 50분 이상)은 hub-stub이 hub-services 모드로 바뀌면서 더 쓰지 않는 그룹이다 → 10.2 컨슈머 랙.

### 3.3 K3 토픽 카탈로그 (admin, 크기 조회 API는 viewer)

![K3 토픽 카탈로그](img/kafka/admin-K3-catalog.png)

| 차이 종류 | 뜻 | 처리 |
|---|---|---|
| `MISSING` 없음 | 카탈로그에 있는데 클러스터에 없다 | `차이 적용` (생성) |
| `CONFIG_DIFF` 설정 다름 | `cleanup.policy`·`retention.ms`가 다르다 | `차이 적용` (원본 값으로) |
| `PARTITION_INCREASE` 파티션 부족 | 실제가 원본보다 적다 | `파티션 증가 포함 적용`. 영향(키 재분배, compact 토픽의 중복, 되돌릴 수 없음)을 보여 주고 확인을 받는다 |
| `PARTITION_EXCEEDS` 파티션 초과 | 실제가 원본보다 많다 (줄일 수 없다) | `원본을 실제에 맞추기 (사유)` — `topics.yaml`의 그 줄 숫자만 고친다 |
| `RF_DIFF` | 복제 계수 다름 | 표시만 (재배치는 운영 도구로) |
| `EXTRA` 카탈로그 밖 | 손으로 만든 토픽 | 자동 삭제 없음. `승인 후 삭제` — 사유 + 승인자(요청자와 다른 사람) + 영향 확인 |

- `파티션 증가 요청`은 토픽별로 원본(`topics.yaml`)을 먼저 고친 뒤 적용한다. 사이트별 항목(`iiot.raw.{site}`)을 늘리면 모든 사이트에 해당한다.
- `카탈로그 다시 읽기`는 파일을 손으로 고친 뒤 콘솔이 다시 읽게 한다 (`acls.yaml` 변경도 이것으로).
- "토픽별 크기와 7일 추세"는 1시간마다 쌓는 표본이다. 7일 평균의 2배를 넘으면 `TOPIC_SIZE_SURGE` 경보(표본 24개, 1MB 이상일 때만).
- "적용 이력"에 사이트 추가·카탈로그 적용 기록이 남는다.

### 3.4 K4 사이트 온보딩 (operator, 폐기는 admin)

![K4 사이트 목록 (operator)](img/kafka/operator-K4-sites.png)

| 열 | 내용 |
|---|---|
| 상태 | 대기(첫 레코드 전) → 수신 중 → 무수신(마지막 수신 뒤 5분) / 중지. `iiot.raw.{site}`의 끝 오프셋과 최대 타임스탬프로 5초마다 본다 |
| 토픽 | 사이트별 토픽 `8 / 8` (v2.2부터 리더 토픽 포함) |
| 계정 · ACL | `bridge-{site}` 의 ACL `18 / 18` |
| 마지막 수신, raw 레코드 | 최근 수신 시각과 `iiot.raw.{site}` 레코드 수 |
| 브리지 인증서 만료 | 등록하거나 설정 경로(`/pki/bridge/client.crt`)에서 찾은 인증서의 만료일. 콘솔은 브리지 인증서를 직접 볼 수 없다 |

사이트 이름을 누르면 상세가 열린다 (토픽별 파티션, ACL 18건의 대상·동작·있음 여부, 인증서 발급 안내).

![K4 사이트 상세](img/kafka/K4-site-detail.png)

`접속 패키지`는 사이트 콘솔에 넘길 JSON을 보여 준다. 개인 키는 들어 있지 않다. 절차는 5장.

![K4 접속 패키지 (HHI-D01-P03)](img/kafka/K4-package-P03.png)

admin 화면에는 중지된 사이트에 `폐기` 버튼이 더 나온다 (§5.4).

![K4 (admin)](img/kafka/admin-K4-sites.png)

- 표가 넓어서 "브리지 인증서 만료"·"추가" 열은 오른쪽으로 스크롤해야 보인다 (1440px 화면 기준).

### 3.5 K5 계정·ACL (admin)

![K5 계정·ACL](img/kafka/admin-K5-acls.png)

- 맨 위 꼬리표가 원본과의 차이(찍은 시점 0건)다. `카탈로그 밖 ACL 삭제`를 켜고 `차이 적용`하면 원본에 없는 계정의 ACL(`UNKNOWN_PRINCIPAL`)과 넓어진 권한(`WIDENED`)도 회수한다.
- 초록 띠: 운영 카탈로그(`acls.yaml`) 규칙 통과 — `dev-test` 없음, `iiot.cmd.request.*` 쓰기는 `c10-command`만, `kafka-console`은 쓰기 권한 없음 (S5-12).
- 주황 띠: 개발 덧씌움(`acls.dev.yaml`)이 함께 적용되어 있다. 개발 환경에서는 정상이고 운영에서는 나오면 안 된다.
- 주체를 펼치면 ACL 한 건씩 대상·일치(LITERAL/PREFIXED)·동작·상태가 나온다.

![K5 bridge-HHI-D01-P03 의 ACL 18건](img/kafka/admin-K5-bridge.png)

주체별 권한은 4.2 ACL 카탈로그에 정리했다.

### 3.6 K6 컨슈머 그룹 (viewer 이상, 재설정은 admin)

![K6 컨슈머 그룹](img/kafka/viewer-K6-groups.png)

- **랙(건)** = 끝 오프셋 − 커밋. **랙(초)** = 지금 − 그룹이 다음에 읽을 레코드의 시각. 60초를 넘으면 `CONSUMER_LAG` 경보. 30초마다 표본을 쌓아 추세를 그린다(콘솔 메모리, 2시간).
- 그룹을 누르면 상태·멤버·추세·파티션별 커밋/끝/랙이 열린다. 운영 중인 그룹(멤버 있음)은 `오프셋 재설정`이 꺼져 있다.

![K6 그룹 상세 (c09-ingest, viewer)](img/kafka/viewer-K6-detail.png)

| 그룹 | 누구 |
|---|---|
| `bridge-HHI-D01-P03` | 브리지가 명령·섀도를 받아 가는 그룹. 멤버 0이면 브리지가 Kafka에 붙어 있지 않다. **재설정 대상이 아니다** |
| `c09-ingest` | C09 raw 소비. alias 복원(birth 토픽, 매번 처음부터)과 레지스트리 변경 이벤트는 컨슈머 그룹 없이 읽으므로 그룹이 없다 (2026-12-31 점검 전에는 `c09-ingest-birth`, `c09-ingest-registry-{HOSTNAME}` 그룹이 있었다. 화면에 남아 있으면 옛 그룹이다) |
| `c11-registry`, `c12-state`, `c14-sink` | 허브 서비스 |
| `c09-ingest-stub`, `c16-uns-stub` | hub-stub. hub-services 모드에서는 `c09-ingest-stub`을 더 쓰지 않는다 |

**오프셋 재설정 (admin)** — 멤버 0명인 그룹만, `bridge-*`는 안 된다. 시각(몇 시간 전, 모든 파티션) 또는 토픽·파티션·오프셋으로 옮긴다. `영향 미리 보기`가 다시 읽을 건수와 건너뛸 건수(유실, 빨간색)를 보여 주고, 사유를 넣어야 실행 버튼이 켜진다. 아래는 멈춘 그룹 `c09-ingest-stub`을 1시간 전으로 옮기는 미리 보기다 (실행하지 않았다).

![K6 오프셋 재설정 미리 보기](img/kafka/admin-K6-reset-preview.png)

- 뒤로 돌리면 같은 레코드를 다시 처리한다. C14 적재가 upsert(`asset_id+metric_id+ts_ms`)라 중복 행은 생기지 않지만 처리량이 잠시 는다.
- 앞으로 건너뛰면 그 사이 레코드는 처리되지 않는다 (`lossTotal`, "유실").
- 실행 직전에 조건을 다시 확인하고, 파티션별 before/after가 `OFFSET_RESET`으로 남는다.

### 3.7 K7 레코드 뷰어와 키 흐름 추적 (operator 이상)

토픽·파티션·오프셋·시간 범위·key(포함 일치)로 조회한다. **한 번에 최대 500건, 시간 범위 최대 1시간**이고 넘기면 줄이지 않고 거부한다.

![K7 범위 초과 (501건)](img/kafka/K7-limit-exceeded.png)

#### raw 레코드: jid·tier 헤더와 Sparkplug 풀기

key에 `WELD-EDGE-013`을 넣고 15건을 조회했다. 열: 시각, 파티션, 오프셋, key, msgType, seq, **jid**, **tier**, brokerRecvTs, 수집 지연, 형식, 크기 (오른쪽 열은 가로 스크롤). 행을 펼치면 헤더와 메트릭이 나온다.

![K7 raw 조회 결과와 펼친 행](img/kafka/K7-raw-expanded.png)

| 항목 | 읽는 법 |
|---|---|
| 헤더 | `site`, `groupId`, `edgeNodeId`, `deviceId`, `msgType`, `seq`, `brokerRecvTs`, `bridgeId`, `contractVer`(9종, 스펙 00 §6.2) + B02 `jid`, `tier` |
| `jid` | 엣지 업링크 저널의 행 번호(엣지별 단조 증가). 범위(`1001-1050`)로 올 수도 있다. 유실 판정은 6장 |
| `tier` | `live`(실시간) / `backfill`(복구 재전송, 주황 꼬리표) |
| 이름 + `BIRTH` 꼬리표 | DDATA는 alias만 싣는다. 같은 key의 최신 BIRTH(`iiot.device.birth.{site}`)에서 이름을 찾아 바꿔 준 것. 출처 BIRTH의 파티션·오프셋이 함께 나온다 |
| 수집 지연 | `brokerRecvTs` − 메트릭 시각. 찍은 시점 약 0.5초 |

#### std 레코드: Protobuf StdRecord

헤더 `contentType=application/x-protobuf;type=hd.iiot.std.v1.StdRecord`이면 Protobuf로 풀어(형식 `std-protobuf`) 보여 준다. 헤더가 없으면 1차 stub의 JSON StdRecord로 읽는다. key는 `asset_id`다.

![K7 iiot.std (Protobuf)](img/kafka/K7-std-protobuf.png)

#### 명령과 결과

`iiot.cmd.request.{site}`는 JWS 헤더·클레임으로 풀어 보여 준다(서명은 검증하지 않음). 아래는 시험 키트 `cmd-pub`으로 `WELD-EDGE-013/PLC-03`에 보낸 서명 명령이다 (§7.3).

![K7 iiot.cmd.request (JWS)](img/kafka/K7-cmd-request.png)

엣지가 돌려준 결과는 `iiot.cmd.result`(key = commandId)에 `CMD_ACK`로 온다. 이 명령은 `RECEIVED` 다음 `REJECTED`(`E_LOCAL_DISABLED`)로 끝났다 — 명령이 Kafka → 브리지 → 엣지까지 갔고, 그 엣지의 명령 게이트가 거절했다는 뜻이다. 쓰기는 일어나지 않았다.

![K7 iiot.cmd.result](img/kafka/K7-cmd-result.png)

- `JSON 내보내기`·`CSV 내보내기`는 같은 조건의 결과를 파일로 받는다 (`RECORDS_EXPORT` 감사 기록). CSV에도 jid·tier 열이 들어간다.

#### 키 흐름 추적

특정 엣지·장치의 데이터가 Kafka의 어디까지 왔는지 본다. 레코드 뷰어 아래에서 사이트와 key(`엣지` 또는 `엣지/장치`)를 넣고 `추적`. **메트릭 이름과 값은 나오지 않는다.** 읽기 전용 계정만 쓴다.

![K7 키 흐름 추적 — WELD-EDGE-013/PLC-03 (살아 있음)](img/kafka/K7-trace-live.png)

| 보여 주는 것 | 읽는 법 |
|---|---|
| 파티션 | murmur2(key) mod 파티션 수. 이후 조회는 이 파티션만 보면 된다 |
| 최신 BIRTH / 마지막 접속·끊김 / 마지막 헬스 | 엣지가 살아 있는지, alias를 풀 수 있는지 |
| seq 건너뜀 | Sparkplug seq는 **엣지 노드 단위**(0–255)다. 이 엣지는 장치가 둘(`PLC-03`, `DEMO-01`)이라 다른 장치의 메시지가 번갈아 seq를 써서 "앞에서 1건 건너뜀"이 매 행 나온다. **유실이 아니다** (`seqNote`). 실제 유실 여부는 jid로 본다 — 같은 시점 jid-check는 빠진 jid 0 (§6.1) |
| 이 파티션에서 각 그룹이 읽은 위치 | `c09-ingest` 랙 0, `c09-ingest-stub`은 멈춘 그룹이라 랙이 쌓임 |
| 표준·미매핑·DLQ 도착 | `WELD-EDGE-013`은 바인딩이 없어 `iiot.unmapped`에만 "있음" |

꺼진 엣지 `WELD-EDGE-012/PLC-03`: 최근 1시간 머리 정보가 비어 있고, 마지막 끊김이 NDEATH로 나온다. 표준(`iiot.std`) 쪽은 엣지가 살아 있던 시간대에 도착했었다.

![K7 키 흐름 추적 — WELD-EDGE-012/PLC-03 (꺼짐)](img/kafka/K7-trace-offline.png)

- 사이트 콘솔의 메시지 흐름 추적과 이어서 본다. 사이트 콘솔에서 "Kafka 기록됨"인데 여기에 없으면 사이트나 토픽이 다른 것이다.
- 파티션에 최근 1시간 레코드가 10만 건을 넘으면 최근 10만 건만 훑는다(`scanComplete: false`).

### 3.8 K8 DLQ·미매핑 (operator, 운영 조작은 admin)

C09가 처리하지 못한 레코드를 사유별·엣지별로 집계한다. 위쪽에서 DLQ/미매핑, 사이트, 기간(15분–24시간)을 고른다.

**DLQ** (`iiot.dlq.{site}`, 14일) — 계약을 어긴 레코드. 원본 레코드 1건이 DLQ 1건이다: 메트릭 여러 개가 어긋나도 1건이고, 헤더 `sourceMetric`은 어긋난 메트릭의 쉼표 목록, `dlqMetricCount`는 그 수, `dlqReason`은 첫 위반이다. 메트릭 수 기준 지표는 `iiot_c09_dlq_metrics_total`. 최근 24시간에 `E_CONTRACT_VER` 80건이 `WELD-EDGE-012`에서 나왔다.

![K8 DLQ (최근 24시간)](img/kafka/operator-K8-dlq.png)

표본을 펼치면 원본 헤더에 `dlqReason`·`dlqDetail`·`dlqTs`·`sourceTopic/Partition/Offset`이 붙어 있다. 이 경우 `dlqDetail = 지원하지 않는 계약 버전: 2.0` → §10.1.

![K8 DLQ 표본](img/kafka/K8-dlq-sample.png)

| `dlqReason` | 뜻 |
|---|---|
| `E_HEADER` | edgeNodeId·deviceId·msgType 헤더 없음, key ≠ `edge/device` |
| `E_MSG_TYPE` | `iiot.raw`에 DBIRTH·DDATA 외의 것 |
| `E_CONTRACT_VER` | 헤더 `contractVer`가 C09가 받는 버전이 아님. 헤더가 아예 없는 레코드는 통과시킨다 (1.x 브리지가 없으므로) |
| `E_DECODE` | Sparkplug로 풀 수 없음 |
| `E_METRIC_NAME`, `E_NO_TIMESTAMP`, `E_VALUE`, `E_QUALITY`, `E_TYPE` | 메트릭 단위 위반 (헤더 `sourceMetric`이 붙는다) |

**미매핑** (`iiot.unmapped.{site}`, 30일) — 바인딩이 없거나(`NO_BINDING`) BIRTH를 못 본(`NO_BIRTH`) 메트릭. `WELD-EDGE-013`은 C13에 바인딩이 없어서 전부 여기로 온다.

![K8 미매핑](img/kafka/operator-K8-unmapped.png)

![K8 미매핑 표본](img/kafka/K8-unmapped-sample.png)

- 미매핑은 자산·태그 등록이 빠진 것이다. C13에 바인딩을 등록하면 C09가 그 원천(`site/edge/device/tag`)의 미매핑만 찾아 `iiot.std`로 다시 낸다(헤더 `reprocessed=true`). 데이터표준 담당에게 알린다.
- 화면의 "메트릭별" 표와 "사유" 열은 허브 C09가 미매핑 레코드에 붙이는 헤더 `unmappedMetrics`(예 `demo/sine,demo/count`)와 `unmappedReason`을 읽어 메트릭별로 묶는다 (한 레코드에 메트릭이 여럿이면 메트릭별 건수의 합이 레코드 수보다 크다). 위 화면은 고치기 전에 찍어 모두 "(메트릭 미상)"·"-"로 나와 있다 (콘솔이 `sourceMetric` 헤더를 보던 결함, 2026-12-31 점검에서 고침).
- `NO_BIRTH`(BIRTH를 못 보고 받은 값)는 그 장치의 DBIRTH가 나중에 도착하면 C09가 자동으로 다시 처리한다. `NO_BINDING`은 C13에 바인딩이 등록돼야 다시 처리된다.

**운영 조작 (admin)** — 화면 위쪽에 나온다. 둘 다 사유 필수, 영향 범위를 보여 주고 다시 확인받는다.

![K8 (admin) 운영 조작](img/kafka/admin-K8-ops.png)

| 조작 | 조건 | 결과 |
|---|---|---|
| 레코드 삭제 | `iiot.dlq.*`·`iiot.unmapped.*`만, 지정 시각 이전만 (`PURGE_NOT_ALLOWED`) | 삭제 전 사유별 건수(`RECORDS_PURGE_COUNTS`) → `RECORDS_PURGE`. `kafka-console-maint`가 그 순간에만 붙는다 |
| 폐기 엣지의 키 정리 | 그 엣지의 lifecycle에 7일 이상 사건이 없을 때만 (`EDGE_ACTIVE`, `SCAN_INCOMPLETE`) | `iiot.device.birth.{site}`에서 그 엣지의 key(`엣지`, `엣지/장치`)에 빈 값 기록. compact가 돌면 BIRTH가 사라진다 |

엣지 폐기 순서: 사이트 콘솔에서 인증서 폐기 요청 → 엣지 삭제 → 7일 뒤 여기서 키 정리. 레코드 삭제와 키 정리는 둘 다 admin만 한다 (`/api/dlq/purge`·`/api/unmapped/purge`·`/api/edges/**`).

### 3.9 K9 스키마 (viewer 이상)

![K9 스키마](img/kafka/K9-schemas.png)

- 스키마 레지스트리(Apicurio)는 선택 구성요소다. 개발 설치는 "미설정"이고, 켜면(`dev.schemaRegistry: true`) operator가 `동기화 재시도`로 묶음 스키마를 올린다. 그룹 원본과의 복제는 하지 않는다.
- 계약 라이브러리의 페이로드(Lifecycle, Health, StdRecord, CommandClaims, CmdAck, ConnectionPackage), Sparkplug B proto, `shared/spec00-contract/schemas`의 파일이 나온다. `iiot.std`의 실제 값은 Protobuf `hd.iiot.std.v1.StdRecord`인데 목록에는 JSON StdRecord만 있다 (부록 C).

### 3.10 K10 경보·감사 (viewer 이상, 확인 처리는 operator)

![K10 경보 (operator)](img/kafka/operator-K10-alerts.png)

- 30초마다 평가한다(어긋남 결과가 바뀌면 바로). `지금 평가`(operator)는 주기를 기다리지 않는다. `확인 처리`는 확인했음을 남길 뿐 경보를 끄지 않는다 — 조건이 없어져야 "해소"가 된다.
- 아래쪽 "경보 규칙" 표가 콘솔이 보는 규칙 전체다.

| 규칙 ID | 조건 | 먼저 볼 곳 |
|---|---|---|
| `UNDER_REPLICATED` | 복제 부족 1개 이상 5분 지속 | K2 브로커 |
| `BROKER_DOWN` | 1대 이상 | `iiot-kafka status` |
| `DISK_USAGE` | 70% 초과 | K3 토픽 크기 |
| `CONSUMER_LAG` | 60초 초과 | K6 → §10.2 |
| `SITE_SILENT` | `iiot.device.health`에 5분간 그 사이트 레코드 없음 (한 번이라도 받은 사이트만) | 사이트 콘솔, 브리지 |
| `DLQ_RATIO`, `UNMAPPED_RATIO` | 5분 창 1% 초과 | K8 |
| `CATALOG_DRIFT` | 토픽·ACL 차이 1건 이상 (24시간 넘으면 CRIT) | K3, K5 |
| `CLUSTER_BASELINE_DRIFT` | 클러스터 기준 어긋남 | K1 |
| `CERT_EXPIRY` | 만료 30일 전부터 (만료 뒤 CRIT) | K1, K4 |
| `ADMIN_ACCOUNT_USE` | 콘솔 밖 관리자 인증서 사용 (24시간 유지, CRIT) | K1 관리자 계정 사용 |
| `TOPIC_SIZE_SURGE` | 7일 평균의 2배 초과 | K3 |
| `CONSOLE_UNAUTHORIZED` | 카탈로그 적용 뒤 `kafka-console` 읽기 권한이 사라짐 | K5 |
| `CLUSTER_UNREACHABLE` | AdminClient 연결 실패 | 브로커, 인증서 경로 |

`감사 기록` 탭: 시각·사용자·역할·동작·대상·사유·결과. 변경 동작, 내보내기, 권한 밖 시도(`DENIED`), 관리자 인증서 사용(`ADMIN_CREDENTIAL_USE`)이 모두 남는다.

![K10 감사 기록](img/kafka/K10-audit.png)

- 경보는 화면과 DB에만 남는다. 메일·메신저 통지는 없다.

---

## 4. 토픽과 ACL 카탈로그

### 4.1 토픽 카탈로그 (`catalog/topics.yaml`, contractVer 2.0)

공용 8개는 카탈로그 적용 때, 사이트별 8개는 사이트 온보딩 때 만든다. 토픽은 손으로 만들지 않는다 (`auto.create.topics.enable=false`). 복제 계수와 min.insync는 `kafka-area.yaml`의 `cluster.defaults`를 따른다 (단일 노드 1/1, 3노드 3/2).

| 구분 | 토픽 | key | 파티션 | 보존 | 정리 | 생산 → 소비 |
|---|---|---|---|---|---|---|
| 사이트별 | `iiot.raw.{site}` | `edgeNodeId/deviceId` | 12 | 7일 | delete | 브리지 → C09 |
| 사이트별 | `iiot.device.birth.{site}` | `edgeNodeId[/deviceId]` | 6 | — | compact | 브리지 → C09 (alias 표), 스탠바이 브리지 |
| 사이트별 | `iiot.std.{site}` | `asset_id` | 12 | 30일 | delete | C09 → C14, UNS·AAS |
| 사이트별 | `iiot.unmapped.{site}` | 원본 key | 6 | 30일 | delete | C09 → C09 재처리 |
| 사이트별 | `iiot.dlq.{site}` | 원본 key | 3 | 14일 | delete | C09 → 운영 |
| 사이트별 | `iiot.cmd.request.{site}` | `deviceId` | 3 | 1일 | delete | C10 → 브리지 |
| 사이트별 | `iiot.device.shadow.desired.{site}` | `edgeNodeId` | 3 | — | compact | C11 → 브리지 |
| 사이트별 | `iiot.bridge.leader.{site}` | — | 1 | 1시간 | delete | 브리지 이중화 리더 선출 (B03, v2.2) |
| 공용 | `iiot.device.lifecycle` | `edgeNodeId[/deviceId]` | 6 | 7일 | delete | 브리지 → C12 |
| 공용 | `iiot.device.health` | `edgeNodeId` | 6 | 7일 | delete | 브리지 → C12 |
| 공용 | `iiot.device.state` | `{site}/{E}[/{D}]` | 6 | — | compact | C12 → C10, UNS |
| 공용 | `iiot.device.shadow.reported` | `edgeNodeId` | 6 | — | compact | 브리지 → C11 |
| 공용 | `iiot.cmd.result` | `commandId` | 6 | 30일 | delete | 브리지 → C10 |
| 공용 | `iiot.cmd.audit` | `commandId` | 6 | 365일 | delete | C10 → 감사 |
| 공용 | `iiot.uns.state` | UNS 경로 | 12 | — | compact | C16 |
| 공용 | `iiot.registry.change` | `테이블:PK` | 3 | 7일 | delete | C13 → C09 |

- 카탈로그는 계약 라이브러리의 `KafkaTopics`에 없는 이름을 거부한다. 그래서 카탈로그 밖 토픽을 "카탈로그에 넣기"는 화면에 없다.
- 사이트 하나를 온보딩하면 토픽 16개(공용 8 + 사이트 8), 파티션 97개가 된다(단일 노드 기준, 찍은 시점).

### 4.2 계정·ACL 카탈로그

Kafka 주체는 인증서 CN이다 (`ssl.principal.mapping.rules` → `User:bridge-HHI-D01-P03`). 모든 ACL은 ALLOW, host `*`. 이름 끝의 `*`는 PREFIXED. `write`에는 클러스터 IDEMPOTENT_WRITE가 함께 붙는다 (프로듀서 `acks=all` + idempotence).

| 주체 (= 인증서 CN) | 쓰기 | 읽기 | 컨슈머 그룹 | ACL 수 (찍은 시점) |
|---|---|---|---|---|
| `bridge-{site}` | `iiot.raw.{site}`, `iiot.device.birth.{site}`, lifecycle, health, `iiot.cmd.result`, `shadow.reported`, `iiot.bridge.leader.{site}` | `iiot.cmd.request.{site}`, `shadow.desired.{site}`, `iiot.bridge.leader.{site}`, `iiot.device.birth.{site}` | `bridge-{site}`, `bridge-{site}-leader` | 18 (온보딩 때 생성) |
| `c09-ingest` | `iiot.std.*`, `iiot.unmapped.*`, `iiot.dlq.*` | `iiot.raw.*`, `iiot.device.birth.*`, `iiot.registry.change`, `iiot.unmapped.*` | `c09-*` | 18 (개발 덧씌움 포함) |
| `c11-registry` | `iiot.device.shadow.desired.*` | `iiot.device.shadow.reported` | `c11-*` | 4 |
| `c12-state` | `iiot.device.state` | lifecycle, health, `iiot.device.state` | `c12-*` | 6 |
| `c13-registry` | `iiot.registry.change` | — | — | 2 |
| `c14-sink` | — | `iiot.std.*` | `c14-*` | 2 |
| `c10-command` | `iiot.cmd.request.*`(이 주체만, MUST), `iiot.cmd.audit` | `iiot.cmd.result`, `iiot.device.state` | `c10-*` | 6 |
| `kafka-console` | — | `iiot.*` + describe `*` + 클러스터 DESCRIBE_CONFIGS | 없음 (assign으로만 읽음) | 6 |
| `kafka-console-maint` | `iiot.device.birth.*` (빈 값만) | — | — | 4 (+ 삭제 `iiot.dlq.*`, `iiot.unmapped.*`) |
| `dev-test` | `iiot.cmd.request.*`, `iiot.raw.*`, `iiot.device.birth.*`, lifecycle, health | — | — | 6, **개발 덧씌움에만** |
| `iiot-kafka-admin` | super user (카탈로그에 없음) | | | 비상용 |

- 허브 서비스 다섯 주체(`c09-ingest`…`c14-sink`)는 v2.2에서 더해졌다. 인증서는 `shared/dev-pki/out/kafka-clients/*`.
- 개발 덧씌움은 `c09-ingest`를 넓혀 hub-stub이 인증서 하나로 C12·C14·C16·C18 자리까지 할 수 있게 한다 (그룹 `c12-*`, `c14-*`, `c16-*`, `c18-*` 등).
- 트랜잭션은 허용하지 않는다 (TransactionalId ACL 없음).
- 인증서를 같은 CN으로 다시 발급받아 바꾸면 ACL은 그대로다. CN을 바꾸면 `acls.yaml`의 주체 이름을 고치고 차이를 적용한다. 유출된 인증서는 사내 PKI에서 폐기하고, 급하면 그 사이트를 `중지`해 권한을 거둔다.

### 4.3 콘솔이 쓰는 계정 셋

| 계정 | 언제 | 무엇을 |
|---|---|---|
| `kafka-console` | 항상 | 모든 조회 (대시보드, 어긋남 검사, 수신 상태, 랙, 레코드 뷰어, DLQ 집계, 추적, 영향 계산, 인증서 확인) |
| `kafka-console-maint` | 실행하는 순간에만 접속을 만들고 닫는다 | 레코드 삭제, 폐기 엣지 키 정리 |
| `iiot-kafka-admin` | 동작하는 동안만, 매번 `ADMIN_CREDENTIAL_USE` 기록 | 카탈로그 적용, ACL 적용·회수, 파티션 증가, 클러스터 기준 되돌리기, 카탈로그 밖 토픽 삭제, 사이트 온보딩·중지·재개·폐기, 오프셋 재설정 |

슈퍼유저를 "비상용으로만" 두라는 스펙과, 콘솔 두 계정의 ACL로는 위 동작을 할 수 없다는 사실이 충돌한다. 지금 구현은 그 동작들만 슈퍼유저로 하되 모두 기록한다. 운영 전에 전용 적용 계정(예 `kafka-console-apply`)을 둘지 정해야 한다 (README §4).

---

## 5. 사이트 온보딩과 접속 패키지

### 5.1 절차 한눈에

1. Kafka 콘솔 K4에서 사이트 추가 (또는 `iiot-kafka onboard {site} -o 파일`) → 토픽 8개 + `bridge-{site}` ACL 18건 (멱등).
2. 접속 패키지(JSON)를 내보내 사이트 담당에게 넘긴다.
3. 사이트 담당이 사내 PKI에서 브리지 인증서(CN=`bridge-{site}`, OU=`{site}`)를 받는다.
4. 사이트 콘솔 D1에서 패키지를 가져오고 사이트 스택을 설치한다.
5. 첫 레코드가 `iiot.raw.{site}`에 오면 K4 상태가 "수신 중"으로 바뀐다.

사이트를 늘려도 허브 서비스의 코드·설정은 바뀌지 않는다 (C09·C14는 `iiot.raw.*`·`iiot.std.*` 접두어로 구독).

### 5.2 콘솔에서 사이트 추가 (operator)

`사이트 추가`를 누르고 코드를 넣는다. 형식은 `^[A-Z][A-Z0-9]{1,7}-[A-Z][0-9]{2}-[A-Z][0-9]{2,3}$`(`{법인}-{사업부코드}-{위치코드}`)이고, 사업부 코드가 이 Kafka 영역의 `division`(`D01`)과 같아야 한다.

![K4 사이트 추가 대화상자](img/kafka/K4-add-dialog.png)

`추가`를 누르면 만든 결과가 나온다: 토픽 8개 `CREATED`, `bridge-HHI-D01-P99` ACL `CREATED 18`. 원본 `sites.yaml`에 먼저 들어가고(`CATALOG_SOURCE_EDIT`), 관리자 인증서로 클러스터에 적용된다(`ADMIN_CREDENTIAL_USE`, `SITE_ONBOARD`).

![K4 사이트 추가 결과](img/kafka/K4-add-result.png)

목록에 "대기"로 나온다.

![K4 시험 사이트가 추가된 목록](img/kafka/K4-sites-with-test.png)

### 5.3 접속 패키지 (contractVer 2.0)

`접속 패키지 내보내기`(또는 목록의 `접속 패키지`)를 누르면 브리지 인증서 발급 안내와 JSON이 나온다. `파일로 저장`은 `kafka-connection-{site}.json`으로 받는다 (`PACKAGE_EXPORT` 감사 기록).

![K4 접속 패키지 (HHI-D01-P99)](img/kafka/K4-package-P99.png)

| 필드 | 값 (HHI-D01-P99) | 확인할 것 |
|---|---|---|
| `site` | `HHI-D01-P99` | 사이트 콘솔의 사이트 코드와 같아야 한다 |
| `bootstrapServers` | `kafka-d01.hhi.local:9093` | 사이트 DMZ에서 이 이름·포트로 닿아야 한다 |
| `principal` | `bridge-HHI-D01-P99` | 브리지 인증서 CN과 같아야 한다 |
| `auth` | `mtls` | |
| `topics.write` | raw, birth, lifecycle, health, cmd.result, shadow.reported, **`iiot.bridge.leader.{site}`** | v2.2에서 리더 토픽이 더해졌다 |
| `topics.read` | cmd.request, shadow.desired, **`iiot.bridge.leader.{site}`, `iiot.device.birth.{site}`** | 스탠바이 브리지가 BIRTH 캐시를 채운다 (B03) |
| `caCert` | 사업부 CA (PEM) | 개인 키는 없다 |
| `contractVer` | `2.0` | 사이트 콘솔·브리지는 **주 버전**(2)이 같아야 받는다 → §10.1 |

같은 패키지를 명령으로 받을 수도 있다 (`onboard`는 멱등이라 이미 있는 사이트는 패키지만 받는다).

![iiot-kafka onboard](img/kafka/cli-onboard.png)

운영 사이트의 패키지(caCert는 줄여서 표시):

![iiot-kafka onboard HHI-D01-P03](img/kafka/cli-package.png)

스크립트로 할 때 (콘솔 API, 세션 쿠키):

```bash
API=http://localhost:3002
curl -fsS -c jar -H 'Content-Type: application/json' -d '{"username":"admin","password":"admin"}' $API/api/auth/login
curl -fsS -b jar -H 'Content-Type: application/json' -d '{"site":"HHI-D01-P03"}' $API/api/sites   # 온보딩 (멱등)
curl -fsS -b jar $API/api/sites/HHI-D01-P03/package -o kafka-connection.json                     # 접속 패키지
```

### 5.4 사이트 중지·재개·폐기

**중지 (operator)** — `bridge-{site}`의 ACL을 모두 거둔다. 브리지는 더 쓰거나 읽을 수 없고, 토픽은 보존 기간이 지날 때까지 남는다. `재개`는 ACL을 다시 준다.

![K4 사이트 중지 확인](img/kafka/K4-stop-confirm.png)

중지된 사이트는 상태 "중지", ACL `0 / 0`, 접속 패키지 꺼짐. admin에게는 `폐기`가 나온다.

![K4 중지된 시험 사이트 (admin)](img/kafka/K4-admin-stopped.png)

**폐기 (admin)** — `DELETE /api/sites/{site}`. `iiot-kafka`에는 폐기 명령이 없고 콘솔(또는 API)로만 한다.

1. 중지 상태여야 한다(`SITE_NOT_STOPPED`). `iiot.raw.{site}`의 끝 오프셋이 2초 동안 늘지 않고 마지막 레코드가 5분(`IIOT_DECOMMISSION_QUIET_S`)보다 오래돼야 한다(`SITE_HAS_INFLOW`).
2. 중지 시각 + 가장 긴 보존 기간(30일) 전이면 승인자가 필요하다(`APPROVAL_REQUIRED`, 요청자와 다른 이름). 사유는 언제나 필수다.
3. 사유 → 승인자 → 영향 확인(지울 토픽과 레코드 수, ACL 수, 보존 기간이 끝나는 시각) → `실행`.

![K4 폐기 사유](img/kafka/K4-decom-reason.png)

![K4 폐기 영향 확인](img/kafka/K4-decom-impact.png)

실행하면 `sites.yaml`에서 빼고 → 토픽 8개 삭제 → `bridge-{site}` ACL과 컨슈머 그룹(`bridge-{site}`, `-leader`) 삭제 → DB 행 삭제. 끝나면 카탈로그 차이가 0건이다. 브리지 인증서 폐기는 콘솔이 하지 않고 "후속 조치"(`PKI_REVOKE`)로 남는다. 사내 PKI에 요청한 뒤 `완료 처리`를 누른다.

![K4 폐기 뒤 (후속 조치)](img/kafka/K4-after-decom.png)

### 5.5 브리지 인증서 등록

콘솔은 브리지 인증서를 볼 수 없다. K4의 `등록`에서 PEM(공개 부분만, 개인 키가 있으면 거부, CN=`bridge-{site}`)을 올리면 만료일을 보여 주고 30일 전부터 경보한다. 등록이 설정 경로보다 우선이다. 등록한 인증서가 브리지가 실제로 쓰는 것인지는 확인하지 못한다.

---

## 6. 유실이 없는지 확인하기 (jid)

B02(업링크 신뢰성)부터 엣지는 저널 행 번호 `jid`와 `tier`(live/backfill)를 DDATA에 실어 보내고, 브리지는 이를 Kafka 헤더로 옮긴다. **엣지 저널에 있는 jid가 `iiot.raw.{site}`에 모두 있으면 엣지 → Kafka 구간에 유실이 없다.** seq(0–255, 엣지 단위)는 장치가 여럿이면 헛건너뜀이 생기므로 유실 판정에 쓰지 않는다.

`jid-check`는 그룹 없이(assign) `iiot.raw.{site}`를 처음부터(또는 `--from-ts` 이후) 시작 시점의 끝까지 읽고, 그 엣지의 DDATA `jid` 범위를 모아 기대 목록과 비교한다. 기본 계정은 읽기 전용 `kafka-console`이다.

| 출력 | 뜻 |
|---|---|
| 기대 jid | 목록 파일에 있는 수 |
| Kafka 에서 본 jid (중복 n) | 본 수. 중복은 재전송이고 유실이 아니다 |
| 빠진 jid, 빠진 범위 | 유실 (앞 20개 범위) |
| 목록 밖 jid | Kafka에는 있는데 목록에 없는 것 (목록을 뽑은 뒤 들어온 것, 이전 세션 등) |
| `summary: OK` / `LOSS` | 종료 코드 0 / 1 (실행 오류 2) |

### 6.1 실제 엣지로 확인 (WELD-EDGE-013)

1. 엣지 저널에서 jid 목록을 뽑는다. 엣지 호스트의 `/var/lib/iiot/buffer`를 복사해 `journal-inspect --export-jids`를 돌렸다 (엣지는 건드리지 않는다). CSV는 `jid,segment,ts_ms,device,state`, state 2 = 브리지가 Kafka 적재를 확인한 행.

![journal-inspect --export-jids](img/kafka/cli-journal-export.png)

2. 확인된 행(state 2)만 대조한다. 송신 대기·미확인 행은 아직 Kafka에 없을 수 있다.

![jid-check — 실제 엣지, 유실 없음](img/kafka/cli-jidcheck-real.png)

기대 3,057개 모두 Kafka에 있다(빠진 jid 0). 중복 5,735는 재연결 때의 재전송이고, 목록 밖 4,448은 이 저널 사본 이전 세션의 jid다.

### 6.2 시험 키트로 확인 (시험 사이트)

`raw-gen --jid`는 엣지별로 1부터 jid와 `tier=live`를 붙인다. 시험 사이트 `HHI-D01-P99`에 `dev-test` 인증서로 10초 동안 보냈다.

![raw-gen --jid](img/kafka/cli-rawgen.png)

DDATA 11건(jid 1–11)이 들어갔다. 1–10을 기대하면 OK(목록 밖 1), 엣지가 15건을 기록했다고 가정하면 12–15가 빠진 것으로 `LOSS`, 종료 코드 1이다.

![jid-check OK](img/kafka/cli-jidcheck-ok.png)

![jid-check LOSS](img/kafka/cli-jidcheck-loss.png)

- `journal-inspect`의 내보내기 형식이 정해지면 jid-check가 맞춘다(목록은 범위 목록 `1001-1050,1063` 또는 첫 칸이 jid인 CSV).
- 빠진 jid가 나오면: 그 범위의 시각을 엣지 저널에서 찾고 → K7 키 흐름 추적으로 그 시각의 브리지·Kafka 상태를 보고 → 사이트 콘솔의 브리지·브로커 기록과 맞춘다.

---

## 7. 시험 키트

시험 키트는 `iiot-kafka testkit <명령>`으로 돈다 (compose 프로필 `tools`의 `iiot/kafka-testkit:dev`, 네트워크 `iiot-it`, PKI는 `/pki`). **개발 환경 전용이다.**

> 시험 키트 이미지가 오래되면 `jid-check`, `--jid`가 없다. 이번 캡처 전에 `docker compose --profile tools build kafka-testkit`으로 다시 만들었다 (돌고 있는 스택에는 영향 없음).

### 7.1 raw-gen (브리지 흉내)

```bash
./iiot-kafka testkit raw-gen --sites HHI-D01-P03 --edges 2 --devices 1 --tags 20 --period-ms 1000 --duration-s 30
./iiot-kafka testkit raw-gen --sites HHI-D01-P99 --cert /pki/kafka-clients/dev-test/client.crt \
  --key /pki/kafka-clients/dev-test/client.key --edges 1 --tags 5 --duration-s 10 --jid
```

- 기본 인증서는 `bridge-HHI-D01-P03`. 다른 사이트나 여러 사이트는 `dev-test` 인증서(개발 덧씌움 필요)를 쓴다.
- 쓰는 곳: `iiot.raw.{site}`(DDATA·DBIRTH), `iiot.device.birth.{site}`(NBIRTH·DBIRTH), `iiot.device.lifecycle`, `iiot.device.health`. 엣지 `GEN-EDGE-001…`, 장치 `PLC-01…`, 태그 `gen/tag_0001…`. 바인딩이 없으므로 C09는 이것들을 `iiot.unmapped`로 보낸다.
- 공용 토픽(lifecycle·health)에도 쓰므로 C12에 `GEN-EDGE-*` 상태가 남는다.
- 끝에 보낸 수·확인 수·오류·ack 지연 p50/p95를 찍고, 오류가 있으면 종료 코드 1.

### 7.2 catalog-check (카탈로그 검사기)

`iiot-kafka check`는 `catalog-check`를 읽기 전용 계정으로 돌린다. 차이 없음 0, 차이 있음 1, 오류 2 — CI에 쓴다.

![iiot-kafka check](img/kafka/cli-check.png)

운영 카탈로그 규칙만 파일로 검사 (클러스터 없이):

![catalog-check --offline --production](img/kafka/cli-check-prod.png)

### 7.3 cmd-pub (서명 명령 시험 발행기)

개발 키(`cmd-sign-2026q4`, EdDSA)로 서명한 명령(JWS)을 `dev-test` 계정으로 `iiot.cmd.request.{site}`에 쓴다. `--dev`가 없으면 거부한다. 결과는 K7에서 `iiot.cmd.request.{site}`와 `iiot.cmd.result`로 본다 (§3.7).

![cmd-pub](img/kafka/cli-cmdpub.png)

출력은 `commandId`, 서명 키 `kid`, 기록한 위치(`iiot.cmd.request.HHI-D01-P03-0@11`, 만료 시각)와 JWS 원문이다 (캡처는 줄 끝이 잘려 있다).

### 7.4 jid-check

6장 참고.

---

## 8. 허브 서비스와 허브 stub

허브 서비스는 화면이 없고 REST만 있다. 조회(`GET /api/**`)는 개발 환경에서 인증 없이(`HUB_OPEN_READ=true`) 되고, 변경은 HTTP Basic operator 이상(`admin/admin`, `operator/operator`)이다. 운영은 Keycloak OIDC. 모두 `/actuator/health`, `/actuator/prometheus`가 있다.

| 서비스 | 호스트 포트 | 입력 → 출력 | 저장 |
|---|---|---|---|
| C13 자산·태그 레지스트리 | 3004 | REST → `iiot.registry.change` | PostgreSQL `c13` |
| C09 수집 | 3005 | raw·birth·registry.change·(재처리)unmapped → std(Protobuf)·unmapped·dlq | 메모리 |
| C11 장치 레지스트리·섀도 | 3006 | REST, shadow.reported → shadow.desired | PostgreSQL `c11` |
| C12 장치 상태 | 3007 | lifecycle·health·(복원)state → `iiot.device.state` | Kafka compact |
| C14 시계열 싱크 | 3008 | `iiot.std.*` → `c14.std_value` | PostgreSQL `c14` (TimescaleDB 선택) |
| hub-stub (UNS·AAS) | 3003 | `iiot.std.*` → UNS 현재값, AAS Shell | 메모리 |

### 8.1 C13 자산·태그 레지스트리 (3004)

자산 5단(기업·사이트·구역·라인·자산), 표준 메트릭, 바인딩(유효기간 `[validFrom, validTo)`), UNS 정책, AAS 바인딩을 갖는다. 바인딩이 0건이면 `hub-stubs/config/bindings.yaml`을 초기 데이터로 넣는다. 찍은 시점 바인딩은 `WELD-EDGE-012/PLC-03`의 3개(`weld/current`, `weld/voltage`, `weld/current_sp` → `AST-000731`)뿐이다.

![C13 바인딩](img/kafka/hub-c13-bindings.png)

| API | 용도 |
|---|---|
| `GET /api/assets`, `/api/metrics`, `/api/bindings`, `/api/bindings/export` | 조회 (C09·stub이 export를 통째로 캐시) |
| `POST /api/bindings` (operator) | 바인딩 등록. 같은 원천 또는 같은 자산 키의 기간이 겹치면 400 |
| `POST /api/bindings/{id}/close?validTo=…` | 자산 이동·태그 교체: 닫고 새 행 (이력 유지) |
| `/api/uns-policies/{metricId}`, `/api/aas-bindings/{assetId}/{metricId}` | UNS·AAS 정책 |
| `GET /api/changes?after=` | 변경 이력(아웃박스). `publishedAt`이 채워져야 Kafka로 나간 것 |

모든 변경은 같은 트랜잭션에서 `change_log`에 들어가고 `iiot.registry.change`(key `테이블:PK`)로 나간다. Kafka가 멈춰도 잃지 않는다.

![C13 변경 이벤트](img/kafka/hub-c13-changes.png)

바인딩 등록 예 (이 매뉴얼을 쓸 때는 실행하지 않았다):

```bash
curl -u operator:operator -H 'Content-Type: application/json' -X POST localhost:3004/api/bindings \
  -d '{"site":"HHI-D01-P03","edgeNodeId":"WELD-EDGE-013","deviceId":"PLC-03","sourceMetric":"weld/current",
       "assetId":"AST-000731","metricId":"WELD_CURRENT","validFrom":0}'
```

등록하면 C09가 `iiot.registry.change`를 받아 바인딩을 다시 읽고, 그 원천의 미매핑만 `iiot.unmapped.*`에서 찾아 `iiot.std`로 다시 낸다(`reprocessed=true`, 원래 메트릭 시각). 수동 실행은 `POST localhost:3005/api/reprocess[?source=…]`. 바인딩 캐시만 다시 읽으려면 `POST localhost:3005/api/bindings/reload`. BIRTH가 늦게 와서 `NO_BIRTH`로 간 값은 그 장치의 DBIRTH를 받을 때 자동으로 다시 처리한다. 다만 그 표시는 그 C09 인스턴스의 메모리에만 있다(장치 10,000개, 1시간): C09를 다시 띄웠거나 다른 인스턴스가 받은 것은 `POST /api/reprocess`로 수동 실행한다. 값이 없는 DBIRTH 메트릭은 std·unmapped 레코드를 만들지 않는다 (예전에는 이것이 C14 시계열의 첫 값 null로 보였다).

- 여러 인스턴스로 띄워도 된다: C09는 birth 토픽과 `iiot.registry.change`를 컨슈머 그룹 없이 전 파티션에서 읽으므로 인스턴스마다 alias 표가 온전하고, 컨테이너를 다시 만들어도 고아 그룹이 남지 않는다. 다만 재처리가 인스턴스마다 돌아 `iiot.std`에 중복이 생길 수 있다 (C14 upsert가 흡수).

### 8.2 C09 수집 (3005)

![C09 개요와 현재값](img/kafka/hub-c09-overview.png)

| 필드 | 뜻 |
|---|---|
| `bindings`, `bindingsLoadedAt` | 캐시한 바인딩 수와 읽은 시각 |
| `birthReady` | birth 토픽을 처음부터 끝까지 읽었는지 (그 전에는 raw를 처리하지 않는다, 최대 30초) |
| `rawConsumed`, `stdProduced`, `unmappedMetrics`, `dlqProduced` | 기동 뒤 누계 |
| `noBirthDevices`, `noBirthReprocessRuns` | BIRTH를 못 보고 값이 온 장치로 표시해 둔 수(메모리, 장치 10,000개·1시간 한도), DBIRTH를 받고 돌린 `NO_BIRTH` 재처리 횟수 |
| `reprocessedStd`, `reprocessRuns`, `lastReprocess` | 미매핑 재처리 |
| `GET /api/latest` | 현재값 캐시. `is_historical=true`는 갱신하지 않고, 더 오래된 실시간 값도 덮지 않는다 |

**std 레코드가 보이는 모습**: `iiot.std.{site}`, key = `asset_id`, 값 = Protobuf `hd.iiot.std.v1.StdRecord`(`asset_id`, `metric_id`, `ts_ms`, `value`, `quality`, `unit`, `is_historical`, `site`, `edge_node_id`, `device_id`, `source_metric`, `contract_ver`), 헤더 `contentType`, `site`, `edgeNodeId`, `deviceId`, `contractVer`. K7에서 풀어 본 모습은 §3.7. 단위는 바인딩 → 표준 메트릭 → BIRTH `engUnit` 순.

지표 (`iiot_{component}_{대상}_{단위}`):

![C09 지표](img/kafka/hub-c09-metrics.png)

커밋은 배치의 출력이 Kafka에 모두 확인된 뒤 한다(at-least-once). 중복은 하류의 멱등 키(`asset_id`, `metric_id`, `ts_ms`)가 흡수한다.

### 8.3 C11 장치 레지스트리·섀도 (3006)

사이트 콘솔이 여전히 1차 엣지 레지스트리이고(O-09), C11은 옮겨 올 자리와 REST를 준비해 둔 상태다. 그래서 찍은 시점 `/api/edges`가 비어 있다. 변경은 인증이 필요하다.

![C11](img/kafka/hub-c11.png)

| API | 용도 |
|---|---|
| `/api/edges` (GET·POST·PUT) | 엣지 등록·조회·수정 |
| `POST /api/edges/{e}/tokens` | 1회용 등록 토큰(24시간, 해시만 저장) |
| `POST /api/certs/{serial}/revoke`, `GET /api/audit` | 인증서 폐기, 감사 |
| `GET /api/edges/{e}/shadow`, `GET /api/shadows` | 엣지 하나의 섀도 / 전체 섀도 목록 (desired·reported·`inSync`) |
| `PUT /api/edges/{e}/shadow/desired` | 섀도 desired (`scanIntervalMs`·`logLevel`만). version을 1씩 올려 `iiot.device.shadow.desired.{site}`로 낸다. reported를 받아 `inSync`·`rejected` 표시 |
| `/api/registry/…` | C20 `Registry` 인터페이스 모양의 REST (C20 이전용) |

### 8.4 C12 장치 상태 (3007)

![C12 상태](img/kafka/hub-c12-state.png)

| 상태 | 조건 |
|---|---|
| `ONLINE` | NBIRTH(엣지), DBIRTH(장치), 무수신 OFFLINE 뒤 헬스 재수신. 엣지가 `DEGRADED`로 돌아오더라도 헬스가 다시 오면 장치의 무수신 사유(`HEALTH_TIMEOUT`)는 풀린다 |
| `OFFLINE` | 현재 bdSeq의 NDEATH, 또는 헬스·생애주기 180초 무수신. 엣지가 OFFLINE이면 장치도 |
| `DEGRADED` | 헬스의 `plc_conn/*` false, `unhealthy_cnt>0`, `journal_state=CONGESTED`, `buffer_full_warn`, `uplink_mode≠S0`, `cert_days_left<7` |
| `MAINTENANCE` | `PUT /api/state/{site}/{edge}/maintenance {"on":true,"reason":"…"}` (operator). 바탕 상태는 계속 계산한다 |

찍은 시점 `WELD-EDGE-012`는 `OFFLINE`(NDEATH), `WELD-EDGE-013`과 장치는 `ONLINE`이다. `HHI-D01-P99/GEN-EDGE-001`은 6.2의 `raw-gen`이 공용 토픽(lifecycle·health)에 남긴 것으로, 사이트를 폐기해도 compact 토픽 `iiot.device.state`와 C12에는 남는다. 레코드는 `iiot.device.state`(compact, key `{site}/{E}[/{D}]`)에 상태나 사유가 바뀔 때만 나가고, 재기동 때 이 토픽으로 되살린다.

### 8.5 C14 시계열 싱크 (3008)

`iiot.std.*`를 헤더 `contentType`으로 Protobuf 또는 1차 JSON으로 읽어 `c14.std_value`에 upsert한다(키 `asset_id + metric_id + ts_ms`, 같은 키는 마지막 값). 같은 구간을 다시 읽어도 행이 늘지 않는다.

![C14 개요와 시계열](img/kafka/hub-c14.png)

- API: `GET /api/overview`, `GET /api/series?assetId=&metricId=&from=&to=&limit=`.
- `storage`가 "PostgreSQL 일반 테이블"이면 TimescaleDB를 쓰지 않는 설치다 (`HUB_DB_IMAGE=timescale/…`, `C14_TIMESCALE=true`면 hypertable).
- `consumed`·`upserted`는 기동 뒤 누계, `rows`는 테이블 전체 행 수다.

### 8.6 허브 stub — UNS·AAS (3003)

hub-services와 같이 쓸 때는 `STUB_HUB_SERVICES=true`, `STUB_C13_URL=http://c13-registry:8080`으로 띄운다. 그러면 stub의 C09·C14는 돌지 않고 `iiot.std`를 읽어 UNS 경로별 현재값과 AAS Shell만 만든다. `mode: hub-services`, `bindingSource: c13`, `stdProtobuf`(허브 C09가 쓴 Protobuf 건수)로 확인한다.

![hub-stub UNS·AAS](img/kafka/hub-stub.png)

- UNS 경로: `{기업}/{사이트}/{구역}/{라인}/{자산}/{메트릭}` (예 `hhi/ulsan-p03/hull-assembly/weld-line-2/robot-07/current`).
- AAS: Shell `urn:hhi:aas:{assetId}`, Submodel `OperationalData`, Property.
- `is_historical=true` 값은 UNS·AAS 현재값을 갱신하지 않는다.
- 두 C09(stub과 hub-services)를 같이 돌리면 `iiot.std`에 같은 값이 두 형식으로 두 번 들어간다. hub-services를 쓸 때는 반드시 `STUB_HUB_SERVICES=true`.

---

## 9. `iiot-kafka` 설치 도구

`l4-it/spec05-kafka-area/install/iiot-kafka`. `kafka-area.yaml`을 읽어 `compose/.env`를 만들고 compose 프로젝트 `iiot-kafka`를 다룬다. 무거운 Docker 작업은 공용 잠금 아래에서 부른다(`flock /tmp/iiot-docker.lock …`).

![iiot-kafka 사용법](img/kafka/cli-usage.png)

| 명령 | 하는 일 | 상태를 바꾸는가 |
|---|---|---|
| `install -f kafka-area.yaml [--apply] [--no-build]` | 설정 검사 → `.env` → `up -d`. `--apply`는 카탈로그 적용까지 | 예 |
| `render -f kafka-area.yaml` | `.env`만 만든다 | 파일만 |
| `apply` | `/api/install/apply` (카탈로그 적용, 멱등) | 예 |
| `onboard <SITE> [-o 파일]` | 사이트 온보딩(멱등) + 접속 패키지 | 예 (새 사이트일 때) |
| `check [옵션]` | 카탈로그 검사기 (`kafka-console`), 차이 있으면 1 | 아니오 |
| `testkit <명령>` | 시험 키트 (raw-gen, cmd-pub, catalog-check, jid-check) | 명령에 따라 |
| `status`, `logs [서비스]` | 컨테이너 상태, 로그 | 아니오 |
| `down [-v]` | 내린다 (`-v`: 볼륨까지) | 예 |
| `help` | 사용법 | 아니오 |

- `testkit`의 명령은 `raw-gen`, `cmd-pub`, `catalog-check`, `jid-check`다 (사용법 문구에 `jid-check`가 빠져 있던 것은 고쳤다).
- 사이트 폐기·중지 명령은 없다 (콘솔 K4 또는 API).
- 환경변수: `CONSOLE_URL`, `CONSOLE_USER`/`CONSOLE_PASSWORD`(기본 admin/admin), 설치 때 `IIOT_CATALOG_DIR_HOST`, `IIOT_KAFKA_SUBNET`, 시험용 주기(`DRIFT_INTERVAL_S` 등).

![iiot-kafka status](img/kafka/cli-status.png)

**`kafka-area.yaml` 검사 규칙**: `kind: KafkaAreaConfig`, controllers/brokers가 1/1 또는 3/3, `1 ≤ RF ≤ brokers`, `1 ≤ min.insync ≤ RF`, `auth.mode: mtls`, 부트스트랩 포트 9093, `dev.kafkaHeapMb ≤ 512`, PKI 파일(`ca.crt`, `kafka/server.*`, 콘솔 계정 3개의 인증서) 있음, 카탈로그 디렉터리에 `topics.yaml`·`acls.yaml` 있음. 평문 리스너(`dev.plaintextListener`)는 단일 노드에서만.

| `dev:` 키 | 기본 | 뜻 |
|---|---|---|
| `pkiDir` | `../../../shared/dev-pki/out` | PKI 위치 |
| `kafkaHeapMb` | 384 | 브로커 힙 |
| `consoleUiPort` | 3002 | 콘솔 화면 포트 |
| `devOverlay` | false (키가 없을 때). 저장소의 개발용 `kafka-area.yaml`·`kafka-area.3node.yaml`은 `true`로 적어 두었다 | `acls.dev.yaml` 합침. **운영은 false** (또는 키를 지운다) |
| `plaintextListener` | false | `127.0.0.1:19092` PLAINTEXT (읽기 전용 ANONYMOUS) |
| `schemaRegistry` | false | Apicurio 함께 띄움 |

- 호스트에서 9093에 붙으려면 `/etc/hosts`에 `127.0.0.1 kafka-d01.hhi.local`을 넣는다.
- `catalog/sites.yaml`은 `down -v` 뒤에도 남는다. 다시 설치하면 거기 적힌 사이트의 토픽·ACL이 `--apply`로 다시 생긴다. 깨끗이 시작하려면 지운다.

---

## 10. 문제 해결

### 10.1 계약 버전이 맞지 않을 때

| 증상 | 어디서 | 원인과 조치 |
|---|---|---|
| 사이트 콘솔 D1에서 접속 패키지를 가져올 때 "contractVer 1.1 호환 안 됨" | 사이트 콘솔 `WizardService` | 패키지의 `contractVer` **주 버전**이 사이트 스택(2.0)과 다르다. 오래된 Kafka 콘솔이 만든 패키지다. K1 "계약 버전 일치" 항목과 `kafka-area.yaml`·`topics.yaml`의 `contractVer`(2.0)를 확인하고 패키지를 다시 내보낸다 |
| 같은 단계에서 "쓰기 토픽 없음: iiot.bridge.leader.{site}", "읽기 토픽 없음: iiot.device.birth.{site}" | 사이트 콘솔, 브리지 `KafkaConnection` | v2.2 이전 패키지라 리더·birth 토픽이 없다. Kafka 콘솔에서 사이트를 다시 온보딩(멱등, 리더 토픽과 ACL 18건이 더해진다)하고 패키지를 다시 받는다 |
| 브리지 로그 "contractVer x is not compatible with 2.0" | 브리지 | 위와 같다 |
| K8 DLQ에 `E_CONTRACT_VER` (`지원하지 않는 계약 버전: 2.0`) | C09 | 엣지·브리지가 보낸 헤더 `contractVer`를 C09가 지원하지 않는다. 찍은 시점의 80건(16:27, `WELD-EDGE-012`)은 C09가 지금 버전(계약 2.0 지원)으로 다시 뜨기 직전에 들어왔고, 그 뒤로는 나오지 않는다. C09를 계약 2.0 빌드로 올린 뒤 그 구간은 `iiot.raw`(7일)에 남아 있으므로, 필요하면 C09 그룹 오프셋을 그 시각으로 되돌려 다시 처리한다 (C09를 멈춘 뒤, K6 미리 보기 → 실행) |
| K1 "계약 버전 일치" 미충족 | 콘솔 | `kafka-area.yaml`, `topics.yaml`, 계약 라이브러리 셋의 `contractVer`가 다르다 |

### 10.2 컨슈머 랙이 쌓일 때

1. K2 "컨슈머 랙 상위 5개" 또는 K10 `CONSUMER_LAG`에서 그룹을 찾는다.
2. K6에서 그룹 상태와 멤버를 본다.
   - **Stable + 멤버 있음 + 랙 증가**: 서비스가 느리다. 그 서비스의 지표(예 `iiot_c09_raw_to_std_latency_seconds`, `iiot_c14_upsert_latency_seconds`)와 로그를 본다.
   - **Empty + 멤버 0 + 랙 증가**: 서비스가 멈췄거나 더 쓰지 않는 그룹이다. 찍은 시점의 `c09-ingest-stub`은 hub-stub이 hub-services 모드(`STUB_HUB_SERVICES=true`)로 바뀌어 더 쓰지 않는 그룹이다. 콘솔에는 그룹을 지우는 기능이 없다. 다시 쓰지 않을 그룹이면 경보를 확인 처리해 두고(조건이 남아 있는 동안 경보는 계속 "발생 중"이다), 그룹 정리는 담당자 승인 아래 하고 그 내용을 기록한다 (§1.3). 랙을 없애려고 오프셋을 앞으로 옮기는 것은 "유실"로 기록되므로 권하지 않는다.
   - **`bridge-{site}` 멤버 0**: 사이트 브리지가 Kafka에 붙어 있지 않다. 사이트 콘솔 D6(브리지)과 K4 상태(중지 여부)를 본다.
3. K7 키 흐름 추적으로 특정 key의 파티션에서 어느 그룹이 뒤처졌는지 본다.
4. 재처리가 필요하면 K6 오프셋 재설정(멤버 0, 미리 보기로 다시 읽을 건수 확인).

### 10.3 그 밖의 증상

| 증상 | 확인 | 조치 |
|---|---|---|
| K4 상태 "무수신" / `SITE_SILENT` | K7 키 흐름 추적의 마지막 헬스·접속 | 사이트 콘솔에서 브리지·브로커 확인. 인증서 만료(K1)도 본다 |
| K4 상태 "대기"에서 안 바뀜 | 브리지가 패키지를 가져왔는지, 인증서 CN | CN ≠ `bridge-{site}`면 브로커가 거부한다 (`TopicAuthorizationException`) |
| `UNMAPPED_RATIO` 높음 | K8 미매핑 엣지별 | C13에 바인딩 등록 → 자동 재처리. `WELD-EDGE-013`은 바인딩이 없어 100%다 |
| K7 raw에서 이름 없이 alias만 | 행의 "BIRTH를 찾지 못해" 문구, 추적의 "최신 BIRTH 없음" | 사이트 콘솔에서 Rebirth 요청 |
| K7 추적의 seq 건너뜀이 매 행 | 엣지의 장치 수 | 장치가 여럿이면 헛표시. `jid-check`로 판정 (6장) |
| `ADMIN_ACCOUNT_USE` | K1 관리자 계정 사용 표의 주소·요청 종류 | 누가 썼는지 확인해 기록. 읽기 스크립트는 `kafka-console` 인증서로 바꾼다 |
| `CATALOG_DRIFT` | K3·K5 차이 | 직접 바꾼 것이면 `차이 적용`으로 되돌리거나 원본에 반영(24시간 안) |
| `CLUSTER_BASELINE_DRIFT` | K1 어긋남 표의 출처 | 동적이면 `원본으로 되돌리기`, 정적이면 다시 설치 |
| `CLUSTER_UNREACHABLE` (예 `NoSuchFileException: /pki/kafka-clients/kafka-console/client.crt`) | 콘솔 API의 PKI 마운트 | PKI를 만들고(`pki-init`) 콘솔 API를 다시 띄운다 |
| 콘솔 조회가 비어 있거나 502 | 카탈로그 적용 여부 | 적용 전에는 `kafka-console`에 권한이 없다. K1 `카탈로그 적용` |
| 온보딩 409 `SOURCE_READONLY` | 카탈로그 디렉터리 쓰기 권한 | `.env`의 `CATALOG_DIR`, `CONSOLE_UID/GID` |
| C09 `birthReady: false` | birth 토픽 읽기 | 30초 안에 true가 되어야 raw 처리 시작 |
| C14 `decodeErrors` 증가 | std 헤더 `contentType` | Protobuf/JSON 판별 실패. C09 버전 확인 |

---

## 부록 A. 콘솔 API 요약

| 화면 | API |
|---|---|
| 공통 | `POST /api/auth/login`, `POST /api/auth/logout`, `GET /api/auth/me`, `GET /api/topics`, `GET /api/topics/{name}` |
| K1 | `GET /api/install/check`, `POST /api/install/apply`, `GET /api/cluster/diff`, `POST /api/cluster/diff/revert`, `GET /api/cluster/info`, `GET /api/cluster/admin-use` |
| K2 | `GET /api/overview` |
| K3 | `GET /api/catalog/diff`, `POST /api/catalog/apply`, `GET /api/catalog/partitions/impact`, `POST /api/catalog/partitions`, `POST /api/catalog/partitions/accept`, `GET /api/catalog/history`, `POST /api/catalog/reload`, `GET /api/topics/usage`, `DELETE /api/topics/{name}` |
| K4 | `GET /api/sites`, `GET /api/sites/{site}`, `POST /api/sites`, `GET /api/sites/{site}/package`, `POST /api/sites/{site}/stop`, `POST /api/sites/{site}/resume`, `DELETE /api/sites/{site}`, `POST /api/sites/{site}/bridge-cert`, `GET /api/sites/followups`, `POST /api/sites/followups/{id}/done` |
| K5 | `GET /api/acls`, `GET /api/acls/diff`, `POST /api/acls/apply` |
| K6 | `GET /api/groups`, `GET /api/groups/{id}/lag`, `POST /api/groups/{id}/offsets/preview`, `POST /api/groups/{id}/offsets/reset` |
| K7 | `GET /api/records`, `GET /api/records/export`, `GET /api/trace?site=&key=` |
| K8 | `GET /api/dlq/summary`, `GET /api/unmapped/summary`, `POST /api/dlq/purge`, `POST /api/unmapped/purge`, `POST /api/edges/{site}/{edge}/retire` |
| K9 | `GET /api/schemas`, `POST /api/schemas/sync` |
| K10 | `GET /api/alerts`, `POST /api/alerts/{id}/ack`, `POST /api/alerts/evaluate`, `GET /api/audit` |

- 운영 조작(재설정·삭제·키 정리·토픽 삭제·사이트 폐기)은 사유가 없으면 400 `REASON_REQUIRED`, 확인 토큰 없이 부르면 409 `CONFIRM_REQUIRED`로 `impact`와 `confirmToken`을 돌려준다. 토큰은 같은 사용자·같은 조작·같은 조건에 한 번, 5분.
- API 문서: http://localhost:3002/api/swagger-ui (OpenAPI `/api/docs`).

## 부록 B. 감사 기록의 동작 이름

`INSTALL_APPLY`, `CATALOG_APPLY`, `ACL_APPLY`, `PARTITION_INCREASE`, `CATALOG_RELOAD`, `SITE_ONBOARD`, `SITE_STOP`, `SITE_RESUME`, `PACKAGE_EXPORT`, `RECORDS_EXPORT`, `ALERT_ACK`, `ALERT_EVALUATE`, `SCHEMA_SYNC`, `DENIED`, 실패한 `LOGIN`, `ADMIN_CREDENTIAL_USE`, `CATALOG_SOURCE_EDIT`, `CLUSTER_REVERT`, `TOPIC_DELETE`, `SITE_DECOMMISSION`, `OFFSET_RESET`, `RECORDS_PURGE_COUNTS`, `RECORDS_PURGE`, `EDGE_RETIRE`, `BRIDGE_CERT_REGISTER`, `FOLLOWUP_DONE`. `reason`에 사유, `detail`의 `before`/`after`에 변경 전후 값이 들어간다.

## 부록 C. 확인한 화면 결함과 한계

캡처하면서 본 것이다. 동작을 막는 것은 없다. "(고침)"은 2026-12-31 점검에서 고친 것이다 (단위 시험으로 확인했고 화면은 다시 찍지 않았다). 남은 것은 표 잘림(K2·K4·K7)이다 (아키텍처 §15 X30 ④).

| 위치 | 내용 |
|---|---|
| (고침) K8 미매핑 | "메트릭별" 표와 "사유" 열이 헤더 `sourceMetric`을 봐서 모두 "(메트릭 미상)"·"-"로 나오던 것 → C09의 `unmappedMetrics`·`unmappedReason` 헤더를 읽는다. 이 매뉴얼의 K8 미매핑 화면은 고치기 전 것이다 |
| K10 / 경보 규칙 | `UNMAPPED_RATIO`가 100%를 넘게 나온 기록이 있다 ("200.0% (5분, 198/99건)"). 원인은 계산 단위가 아니라 **쓰는 쪽이 둘이었던 것**이다: 허브 stub을 단독 모드로 C09 옆에 같이 띄워 같은 raw에 대해 미매핑 레코드를 stub과 C09가 각각 썼다. hub-services와 같이 쓸 때는 stub을 `STUB_HUB_SERVICES=true`로 띄운다 (8.6) |
| (고침) K10 / K1 | 경보 문구 안의 시각이 UTC로 나오던 것 → `yyyy-MM-dd HH:mm:ss KST`. 고치기 전에 생긴 경보의 문구는 그대로 UTC다 |
| K2 | 1440px 화면에서 "컨슈머 랙 상위 5개" 표의 마지막 열(랙 초)이 오른쪽에서 잘린다 |
| K4, K7 | 표가 넓어 "브리지 인증서 만료"·"추가"(K4), "수집 지연"·"형식"·"크기"(K7) 열이 가로 스크롤 뒤에 있다 |
| (고침) K4 | 목록의 토픽 기대 수가 비어 있을 때 화면이 `7`로 대신 표시하던 것 → 8 |
| (고침) K9 | Protobuf `hd.iiot.std.v1.StdRecord`가 목록에 없고 시험 벡터 파일이 스키마처럼 나오던 것 → "StdRecord (JSON)"·"StdRecord (Protobuf)"가 나오고 `schemas/test-vectors/*`는 숨긴다. 3.9의 화면은 고치기 전 것이다 |
| `iiot-kafka` | 사이트 폐기·중지 명령은 두지 않았다 (콘솔 K4 또는 API로만). 사용법의 `jid-check` 누락은 고쳤고 `iiot-kafka help`가 생겼다 |
| (고침) C14 | 각 시계열의 첫 행 `value`가 `null`로 나오던 것 → 원인은 C09가 값 없는 DBIRTH 메트릭으로 std 레코드를 만든 것이었다. 이미 적재된 null 행은 남아 있다 |

이 매뉴얼에서 보여 주지 않은 것: K3 파티션 증가·카탈로그 밖 토픽 삭제, K5 차이 적용, K1 카탈로그 적용·되돌리기, K6 재설정 실행, K8 레코드 삭제·키 정리 실행, K4 재개·브리지 인증서 등록, C13 바인딩 등록과 자동 재처리, C11 섀도·C12 점검 변경 — 운영 데이터를 바꾸므로 실행하지 않았다. 스키마 레지스트리(Apicurio)는 설치되어 있지 않아 동기화 화면은 꺼진 상태만 보인다.

## 부록 D. 캡처를 다시 찍는 법

통합 스택이 떠 있는 상태에서:

```bash
cd docs/manuals/capture
node capture-kafka.js                  # 화면(역할별)과 K7 조회·추적 — 읽기 전용
bash capture-kafka-cli.sh              # iiot-kafka CLI와 허브 서비스 curl — 읽기 전용
bash capture-kafka-cli.sh cmdpub       # WELD-EDGE-013 에 서명 명령 1건 (K7 결과용)
bash capture-kafka-cli.sh jidreal      # 실제 엣지 저널 사본 ↔ iiot.raw jid 대조
# 시험 사이트 (상태를 바꾼다. 차례대로)
node capture-kafka.js onboard          # HHI-D01-P99 추가, 접속 패키지
bash capture-kafka-cli.sh onboard rawgen jidgen
node capture-kafka.js stop             # 중지
#   5분 뒤 (raw 무유입)
node capture-kafka.js decom            # 폐기 (승인자 이름 필요 → 스크립트가 ops-lead 를 넣는다)
cd ../tools && node md2pdf.js ../kafka-manual.md ../pdf/kafka-manual.pdf
```

- `capture-kafka.js`는 1440×900 창으로 찍고, 안쪽 스크롤 영역(본문·서랍·대화상자)이 다 보이도록 창 높이를 늘린다. 시험 사이트 단계는 `TEST_SITE`(기본 `HHI-D01-P99`) 행의 버튼만 누르고, 운영 사이트를 주면 거부한다.
- 이미지: `docs/manuals/img/kafka/*.png`. 터미널 캡처는 `tools/term2png.js`, PDF는 `tools/md2pdf.js`.
