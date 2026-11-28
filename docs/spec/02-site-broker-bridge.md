# ② 사이트 브로커 · 사이트 브리지 개발 스펙

> L3.5 산업용 DMZ에 놓이는 컴포넌트. 메시지 형식은 [04-contracts.md](04-contracts.md)를 따른다.
> MVP는 사이트 1개(`HHI-D01-P03`)를 기본으로 하되, 모든 설정은 사이트 코드로 매개변수화한다.

## 1. C06 사이트 브로커 (`site/broker`)

### 1.1 구성

| 항목 | 값 |
|---|---|
| 제품 | EMQX 5.8.x 단일 노드 (`emqx/emqx:5.8.x`) |
| 리스너 | `ssl:default` 8883/TCP, mTLS (`verify = verify_peer`, `fail_if_no_peer_cert = true`) |
| 기타 리스너 | 1883 TCP **비활성**, WebSocket 비활성 |
| 관리 API | 18083 (dmz 네트워크 내부에서만, site-admin만 접근) — API Key 부트스트랩 파일 사용 |
| 서버 인증서 | 허브에서 발급한 BROKER_SERVER 인증서 (SAN `DNS:mqtt.p03.local`) |
| 클라이언트 ID | 인증서 CN으로 강제: `mqtt.peer_cert_as_clientid = cn`, `mqtt.peer_cert_as_username = cn` |
| keepalive | 30초 (서버 최대 허용 60초) |
| 세션 | 엣지·브리지 모두 `cleanStart=false`, `sessionExpiry=300s` |
| 최대 메시지 크기 | 256KB |
| retain | 활성. 대상: `spBv1.0/STATE/#` (그 외 retain 메시지는 ACL로 차단할 수 없으므로 클라이언트 규칙으로 관리, 콘솔에서 감시) |
| 네트워크 | `edge-uplink`(엣지 C03 접속용), `dmz`(브리지·site-admin) |

### 1.2 인증

- 클라이언트 인증서는 dev CA가 서명한 것만 허용.
- CN 형식으로 주체 유형을 구분한다.

| 주체 | CN | 비고 |
|---|---|---|
| 엣지 C03 | `{E}` (예: `WELD-EDGE-012`) | 정규식 `^[A-Z0-9-]{1,32}$` |
| 브리지 C07 | `bridge-{G}` | 사이트당 1개 ID. 2차 standby도 같은 ID |
| 사이트 콘솔 모니터 | `site-admin-{G}` | 구독 전용 |

- 폐기: MVP는 CRL/OCSP 없음. 사이트 콘솔에서 클라이언트 강제 종료 + 허브에서 인증서 폐기 표시. (2차: EMQX CRL 설정)

### 1.3 ACL (`acl.conf`, 사이트별로 생성)

순서대로 평가, 첫 매칭 적용, 기본 거부(`authorization.no_match = deny`).

| # | 주체 | 동작 | 토픽 | 결과 |
|---|---|---|---|---|
| 1 | 모두 | pub/sub | `spBv1.0/+/DCMD/#` | **deny** (G4 우회 경로 차단) |
| 2 | `bridge-{G}` | sub | `spBv1.0/{G}/#`, `iiot/v1/{G}/+/cmd/ack`, `iiot/v1/{G}/+/shadow/reported` | allow |
| 3 | `bridge-{G}` | pub | `spBv1.0/STATE/bridge-{G}`, `spBv1.0/{G}/NCMD/+`, `iiot/v1/{G}/+/cmd/req`, `iiot/v1/{G}/+/shadow/desired` | allow |
| 4 | 엣지 | pub | `spBv1.0/{G}/NBIRTH/${username}`, `spBv1.0/{G}/NDEATH/${username}`, `spBv1.0/{G}/NDATA/${username}`, `spBv1.0/{G}/DBIRTH/${username}/+`, `spBv1.0/{G}/DDEATH/${username}/+`, `spBv1.0/{G}/DDATA/${username}/+` | allow |
| 5 | 엣지 | pub | `iiot/v1/{G}/${username}/cmd/ack`, `iiot/v1/{G}/${username}/shadow/reported` | allow |
| 6 | 엣지 | sub | `spBv1.0/STATE/bridge-{G}`, `spBv1.0/{G}/NCMD/${username}`, `iiot/v1/{G}/${username}/cmd/req`, `iiot/v1/{G}/${username}/shadow/desired` | allow |
| 7 | `site-admin-{G}` | sub | `spBv1.0/{G}/#`, `spBv1.0/STATE/#`, `iiot/v1/{G}/#` | allow |
| 8 | `site-admin-{G}` | pub | `#` | deny |
| 9 | 그 외 | 모두 | `#` | deny |

- `#`, `spBv1.0/#` 같은 전체 구독은 어떤 allow 규칙에도 매칭되지 않으므로 기본 거부된다.
- `deploy/compose`에서 템플릿(`acl.conf.tmpl`)의 `{G}`를 치환해 생성한다.
- 엣지 규칙은 `${username}` = 인증서 CN이므로 **엣지는 자기 `{E}` 토픽만** 쓰고 읽는다.
- `{G}` 검증은 사이트별 브로커 + ACL 리터럴로 한다. (컨셉의 SAN 기반 `{G}` ACL은 EMQX 5.8 기능 확인 후 2차)

### 1.4 Will · retain 규칙 (클라이언트가 설정, 브로커는 수행)

| 클라이언트 | Will 토픽 | 페이로드 | QoS / retain |
|---|---|---|---|
| C07 | `spBv1.0/STATE/bridge-{G}` | `{"online":false,"timestamp":<ms>}` | 1 / true |
| C03 | `spBv1.0/{G}/NDEATH/{E}` | Sparkplug NDEATH (bdSeq) | 1 / false |

## 2. C07 사이트 브리지 (`site/bridge`)

### 2.1 개요

Sparkplug **Primary Host**로서 MQTT ↔ Kafka를 양방향 중계한다. 두 연결(브로커, Kafka) 모두 브리지가 연다. 페이로드는 변환하지 않는다.

| 항목 | 값 |
|---|---|
| 기술 | Java 21, Spring Boot 3, HiveMQ MQTT Client, Spring Kafka, Eclipse Tahu(seq·bdSeq 확인용 디코드만) |
| 네트워크 | `dmz` + `it` (F4 재현) |
| 인스턴스 | MVP 1개. `LeaderElector` 인터페이스 뒤에 두고 MVP 구현은 항상 리더(`AlwaysLeader`) |
| 설정 | `BRIDGE_SITE`, `BRIDGE_MQTT_URL`, `BRIDGE_KAFKA_BOOTSTRAP`, 인증서 경로. host_id = `bridge-{site}` |
| 포트 | 8081 — Admin API, `/actuator/health`, `/actuator/prometheus` (dmz 내부) |

### 2.2 기동 순서 (컨셉 ①)

1. Kafka 프로듀서 생성, 메타데이터 조회로 연결 확인 (`iiot.raw.{site}` 존재 여부 검증, 없으면 기동 실패 + 로그)
2. MQTT CONNECT (mTLS, clientId=`bridge-{G}`, Will=STATE offline retain)
3. SUBSCRIBE: `spBv1.0/{G}/#` (QoS 1), `iiot/v1/{G}/+/cmd/ack` (QoS 1), `iiot/v1/{G}/+/shadow/reported` (QoS 1)
4. PUBLISH `spBv1.0/STATE/bridge-{G}` = `{"online":true,"timestamp":<ms>}` QoS 1 retain
5. 하향 Kafka 컨슈머 시작 (`bridge-{site}` 그룹)

종료(graceful) 시: 컨슈머 정지 → STATE offline 발행 → DISCONNECT.
Kafka 연결이 끊기면 MQTT 수신 메시지를 내부 큐(최대 10,000건)에 보관하고, 큐가 차면 **STATE offline을 발행해 엣지 버퍼링을 유도**한다. Kafka가 회복되면 STATE online 재발행.

### 2.3 상향 라우팅

| MQTT 입력 | Kafka 출력 | key |
|---|---|---|
| `spBv1.0/{G}/DBIRTH/{E}/{D}` | `iiot.raw.{site}` **및** `iiot.device.lifecycle` | raw: `{E}/{D}`, lifecycle: `{site}/{E}` |
| `spBv1.0/{G}/DDATA/{E}/{D}` | `iiot.raw.{site}` | `{E}/{D}` |
| `spBv1.0/{G}/NBIRTH/{E}` | `iiot.device.lifecycle` (+ `iiot.raw.{site}`, key `{E}`) | `{site}/{E}` |
| `spBv1.0/{G}/NDEATH/{E}`, `DDEATH/{E}/{D}` | `iiot.device.lifecycle` | `{site}/{E}` |
| `spBv1.0/{G}/NDATA/{E}` | `iiot.device.health` | `{site}/{E}` |
| `iiot/v1/{G}/{E}/cmd/ack` | `iiot.cmd.result` | 페이로드의 `commandId` |
| `iiot/v1/{G}/{E}/shadow/reported` | (2차) 수신 시 카운트만 | — |
| `spBv1.0/STATE/#`, 자기 NCMD | 무시 | — |

모든 레코드에 Kafka 헤더(04 문서 §4)를 붙인다: `site`, `groupId`, `edgeNodeId`, `deviceId`, `msgType`, `seq`, `bdSeq`, `brokerRecvTs`, `bridgeId`, `contractVer`.

**전달 보장**: MQTT QoS 1 메시지는 Kafka produce가 성공(ack)한 뒤 PUBACK한다(HiveMQ 클라이언트 manual acknowledgement). QoS 0(DDATA)은 유실 가능하며 seq 감시로 보완한다.

### 2.4 seq 검증 · Rebirth (컨셉 ③)

엣지별 상태 `EdgeSession { bdSeq, lastSeq, birthReceived, devices(Set), lastMsgTs, gapCount, rebirthCount }`를 메모리에 유지한다.

| 조건 | 동작 |
|---|---|
| NBIRTH 수신 | 세션 초기화, `lastSeq = NBIRTH.seq`(0), `bdSeq` 기록 |
| NBIRTH 없이 DATA/DBIRTH 수신 (브리지 재기동 직후 포함) | Rebirth 요청 |
| `seq != (lastSeq + 1) % 256` | `gapCount++`, Rebirth 요청, 그래도 해당 메시지는 Kafka로 중계 (seq 헤더로 하류에서 판단) |
| NDEATH의 bdSeq ≠ 세션 bdSeq | 세션 유지 (늦게 도착한 이전 Will), lifecycle에는 중계 |

Rebirth 요청: `spBv1.0/{G}/NCMD/{E}`에 메트릭 `Node Control/Rebirth = true` (Sparkplug B 페이로드, QoS 0).
같은 엣지에 대한 Rebirth는 **10초에 1회**로 제한한다(폭주 방지). 요청 이력은 Admin API로 노출.

`is_historical=true` 메시지도 seq 검증 대상이다(C03는 재전송 시 새 seq를 매긴다, 03 문서 §3.6).

### 2.5 하향 라우팅 (컨셉 ⑤)

| Kafka 입력 | MQTT 출력 | QoS / retain |
|---|---|---|
| `iiot.cmd.request.{site}` (헤더 `edgeNodeId` 필수) | `iiot/v1/{G}/{edgeNodeId}/cmd/req` | 1 / false |
| `iiot.device.shadow.desired.{site}` | (2차) `iiot/v1/{G}/{E}/shadow/desired` | 1 / true |

- 레코드 값(JWS compact 문자열)을 **바이트 그대로** 발행한다. 브리지는 서명을 검증·생성·수정하지 않는다.
- `edgeNodeId` 헤더가 없거나 ID 규칙 위반이면 발행하지 않고 오류 카운터 증가 + 로그 (DLQ 없음, 허브가 NO_ACK로 감지).
- 오프셋 커밋은 MQTT PUBACK 수신 후 (at-least-once). 중복은 엣지가 `commandId`로 거른다.
- 컨슈머 설정: `enable.auto.commit=false`, `max.poll.records=100`, `auto.offset.reset=latest`(오래된 명령은 어차피 TTL 만료).

### 2.6 Admin API (사이트 콘솔용, prefix `/api/bridge`)

| 메서드 | 경로 | 설명 |
|---|---|---|
| GET | `/status` | 리더 여부, MQTT 연결 상태, Kafka 연결 상태, 마지막 STATE 발행 값·시각, 내부 큐 적재량, 기동 시각 |
| GET | `/edges` | EdgeSession 목록 (bdSeq, lastSeq, 장치 수, 마지막 수신, gap 수, rebirth 수, 최근 1분 msg/s) |
| GET | `/edges/{E}` | 세션 상세 + 장치 목록 + 최근 이벤트 50건 |
| POST | `/edges/{E}/rebirth` | 수동 Rebirth 요청 (10초 제한 적용) |
| GET | `/routes/stats` | 라우팅 규칙별 누적·최근 1분 건수, 실패 건수 |
| GET | `/downlink/stats` | 하향 컨슈머 lag, 발행 건수, 오류 건수 |
| GET | `/events` (SSE) | gap 감지, rebirth 요청, STATE 변경, Kafka 오류 이벤트 스트림 |
| POST | `/state/republish` | STATE online 재발행 (운영자 복구용) |

인증: site-admin만 호출하도록 dmz 내부 네트워크 + 공유 토큰(`X-Admin-Token`) (MVP).

### 2.7 지표 (`/actuator/prometheus`)

`bridge_mqtt_in_total{msgType}`, `bridge_kafka_out_total{topic}`, `bridge_kafka_errors_total`, `bridge_seq_gap_total{edge}`, `bridge_rebirth_requests_total{edge}`, `bridge_downlink_published_total`, `bridge_internal_queue_size`, `bridge_state_online` (0/1).

## 3. 사이트 콘솔

DMZ 운영자용. 브리지가 죽어도 브로커를 진단할 수 있도록 **브리지와 별도 서비스**로 둔다.

### 3.1 site-admin 백엔드 (`site/site-admin`)

| 항목 | 값 |
|---|---|
| 기술 | Java 21, Spring Boot 3 |
| 포트 | 8090 (콘솔 정적 파일 + `/api` 서빙) |
| 연동 | ① EMQX REST API `http://site-broker:18083/api/v5` (API Key) ② 브리지 Admin API `http://bridge:8081/api/bridge` ③ 자체 MQTT 모니터 클라이언트 (`site-admin-{G}` 인증서, 구독 전용) |

**자체 API (prefix `/api/site`)**

| 영역 | 엔드포인트 | 출처 |
|---|---|---|
| 개요 | `GET /overview` | EMQX `/nodes`, `/stats`, `/metrics` + 브리지 `/status` + 모니터가 본 STATE retained 값 |
| 클라이언트 | `GET /clients?type=edge\|bridge\|admin`, `GET /clients/{id}` | EMQX `/clients` (CN 형식으로 type 분류, 인증서 정보·IP·접속 시각·keepalive·inflight) |
| 클라이언트 | `DELETE /clients/{id}` | EMQX kick (강제 종료) |
| 구독 | `GET /subscriptions?clientId=` | EMQX `/subscriptions` |
| retain | `GET /retained`, `DELETE /retained?topic=` | EMQX `/mqtt/retainer/messages` — STATE 확인, 잘못된 retain 정리 |
| ACL | `GET /acl` | 적용 중인 acl.conf 내용 (읽기 전용) + 최근 ACL 거부 이벤트(EMQX `authorization.deny` 지표·로그) |
| 엣지 | `GET /edges` | EMQX 연결 정보 + 브리지 EdgeSession을 `{E}`로 조인 |
| 엣지 | `POST /edges/{E}/rebirth` | 브리지로 전달 |
| 브리지 | `GET /bridge/status`, `/bridge/routes`, `/bridge/downlink` | 브리지 API 프록시 |
| 메시지 추적 | `GET /trace?filter=spBv1.0/{G}/DDATA/WELD-EDGE-012/#` (SSE) | 모니터 클라이언트가 필터 구독 → Sparkplug 디코드해 전송. 필터는 `{G}` 범위로 제한, 동시 세션 5개 |
| 이벤트 | `GET /events` (SSE) | 브리지 이벤트 + 클라이언트 접속/해제(EMQX 시스템 토픽 대신 주기 폴링 비교) |

### 3.2 사이트 콘솔 화면 (`consoles/site-console`)

| # | 화면 | 주요 내용 | 주요 동작 |
|---|---|---|---|
| S1 | 대시보드 | 브로커 노드 상태·가동 시간, 접속 수(엣지/브리지/기타), msg in/out/s 추이, 드롭 수, **Primary Host STATE**(online/offline, 시각), 브리지 상태(MQTT·Kafka 연결, 내부 큐), 최근 이벤트 | — |
| S2 | 엣지 | 엣지 테이블: 접속 여부, 인증서 CN, IP, 접속 시각, bdSeq, lastSeq, gap 수, rebirth 수, msg/s, 마지막 수신. 행 상세: 구독 목록, 장치 목록, 최근 이벤트 | 수동 Rebirth, 강제 종료 |
| S3 | 클라이언트·구독 | 전체 MQTT 클라이언트 목록(유형 필터), 구독 테이블 | 강제 종료 |
| S4 | 브리지 | 상태 카드, 라우팅 규칙 표(컨셉 라우팅 규칙과 동일 구조) + 규칙별 건수, 하향 컨슈머 lag·발행·오류, seq gap / rebirth 로그 | STATE 재발행 |
| S5 | 메시지 추적 | 토픽 필터 입력(엣지·메시지 유형 선택 도우미), 실시간 목록(시각, 토픽, seq, 크기), 상세 패널에 Sparkplug 디코드(메트릭·alias·값·is_historical) 또는 JSON(cmd/ack). cmd/req는 JWS 헤더·클레임만 디코드 표시(서명 검증 안 함) | 시작/정지, 일시정지, 최대 500건 유지 |
| S6 | retain · ACL | retain 메시지 목록(STATE 등), ACL 규칙 표, 최근 ACL 거부 | 잘못된 retain 삭제 (ADMIN) |

인증: MVP는 site-admin 세션 로그인 (VIEWER / OPERATOR / ADMIN, 허브와 같은 역할 체계). Rebirth·강제 종료는 OPERATOR, retain 삭제·STATE 재발행은 ADMIN.

## 4. 수용 기준 (②)

- [ ] 브리지 기동 시 `spBv1.0/STATE/bridge-{G}`에 online이 retain되고 S1·S6에서 확인된다.
- [ ] 브리지 컨테이너를 강제 종료(`docker kill`)하면 STATE가 offline으로 바뀐다(Will). S1에 반영된다.
- [ ] 엣지 인증서로 다른 `{E}` 토픽에 발행하면 브로커가 거부하고 S6 ACL 거부 목록에 나타난다.
- [ ] `spBv1.0/{G}/DCMD/#` 발행·구독은 브리지를 포함한 모든 주체에서 거부된다.
- [ ] 인증서 없이 또는 다른 CA 인증서로 8883 접속 시 TLS 단계에서 거부된다. 1883 포트는 열려 있지 않다.
- [ ] 엣지가 seq를 건너뛰면(테스트 모드) 10초 내 NCMD Rebirth가 발행되고 S2·S4에 gap·rebirth 수가 증가한다.
- [ ] S2에서 수동 Rebirth를 누르면 해당 엣지가 NBIRTH·DBIRTH를 재발행한다.
- [ ] 라우팅 표의 모든 입력이 지정된 Kafka 토픽·key·헤더로 나온다(통합 테스트).
- [ ] Kafka를 중지하면 내부 큐가 차고, 상한 도달 시 STATE offline → 엣지 버퍼링. Kafka 복구 시 STATE online → 재전송 데이터가 손실 없이 Kafka에 들어간다.
- [ ] 브리지가 다운된 상태에서도 사이트 콘솔 S1·S3·S5가 동작한다.
