# 스펙 03. 엣지 런타임 (C01–C05, 업링크 저널)

기준 문서: `docs/specs-v2.3/iiot-implementation-spec.md`(구현 사양서 v2.4) §5·§2.2–§2.4·§2.7–§2.8 (IF-1, IF-2, IF-3, IF-6, IF-7), `docs/specs-v2.3/iiot-platform-architecture.md`(아키텍처 v2.5) §6·§9·§11.5, `build-support/CONVENTIONS.md`. 이력: `docs/specs-v1.0/iiot-spec-03-edge-runtime-v1.0.md`, `iiot-spec-00-interface-contract-v1.0.md`.
v2.2 추가: `docs/specs-v2.2/iiot-implementation-spec.md` B05(드라이버 팩)·B14 (8)(상태 파일), `docs/specs-v2.2/INTERFACES-v2.2.md` §1·§2.
v2.3 (B16, 계약 **2.0**): `docs/specs-v2.2/B16-collector-generalization.md`, `docs/specs-v2.2/INTERFACES-v2.3.md`. 수집 드라이버는 읽기 전용(수집 SPI `"2"`),
PLC 쓰기는 C04 안의 명령 링크 팩만 한다. 설정은 `iiot/v2` 정규형(태그 `addr`·`params`, 장치 `endpoint`·`params`)뿐이고 팩 고유 검사는 팩의 `schema/connector.schema.json`이 한다.

설비 값을 읽어 Sparkplug B로 사이트 브로커에 올리고, 검증된 명령만 설비에 쓴다. 산출물은 컨테이너 이미지 5종(`iiot/collector-host` 3.0.0, `iiot/cmd-agent` 3.0.0 포함), 공식 수집 드라이버 팩 2.0.0(`opcua`·`modbus`·`lora`·`demo`), 공식 명령 링크 팩 2.0.0(`opcua`·`modbus`·`demo`, `cmdlinks/`), 드라이버 SDK, 공통 배포 번들 3.1.0이다.

점검 2026-12-31 반영 (`docs/specs-v2.3/AUDIT-2026-12-31.md`): 번들 **3.1.0**(`minAgentVer 2.1.0`) — 로컬 버스 계정 파일을 번들에서 없애고 C15가 엣지마다 만든다(A-02, S3-41), 죽은 수집 서비스의 `conn(true)`가 남지 않는다(B-03), 명령 핸드셰이크 결과가 뒤바뀌지 않는다(A-05), `journal.commitMs`가 업링크에 전달된다(B-05).

## 1. 구성

```
spec03-edge-runtime/
  settings.gradle.kts, build.gradle.kts   Gradle 빌드 (계약 라이브러리는 includeBuild)
  edge-common/     서비스 공용: LocalBus(로컬 버스 클라이언트), ConnectorFiles(커넥터 설정 읽기), ModbusCodec, InternalApi, CollectorApi,
                   driver/(DriverLoader 격리 로더, DeviceContext v2 장치 → 수집 SPI 2)
  localbus/        C02 로컬 버스 이미지 (Mosquitto 설정, ACL, localbus-render 계정·ACL 생성, SIGHUP 재적재 entrypoint)
  collector-host/  C01 수집 호스트 (이미지 iiot/collector-host 3.0.0). 프로토콜 코드 없음, 읽기 전용: 수집 SPI "2" 팩 하나를 격리 클래스 로더로 올린다
  drivers/         공식 수집 드라이버 팩 2.0.0: opcua, modbus, lora → 각각 build/driver/driver.tar.gz (schema/connector.schema.json 포함)
  cmdlinks/, cmdlink-sdk/  공식 명령 링크 팩 opcua·modbus·demo와 cmdlink-tck (B16-4, C04 담당 절 참조)
  driver-sdk/      드라이버 SDK: example-driver(예제 "demo"), driver-tck(적합성 시험), driver-pack.gradle.kts(포장), pack.sh(Gradle 없이 포장)
  uplink/          C03 업링크 에이전트 + 업링크 저널 (journal/, UplinkEngine 상태 기계)
  cmd-agent/       C04 명령 에이전트 3.0.0 (G4Verifier, 명령 링크 적재·프로토콜 중립 핸드셰이크는 cmdlink-sdk/cmdlink-host, History). 프로토콜 코드 없음
  cmdlinks/        명령 링크 팩 opcua·modbus·demo (B16-4, C04만 올린다)
  cmdlink-sdk/     명령 링크 SDK: cmdlink-host(로더·핸드셰이크), cmdlink-tck, cmdlink-pack.gradle.kts, pack.sh — 안내서 docs/guides/cmdlink-developer-guide.md
  health-agent/    C05 헬스·섀도 에이전트 (SysBuilder, ShadowPolicy)
  testkit/         시험 키트: 사이트 스텁, 명령 시험 서명기, 저널 검사기, 번들 정책 검사, 가짜 PLC
    site-broker/   사이트 스텁 브로커(Mosquitto mTLS) 설정과 ACL
  docker/          edge-java.Dockerfile(서비스 이미지, test·driver-packs·cmdlink-packs 단계), entrypoint.sh(쓰기 디렉터리 소유권 → uid 1001)
  bundle/          공통 배포 번들 원본: bundle.yaml(3.1.0), compose.yaml(정적 4개), config/(driver-service.tmpl.yaml, cmd-links.tmpl.yaml, driver-denylist.yaml), trust/, ci/build-bundle.sh. 로컬 버스 계정 파일은 없다
  dev/             개발 모드: compose.dev.yaml, .env.example(가짜 PLC)·.env.sim.example(시뮬레이터), 커넥터 설정 예, 개발용 로컬 버스 계정(render/localbus), up.sh, smoke.sh
```

| 서비스 | 이미지 | 프로파일 | 모듈 | 하는 일 |
|---|---|---|---|---|
| `localbus` | `iiot/mosquitto:dev` | `core` | `localbus/` | 1883, 서비스별 계정(c03·c04·c05) + 드라이버 계정(`c01-{name}`). 계정 비밀번호는 모두 C15가 엣지마다 만들어 `render/localbus/credentials`에 쓴다(공용 `c01`·번들 고정 비밀번호 없음, 3.1.0). 스펙 00 §4 표대로 ACL, 영속, 큐 10,000 |
| `uplink` | `iiot/uplink-agent:dev` | `core` | `uplink` | 인증서 SAN에서 ID → 로컬 버스 구독(PUBACK은 커밋 뒤) → 저널(jid·행 상태) → Sparkplug 전송 (LIVE·HOLD·REPLAY·CONGESTED, B02 data/ack) |
| `health` | `iiot/health-agent:dev` | `core` | `health-agent` | 60초마다 `local/v1/sys`, 섀도 desired 적용·reported 발행, 5초마다 상태 파일 `edge-status.json`, 응답 없는 수집 서비스의 장치 `conn(false)` 대신 내기 |
| `cmd` | `iiot/cmd-agent:dev` | `cmd` | `cmd-agent` | G4 검증 1–7, `CMD_LINKS`의 명령 링크 팩으로 프로토콜 중립 핸드셰이크, HB_EDGE, 재읽기, 이력 24시간 (v2.3, B16-4) |
| `collector-{name}` | `iiot/collector-host:dev` + 드라이버 팩 | (번들 밖) | `collector-host`, `drivers/{name}` | 드라이버 팩마다 하나. 운영은 C15가 `config/driver-service.tmpl.yaml`로 만든다. birth → conn → raw(변경분). 읽기 전용 (B16) |
| (시험 키트) | `iiot/edge-testkit:dev` | — | `testkit` | 개발 환경 전용 |

모든 Java 서비스는 컨테이너 안 8080에서 `/actuator/health`(준비 전 503)와 `/actuator/prometheus`를 제공한다.

### 동작 요약

- **C01 (v2.2 B05, v2.3 B16)**: 수집 호스트 3.0.0이 `COLLECTOR_DRIVER_DIR`(`/opt/iiot/driver`)의 `driver.yaml`을 검사(apiVersion `iiot/v2`, 이름, spiVersion `"2"`, minHostVer ≤ 3.0.0, native, 자원 상한 — 실패하면 기동하지 않는다. SPI 1 팩은 팩토리 단계에서도 거부)하고 `lib/*.jar`를 전용 `URLClassLoader`(부모 = SPI + JDK만 보이는 필터 로더)로 올려 `ServiceLoader<CollectorDriverFactory>`로 이름이 같은 팩토리 하나를 찾는다. 호스트는 로컬 버스 토픽·계약 JSON, 주기·백오프, 변경분 판정, 값 타입 변환을 맡고 드라이버는 프로토콜만 다룬다(`poll()` 또는 `subscribe(sink)`). 드라이버 예외(LinkageError 포함)는 그 장치의 재연결로만 처리한다. 장치 설정은 v2 `Device`를 그대로 `DriverContext(deviceId, endpoint, scanIntervalMs, params, tags[tag,type,engUnit,addr,params])`로 넘긴다(명령 영역은 넘기지 않는다). 커넥터 파일에 1.x 필드·알 수 없는 필드가 있으면 계약 구조 검사로 그 파일을 건너뛰고 경고한다. 로컬 버스에는 raw·birth·conn만 발행하고 아무것도 구독하지 않는다. 아래 동작은 공식 팩 3종이 그대로 옮겨 온 것이다.
- **C01 (공통)**: 커넥터 설정 디렉터리에서 자기 드라이버(`COLLECTOR_DRIVER`)의 장치만 골라 장치마다 전용 스레드로 수집한다. 기동·재연결 때 `birth` → `conn(true)`, 주기마다 변경된 태그만 `raw` 1건, 끊기면 `conn(false, reason)` 뒤 1초–30초 지수 백오프. 수집 호스트가 내려갈 때(SIGTERM)는 종료 훅이 수집 스레드를 기다리지 않고 모든 장치의 retained `conn(false, "collector stopped")`를 내고 브로커가 받을 때까지(최대 3초) 기다린 뒤 버스를 닫는다 (점검 B-03. 계정 하나에 Will은 하나라 장치별 Will은 쓰지 못한다). `ts`는 엣지 수신 시각이다. OPC UA는 구독(samplingInterval = scanIntervalMs), Modbus는 폴링(연속 주소 묶음), LoRa는 LNS 브로커 구독(devEUI 대문자 = device_id, 등록된 devEUI만, `ts` = LNS 수신 시각, `rssi`·`snr`·`battery` 태그, 기대 주기 × 3 무수신이면 `conn(false)`).
- **C03**: 로컬 버스에서 받은 raw·birth·conn·sys를 모두 저널에 쓴 뒤 상태에 따라 보낸다. 명령·ACK·섀도는 저널을 거치지 않는다. 업링크 신뢰성(B02, v2.2)은 아래 "C03 업링크 신뢰성 (B02)" 참고.
  - 저널: `/var/lib/iiot/buffer/seg-YYYYMMDDHH.db`(UTC 1시간에 1개) + `cursor.db`(meta: jid 예약, bdSeq, 장치 정의, 누적 유실 수). WAL, synchronous NORMAL, `journal.commitMs`(`IIOT_JOURNAL_COMMIT_MS`, 기본 1,000ms, 하한 100) 또는 500건마다(그리고 로컬 버스 PUBACK 대기 50건 또는 commitMs ÷ 10 = 기본 100ms마다) 커밋, `retainHours` 보존, 파티션 95%(또는 개발용 `UPLINK_JOURNAL_MAX_BYTES`)를 넘으면 오래된 세그먼트부터 삭제하고 `buffer_dropped_total` 증가, 90%면 `buffer_full_warn`.
  - LIVE: 쓰고 바로 전송. HOLD(연결 끊김·STATE offline): 쓰기만. REPLAY(복귀): NBIRTH·DBIRTH → 미송신 행을 `is_historical=true`(tier `backfill`)로 제한 속도 전송, 새 기록은 바로. CONGESTED(ack 방식에서 혼잡 단계 S1 이상 또는 송신 윈도우 포화): 실시간은 1/N 샘플만.
  - Sparkplug: NBIRTH(seq 0, bdSeq, `Node Control/Rebirth`, `_sys/*` 정의) → DBIRTH(alias, engUnit, Quality) → DDATA(alias만, 256KB 초과 시 분할) → DDEATH. NCMD Rebirth면 전부 재발행. client id `edge-{E}`, Will = NDEATH(QoS 1), 재접속 1–60초 + 지터 ±20%.
- **C04**: `RECEIVED` → G4(1 서명·kid, 2 대상, 3 만료, 4 중복, 5 로컬 스위치, 6 화이트리스트, 7 precondition) → 스펙 00 §3.3 핸드셰이크(ACK·NAK 2초. 앞 요청의 ACK·NAK·DONE이 `CMD_REQ=0` 뒤 2초 안에 내려가지 않으면 아무것도 쓰지 않고 `E_PLC_TIMEOUT`, `CMD_REQ` 내림 실패는 이미 정해진 결과를 바꾸지 않는다 — 점검 A-05) → `EXECUTED` → 대상 태그 재읽기 → `VERIFIED` 또는 `E_READBACK`. 장치마다 직렬 실행기라 한 번에 한 명령만 실행하고, 기다리다 TTL이 지나면 `EXPIRED`. `HB_EDGE`는 장치마다 1초에 한 번.
  - (v2.3에서 제거) 수집 호스트의 쓰기 대행(`WriteProxy`, `COLLECTOR_ALLOW_WRITE`, `cmd/write`·`cmd/result`·`cmd/alive`)은 없앴다 (B16-4. v2.2의 쓰기 대행 흐름은 `docs/specs-v2.2/`에 기록으로 남아 있다). C04의 명령 링크 경로는 아래 "C04 명령 링크 (B16-4)" 절을 본다.
- **C05**: `/run/iiot/host-metrics.json`(C15) + C03 저널 지표 + `local/v1/conn` + C01 오류 수·수집 시각 + C04 스위치 상태를 모아 `local/v1/sys`로 낸다. 섀도는 `scanIntervalMs`와 `logLevel`만 적용하고 나머지 키는 `NOT_ALLOWED`로 보고한다.
  - **죽은 수집 서비스 (점검 B-03)**: 상태 주기(5초)마다 드라이버별 `collector-{name}`의 `/internal/stats`를 읽는다. 한 드라이버가 **3회 연속(15초)** 답하지 않으면 커넥터 설정에서 그 드라이버가 맡은 장치(태그가 있는 것) 모두에 retained `conn(false, "collector unreachable")`를 한 번 낸다 (C05 계정에 `local/v1/conn/+` 쓰기). SIGKILL·OOM처럼 수집 호스트의 종료 훅이 돌지 못한 경우를 덮는다. 수집 서비스가 다시 답하면 대신 내기를 멈춘다: 다시 뜬 수집 서비스가 스스로 낸 `conn`이 있으면 아무것도 내지 않고, 죽지 않고 응답만 끊겼던 경우(버스에 C05가 낸 값이 그대로 남음)에만 응답의 장치 상태로 되돌린다. `connector: vendor` 장치와 `HEALTH_COLLECTOR_URLS`로 더한 주소는 대상이 아니다. 로컬 버스가 끊겨 있으면 세지 않는다. `/actuator/health` 상세 `collectorsUnreachable`에 지금 대신 내리고 있는 드라이버가 나온다 (`CollectorWatch`).
  - v2.2: 수집기는 커넥터 파일들의 `connector` 값마다 `http://collector-{connector}:8080`. `_sys/connector_ver`는 `{name}@{version}` 쉼표 목록(이름순), `_sys/last_local_op`는 `host-metrics.json`의 `lastLocalOp`(문자열이 아니면 JSON 문자열).
  - 상태 파일 (B14 (8), INTERFACES §2): 5초마다 `/run/iiot/status/edge-status.json`(계약 `EdgeStatus`)을 임시 파일 → rename으로 쓴다. 업링크는 `/internal/stats` + `/api/uplink/status`(edgeNodeId, connected, hostOnline)를 JSON으로 읽어 B02 필드(`uplinkMode`, `journalUnacked`, `journalCompleteUntilTs`, `sentPerSec`, `lastSentTs`, `backlogRows`/`journalUnsent`)가 있으면 채우고 없으면 기본값. 명령은 C04 `/internal/stats`의 `last`.

### C03 업링크 신뢰성 (B02, 계약 1.1에서 도입·2.0 유지)

아키텍처 §9.4의 "권고"를 결정으로 채택했다: 시간 세그먼트는 유지하고 행 id를 `jid`로 쓴다, 세그먼트 삭제는 "보존 시간 경과 **또는** 전 행 확인", 커밋은 NORMAL·1초를 유지하되 로컬 버스 PUBACK을 커밋 뒤로 미룬다, 90% 경보를 더하고 삭제는 95%(또는 한도), 헬스 이름은 기존 4종을 두고 신규만 더한다.

| 항목 | 구현 (`uplink/`) |
|---|---|
| `jid` | 세그먼트를 넘어 단조 증가하는 64비트 = 행 id. `cursor.db` meta `jid_reserved`에 10,000 단위로 먼저 예약(이 쓰기만 `synchronous=FULL`)하고 메모리에서 부여. 재기동하면 남은 번호를 버리고 다음 블록부터 (재사용 금지). 이전 형식 세그먼트(세그먼트마다 id 1부터 + 커서)는 처음 열 때 `state` 열을 더하고 id를 전역 번호로 다시 매긴다 |
| 행 상태 `state` | 0 미송신, 1 송신·미확인, 2 확인(ack), 3 송신 완료·확인 불필요(커서 방식, sys, birth·conn). 부분 색인 `msg_open (id) WHERE state < 2`. 재기동하면 1 → 0 |
| 로컬 버스 PUBACK | `AckingLocalBus`(HiveMQ manual acknowledgement, Receive Maximum 1,000 ≥ 커밋 묶음 500). 받은 메시지의 PUBACK을 `LocalAckGate`에 맡기고 저널 커밋 후크에서 보낸다. 커밋 대기 행이 없으면(명령 ACK 등) 바로. Mosquitto `max_inflight_messages`(지금 100)에서 흐름이 서지 않게 대기 50건 또는 100ms마다 커밋한다 |
| MQTT 5 User Property | DDATA에 `jid`(범위 문자열, `JidRanges.format`, 행 1개 = DDATA 1건이라 보통 한 번호)와 `tier`(`live`·`backfill`). 256KB 분할 조각마다 같은 값. NBIRTH·DBIRTH·NDATA(_sys)에는 싣지 않는다. 샘플링으로 행의 일부만 실시간으로 보낼 때는 `jid` 없이 `tier=live`만 (행은 미송신으로 남아 백필된다) |
| `data/ack` | `iiot/v1/{G}/{E}/data/ack` 구독(토픽마다 따로 SUBSCRIBE, N-1 사이트 ACL에서도 나머지는 붙는다). 범위 안의 행을 2로, 왕복 시간 표본(최근 60초) 기록, `backfill` 허가 저장. 다른 엣지 이름이면 무시. `uplink.subscribeCmd=false`면 `cmd/req`만 구독하지 않는다 |
| ack 방식 / 커서 방식(N-1) | `data/ack`를 한 번이라도 받으면 ack 방식(meta `ack_capable`에 저장, 재기동 뒤에도 유지). 받은 적이 없으면 커서 방식: 보낸 행은 바로 3, 재접속 때 끊긴 시각 − `rewindSeconds` 이후의 data·sys를 0으로 되돌려 다시 보낸다 (지금까지와 같은 동작). ack 방식에서 확인 대상 송신 뒤 10분간 ack가 없으면 커서 방식으로 되돌린다 (브리지 하향) |
| 재전송 | `ackTimeout = min(300초, max(30초, p95 × 3))`가 지난 미확인 행을 0으로 (`journal_resent` 증가). ack 방식 재접속 때는 미확인 행 전부를 바로 0으로 |
| 송신 윈도우 | 미확인 2,000건 또는 8MB. 백필은 80%까지만(실시간 20% 예약). 가득 차면 실시간 행 전체는 보내지 않고 즉시 예외 메트릭만 `jid` 없이 보낸다 |
| 샘플러 | (장치, 태그 그룹)별 1/N. 즉시: Boolean·String 값 변화, `quality` 변화, `alwaysLive` 그룹, DBIRTH 직후 첫 행(전체). `deferred` 그룹은 N > 1이면 실시간으로 보내지 않는다 |
| 단계 | S0 1/1 → S1 1/5(미확인 1,000 또는 p95 2초) → S2 1/10(1,500 또는 5초) → S3 1/60(윈도우 포화 10초 지속). 상향 즉시, 하향은 30초 유지 뒤 한 단계씩. 커서 방식은 늘 S0 |
| 백필 속도 | ack 방식이고 `backfill`이 있으면 `maxKBps` 바이트 속도(`allowed=false`면 멈춤). 없으면(또는 N-1) 실시간 유입률 × `replayFactor`(하한 1건/초) |
| `is_historical` | 백필은 늘 true. 실시간은 송신 시점에 `현재 − 메트릭 시각 > 5초`면 true |
| 세그먼트 삭제 | 보존 시간 경과, ack 방식이면 모든 행이 2·3인 세그먼트(쓰는 중인 것 제외), 용량 초과 시 오래된 것부터. 지운 세그먼트의 0·1 행은 `buffer_dropped_total` |
| 지표 | `_sys/*`: 기존 `buffer_*`·`journal_state`(값에 `CONGESTED` 추가) + `uplink_mode`, `sampling_divisor`, `journal_unacked`, `journal_unsent`, `journal_complete_until_ts`, `journal_resent`, `ack_rtt_p95_ms`, `localbus_dropped`, `buffer_full_warn`. C03이 `local/v1/sys`를 NDATA로 바꿀 때 직접 채운다(C05가 아직 몰라도 나간다). `GET /internal/stats`에 같은 값(`uplinkMode`, `samplingDivisor`, `journalUnacked`, `journalUnsent`, `journalCompleteUntilTs`, `journalResent`, `ackRttP95Ms`, `localbusDropped`, `bufferFullWarn`, `ackMode`). Prometheus `iiot_uplink_*` 같은 이름 |
| 태그 그룹 설정 | `UPLINK_SETTINGS_FILE`(기본 `/opt/iiot/current/render/uplink.yaml`): 엣지 설정의 `uplink` 블록만 담은 YAML 또는 `edge-config.yaml` 전체. 없으면 기본(명령 구독, 모든 태그 realtime). 기동 때 한 번 읽는다 |

`journal_complete_until_ts`는 미송신·미확인 행 가운데 가장 오래된 수집 시각 − 1ms(없으면 현재)다. 커서 방식에서는 "확인"이 아니라 "송신" 기준이다. `localbus_dropped`는 로컬 버스에서 받았지만 저널에 쓰지 못하고 PUBACK한 메시지 수(형식 오류, BIRTH 없는 장치, 저널 쓰기 실패)다. 브로커 큐 초과(10,000건)로 Mosquitto가 버린 것은 C03이 볼 수 없다.

## 2. 빌드와 단위 시험

호스트에 Gradle이 없다. 규약대로 컨테이너에서, 잠금을 잡고 한다 (컨텍스트는 저장소 루트).

```bash
# 단위 시험 (공용 Dockerfile, 모듈 하나씩)
for m in uplink collector-host cmd-agent health-agent testkit; do
  flock /tmp/iiot-docker.lock docker build -f build-support/docker/java.Dockerfile --target test \
    --build-arg SPEC_DIR=l2-edge/containers/spec03-edge-runtime --build-arg MODULE=$m .
done
# 파트 Dockerfile의 test 단계: 쉼표로 여러 모듈을 한 번의 Gradle 실행으로. 드라이버 모듈의 test는 driver-tck도 돌린다
flock /tmp/iiot-docker.lock docker build -f l2-edge/containers/spec03-edge-runtime/docker/edge-java.Dockerfile --target test \
  --build-arg MODULE=collector-host,drivers:opcua,drivers:modbus,drivers:lora,driver-sdk:driver-tck,driver-sdk:example-driver .

# 이미지 5종 + 시험 키트 + 수집 드라이버 팩 (out/drivers/{opcua,modbus,lora,demo}/{driver.tar.gz,pack/,tck-report.txt})
#                         + 명령 링크 팩 (out/cmdlinks/{opcua,modbus,demo}/{cmdlink.tar.gz,pack/})
l2-edge/containers/spec03-edge-runtime/bundle/ci/build-bundle.sh build
```

서비스 이미지는 `docker/edge-java.Dockerfile`로 만든다. 공용 `java.Dockerfile`과 같은 구조에 (1) 진입점이 root로 시작해 `/var/lib/iiot/buffer`, `/var/lib/iiot/cmd`의 소유권을 맞춘 뒤 uid 1001로 내려가고 (2) 실행 인자를 jar에 넘기는 것만 다르다.

| 단위 시험 | 내용 |
|---|---|
| `uplink` `JournalTest` | 세그먼트를 넘는 jid, **재기동 뒤 jid 블록 건너뜀·재사용 없음**(세그먼트를 다 지워도), 커밋 전 행은 다른 연결에 안 보임·500건 커밋, 행 상태(송신·확인·되돌리기), 재기동 시 1 → 0, **전 행 확인 세그먼트 삭제**(ack 방식만, 쓰는 중 제외), 커서 방식 되감기(수집 시각 기준), 보존 삭제, 용량 삭제(미송신+미확인 `dropped`)·90% 경보, 이전 형식 변환 |
| `uplink` `UplinkEngineTest` | (ack 없음 = N-1 커서 방식) STATE online 전 발행 없음, BIRTH 순서·alias·seq(순환·Rebirth 0), HOLD → REPLAY(`is_historical`, 유실·중복 0), 재접속 10초 재전송, 재전송 속도 한도, DDEATH·DBIRTH, 태그 구성 변경, NDATA, 명령·ACK 저널 우회, 재기동 복원, 256KB 분할 |
| `uplink` `AckFlowTest` | DDATA에만 `jid`·`tier`, `_sys/*` B02 지표, `data/ack` 구독·`subscribeCmd`, **N-1: ack 없으면 커서 방식**(재전송·확인 삭제 없음), ack → 확인·왕복 시간·세그먼트 삭제, 다른 엣지 ack 무시, ack 방식 재기동 유지, **ack 시간 초과 재전송**(30초, 같은 jid, `backfill`), ackTimeout = p95×3(상한 300초), 재접속 시 미확인 즉시 재전송, 10분 무응답 → 커서 방식, **윈도우 포화 → CONGESTED·S2·S3, 즉시 예외만 jid 없이, 백필 80%, 30초마다 한 단계씩 하향**, S1 1/5 샘플·나머지 백필, 브리지 허가 속도(`allowed=false` 멈춤, KB/s), 커서 방식 ×5, 5초 넘은 실시간 행 `is_historical`, **PUBACK은 커밋 뒤(F14)**: 커밋 시점에 다른 연결에서 행이 보임, 대기 50건 즉시 커밋, 커밋 전 kill → 재전달로 유실 0 |
| `uplink` `FlowTest` | 단계 상·하향(즉시 / 30초·한 단계씩, 대기 재시작), S3는 포화 10초 연속, 샘플러 1/N·장치별, 즉시 예외(Boolean·quality·alwaysLive·DBIRTH 직후), deferred, 태그 그룹 매칭, p95(최근 60초) |
| `collector-host` `DriverIsolationTest` | **격리 클래스 로더**: 그 자리에서 컴파일한 드라이버 jar로 SPI는 호스트와 같은 클래스, 호스트 라이브러리(Jackson, Spring, 호스트 클래스)는 안 보임, JDK는 보임, 이름이 같은 클래스는 드라이버 사본, 호스트 클래스를 쓰는 드라이버는 `NoClassDefFoundError`, 이름이 같은 팩토리 둘·없는 이름은 거부 |
| `collector-host` `HostSpi2Test` (B16) | **SPI "2"만**: v2 driver.yaml 통과, SPI 1 팩토리·`iiot/v1`·spiVersion 1 매니페스트·minHostVer 초과·이름 불일치 거부, **v2 장치가 그대로 DriverContext로**(endpoint·params·tag addr/params, 읽기 전용 맵, 명령 영역 미전달) |
| `collector-host` `DeviceWorkerTest` | 폴링형 birth → conn → 변경분 raw(선언 타입으로 변환, 선언 안 한 태그 버림), 구독형 주기 묶음·드라이버 시각·끊김 → 재연결, 장치별 tags·tagsGood·ratePerSec, 드라이버 버그(LinkageError)도 그 장치만 |
| `drivers:opcua` `OpcUaDriverTest` + driver-tck | StatusCode → 품질, Milo 부호 없는 정수 → JDK 타입 |
| `drivers:modbus` `ModbusDriverTest` + driver-tck | 연속 주소 묶음, 워드 규칙 벡터(edge-common ModbusCodec과 같은 값), **태그 `addr`(10진 문자열)·`params.words`, endpoint `tcp://`가 `params.host`보다 먼저, `params.port`·`unitId`**, 잘못된 addr 거부, 연결 실패 DriverException |
| `drivers:lora` `LoraDriverTest` + driver-tck | 등록 devEUI만·LNS 시각·RSSI·SNR·배터리·v3 표기, 무수신 3배 한 번만 알림, 브로커 접속 공유, 재연결 때 다음 uplink 대기, LNS 불통 DriverException |
| `driver-sdk:driver-tck` `BytecodeScannerTest` | 금지 API(프로세스, 네이티브, 서버 소켓, exit, setAccessible) 탐지, 깨끗한 클래스 0건. `example-driver`는 driver-tck만 |
| `driver-sdk:driver-tck` `DriverTckSchemaTest` (B16) | **스키마 없음·프로파일 밖 키워드(`$defs`)·예시 장치의 스키마 위반·1.x 필드(`nodeId`)·예시 없음 → FAIL**, `iiot/v1`·spiVersion 1·`capabilities` → T1 FAIL, SPI 1 쓰기 메서드(`write`·`heartbeat`) 흔적 탐지 |
| `cmd-agent` `CommandAgentTest` | 수락 흐름과 핸드셰이크 쓰기 순서, 사유 코드 10종, G4 검사 순서, 동시 실행 제한·EXPIRED, 가짜 PLC 인터록(NAK 4·5·9, 같은 SEQ), 신뢰 키·스위치·이력 24시간 |
| `cmd-agent` `CommandLinkPathTest` (B16-4) | **명령 링크 경로**: `CMD_LINKS`의 링크로 `RECEIVED → EXECUTED → VERIFIED`, NAK → `E_PLC_REJECT`(+`plcReason`), 시간 초과·`LinkException` → `E_PLC_TIMEOUT`, 재읽기 실패 → `E_READBACK`, `deviceParams` 전달(읽기 전용), 사전조건 로컬 버스 값 → 없거나 오래되면 링크 `readTag`(D-9), 장치별 직렬 실행 |
| `cmdlink-sdk:cmdlink-host` `CommandLinkLoaderTest` (B16-4) | 링크 격리 클래스 로더(부모 = 명령 링크 SPI + JDK), `cmdlink.yaml` 재검사(spiVersion·minCmdVer·reviewers ≥ 2), 적재 실패 시 cmd 헬스 DOWN |
| `cmdlink-sdk:cmdlink-tck` `HandshakeScenariosTest`·`BytecodeScannerTest` (B16-4) | 핸드셰이크 5종(수락·거부·무응답·재읽기 불일치·SEQ 재전송)을 가짜 PLC로, 금지 API 바이트코드 탐지. 링크 팩 3종(opcua·modbus·demo)의 `cmdlinkTck`가 같은 시험을 돈다 |
| `health-agent` `HealthAgentTest` | 지표 조립(시각 오차 반영), 없는 출처는 생략, 섀도 허용 항목, `connector_ver` = `{name}@{version}` 목록, `last_local_op` |
| `health-agent` `EdgeStatusTest` | **상태 파일**: 계약 `EdgeStatus` 형식, B02 필드 유무 모두, 서비스 없음, 임시 파일 → rename(남는 파일 없음) |
| `health-agent` `CollectorWatchTest` (점검 B-03) | `/internal/stats` 무응답 **3회 연속**이면 그 드라이버 장치만 `conn(false, "collector unreachable")`(2회까지·다른 드라이버는 그대로, 한 번만), 응답하면 횟수 초기화, 다시 뜬 수집 서비스가 스스로 낸 conn은 덮지 않음, 응답만 끊겼던 경우 장치 상태 복원, 설정에서 빠진 드라이버 정리 |
| `collector-host` `DeviceWorkerTest` (점검 B-03) | 종료 훅: 주기 대기·백오프·`connect()` 중인 워커를 기다리지 않고 모든 장치 retained `conn(false, "collector stopped")`, 이미 끊긴 장치도 종료 사유로, 종료 뒤 늦게 끝난 `connect()`가 `conn(true)`를 내지 않음, 버스가 끊겼으면 받은 수만 셈 |
| `cmdlink-sdk:cmdlink-host` `LinkHandshakeTest` (점검 A-05) | 묵은 DONE·NAK가 정리 시간(ackTimeout) 안에 내려가지 않으면 `CMD_REQ=0` 말고는 쓰지 않고 TIMEOUT, 제때 내려가면 정상 진행, **`CMD_REQ` 내림 예외가 DONE을 덮지 않음**, 결과를 못 정한 예외는 원래 예외 유지(내림 예외는 suppressed) |
| `testkit` `TestkitTest` (점검 A-02, S3-41) | **조립한 번들에 `credentials` 없음**(`build-bundle.sh assemble`과 같은 복사, 다시 넣으면 D1), 서비스는 자기 계정의 렌더링 파일만(S4: 번들 안 경로·계정 디렉터리 전체·남의 계정 → 위반), `minAgentVer` < 2.1.0 → B4, uplink `IIOT_JOURNAL_COMMIT_MS` |
| `testkit` `TestkitTest` (B05) | bundle.yaml 형식(collectorHost 다이제스트 자리 표시·`--final`), **정적 collector 없음(S3-31)**, **드라이버 서비스 템플릿이 R1–R12·INTERFACES §1.2 규칙 통과, 마운트·네트워크·권한·템플릿 액션 변조 감지** |
| `testkit` `TestkitTest` (B16) | **bundle.yaml 3.1.0**(`iiot/v2`, `cmd.version`, `cmdLinkTemplate`), **`cmd-links.tmpl.yaml`을 링크 0개·2개로 채워 `services: {}`/cmd 덧씌움만·CMD_LINKS·R13 통과, 변조 감지(ro 빠짐·권한·액션)**, compose.yaml에 링크 마운트 없음·다른 서비스 링크 마운트 → R13, 수집 템플릿에 `COLLECTOR_ALLOW_WRITE` 없음·넣으면 T3. 시험용 Go 템플릿 부분 구현(`MiniTemplate`) |
| `testkit` `Contract20FilesTest` (B16) | **파트 안 커넥터 파일·TCK 예시 전부 v2 구조 검사 + 공식 팩 스키마 통과**, 공식 스키마 4종 프로파일 v1, **옛 하드코딩 검사가 스키마로 옮겨짐**(opcua endpoint·addr·security, modbus addr 패턴·endpoint 또는 params.host, lora params.topicFilter), 기본 ACL에 쓰기 대행 토픽 없음·드라이버 ACL은 raw·birth·conn만·SIGHUP 트랩 |
| `testkit` `TestkitTest` | **번들 정책 검사(S3-16)**: `bundle/compose.yaml` 위반 0건, 규칙별 위반 감지, `compose.dev.yaml` 비포함. 명령 서명기, 저널 검사기(이전 형식 + B02 행 상태·jid 블록 건너뜀·jid 목록) |

## 3. 개발 모드 (C15 없이 실행)

```bash
cd l2-edge/containers/spec03-edge-runtime
docker compose -f shared/dev-pki/compose.yaml run --rm pki-init        # (저장소 루트에서, 한 번만) 개발 PKI
bundle/ci/build-bundle.sh build                                       # :dev 이미지

flock /tmp/iiot-docker.lock dev/smoke.sh                              # 가짜 PLC(Modbus): 올리기 → 확인 → down -v (약 5분)
SMOKE_TARGET=sim flock /tmp/iiot-docker.lock dev/smoke.sh             # 스펙 01 시뮬레이터(OPC UA, iiot/equipment-simulator:dev)
# 또는 직접
dev/up.sh up -d      # = docker compose --env-file dev/.env.example -f bundle/compose.yaml -f dev/compose.dev.yaml up -d
dev/up.sh down -v
```

| 항목 | 개발 모드 (`dev/compose.dev.yaml`) | 운영 (`bundle/compose.yaml`) |
|---|---|---|
| 이미지 | `iiot/<name>:dev` | `${IIOT_REGISTRY}/iiot/<name>@sha256:…` |
| 인증서·키 | `shared/dev-pki/out/edges/WELD-EDGE-012/client.{crt,key}`, `ca.crt` → `/etc/iiot/certs/edge.{crt,key}`, `ca.crt` | `/etc/iiot/certs` (C15가 `edge.crt`, `ca.crt`, 개발 모드 `edge.key`를 둔다) |
| 신뢰 키 | `shared/dev-pki/out/trust` | `/etc/iiot/trust` |
| 로컬 스위치 | `dev/local/cmd-switch` | `/etc/iiot/local/cmd-switch` |
| 커넥터 설정 | `DEV_RENDER_DIR`(`dev/render` 또는 `dev/render-fakeplc`)의 `connectors/` | `/opt/iiot/current/render/connectors` |
| 저널 | 이름 있는 볼륨 `uplink-journal` | `/var/lib/iiot/buffer` (호스트. 진입점이 소유권을 uid 1001로 맞춘다) |
| 호스트 지표 | `dev/run-iiot/host-metrics.json` (예시) | `/run/iiot/host-metrics.json` (C15) |
| 상태 파일 | 볼륨 `health-status` (`dev/up.sh exec health cat /run/iiot/status/edge-status.json`) | `/run/iiot/status/edge-status.json` (C15가 읽음) |
| 드라이버 팩 | `out/drivers/{name}/pack` (CI 빌드 결과) | `/opt/iiot/drivers/{name}/{digest}` (C15가 서명 검증 후 풂) |
| 포트 | 8181 uplink, 8182 health, 8183 cmd, 8184 collector-opcua, 8185 사이트 스텁, 18883 스텁 브로커 | 게시 금지 |
| 메모리 한도 | 64–320MB (개발 PC 8GB) | 스펙 03 §2 표 |
| 설비 | `dev-fakeplc`(시험 키트 가짜 PLC, Modbus) 또는 `dev-sim`(스펙 01 시뮬레이터, OPC UA) | 실제 설비 |

`dev/.env.example`의 `COMPOSE_PROFILES`로 구성을 고른다. 수집 서비스(`collector-opcua`·`-modbus`·`-lora`·`-demo`)는 번들에 없으므로 `dev/compose.dev.yaml`이 정의한다: 이미지 `iiot/collector-host:dev`에 풀린 팩 `out/drivers/{name}/pack`(`DEV_DRIVERS_DIR`)을 `/opt/iiot/driver`로 붙이고, 계정은 `c01-{name}`(`LOCAL_BUS_USER`), 네트워크는 `edge-internal` + `edge-ot`. 로컬 버스 계정은 C15 대신 **개발용 고정 파일** `dev/render/localbus/{credentials/{c03,c04,c05,c01-opcua,c01-modbus,c01-lora,c01-demo}, acl.drivers}`를 운영과 같은 경로(`/etc/iiot-localbus-render`, 서비스는 `/etc/iiot-localbus/{계정}`)로 붙인다. 이 값들은 번들에 들어가지 않는다. 개발 장치를 더하면 `acl.drivers`에 그 장치의 raw·birth·conn 줄을 더하고 로컬 버스에 SIGHUP을 보낸다. 팩이 없으면 `dev/up.sh up`이 멈추고 `build-bundle.sh build`를 안내한다.

- 명령 링크(B16-4): cmd 서비스에 `out/cmdlinks/{opcua,modbus,demo}/pack`을 `/opt/iiot/cmdlinks/{name}`으로 붙이고 `CMD_LINKS=${DEV_CMD_LINKS}`(가짜 PLC는 `modbus`, 시뮬레이터는 `opcua`)를 준다. 쓰기 대행(v2.2 S3-25) 구성과 `render-fakeplc-proxy`는 없앴다
- 커넥터 파일(`dev/render*/connectors`)은 모두 계약 2.0 정규형이다. `conn-*`는 개발 compose 안의 수집 서비스 프로파일 이름일 뿐이고 엣지 설정 프로파일이 아니다
- SDK 예제: `COMPOSE_PROFILES=core,conn-demo` (장비 없이 `dev/render-demo`의 DEMO-01)

- 엣지 단독(기본, `dev/.env.example`): `core,cmd,conn-modbus,dev-stub,dev-fakeplc` + `DEV_RENDER_DIR=../dev/render-fakeplc`
- 스펙 01 시뮬레이터(`dev/.env.sim.example`, `iiot/equipment-simulator:dev`, DNS `plc-sim`): `core,cmd,conn-opcua,dev-stub,dev-sim` + `DEV_RENDER_DIR=../dev/render`. `DEV_ENV_FILE=dev/.env.sim.example dev/up.sh up -d`
- LoRa: `conn-lora,dev-lora` 추가. `docker compose exec lns mosquitto_pub -t application/1/device/a84041000181c061/event/up -m '{"deviceInfo":{"devEui":"a84041000181c061"},"rxInfo":[{"rssi":-97,"snr":7.5}],"object":{"temperature":21.5,"humidity":40}}'`

`compose.dev.yaml`은 번들에 넣지 않는다. CI 조립 단계와 단위 시험이 이를 확인한다.

## 4. 시험 키트 (`iiot/edge-testkit:dev`, 개발 환경 전용)

### 사이트 스텁 (`TESTKIT_MODE=site-stub`, 호스트 8185)

Mosquitto 1개(mTLS 8883, `shared/dev-pki/out/broker`, 별칭 `mqtt.p03.local`)와 스텁 서비스다. 스텁은 `bridge-HHI-D01-P03` 인증서로 붙어 `spBv1.0/STATE/bridge-{G}`를 retain으로 낸다 (Will = offline).

| 호출 | 내용 |
|---|---|
| `POST /state/online`, `POST /state/offline` | STATE 수동 전환 |
| `POST /rebirth/{edge}` | NCMD `Node Control/Rebirth = true` |
| `POST /auto-rebirth?on=true` | seq 누락을 보면 자동으로 Rebirth 요청 |
| `POST /cmd` | **명령 시험 서명기**: 개발 키로 서명해 `iiot/v1/{G}/{E}/cmd/req`로 발행. 본문 `{deviceId, commandCode, tag, value, ttlMs, precondition{tag,equals,tolerance}, commandId, mutate}`. `mutate`: `badSig`, `unknownKid`, `wrongSite`, `wrongEdge`, `expired` |
| `POST /cmd/raw/{edge}` | 만들어 둔 JWS를 그대로 다시 발행 (`E_DUP` 시험) |
| `POST /shadow/{edge}` | `shadow/desired`(retain) 발행 |
| `GET /stats` | 엣지별 메시지 수, seq 누락 수, `is_historical` 메트릭 수, BIRTH 전 DATA 수, STATE offline 중 발행 수, 마지막 `_sys/*` |
| `GET /messages`, `GET /acks`, `GET /shadow` | 최근 메시지, 받은 `cmd/ack`, 받은 `shadow/reported` |
| `GET /received` | 받은 값 목록 `장치\|메트릭\|ts\|횟수\|재전송 횟수` (저널 검사기 입력) |
| `POST /data-ack?on=false[&backfillKbps=N]` | B02: DDATA의 `jid`를 모아 1초(또는 1,000건)마다 `data/ack`(QoS 1)를 보내는 동작을 켜고 끈다 (끄면 ack 차단 F16·N-1 브리지 흉내). `backfillKbps`: 음수 = `backfill` 항목 없음, 0 = `allowed=false`. 기본 `STUB_DATA_ACK=true`, `STUB_BACKFILL_KBPS=256`. BIRTH를 받은 장치의 DDATA만 확인한다 |
| `POST /reset` | 통계 초기화 |

### 명령 시험 서명기 (CLI)

```bash
docker run --rm -v $PWD/shared/dev-pki/out:/pki:ro iiot/edge-testkit:dev sign-cmd \
  --key /pki/cmd-sign/cmd-sign-2026q4.key --site HHI-D01-P03 --edge WELD-EDGE-012 --device PLC-03 \
  --code 1201 --tag weld/current_sp --value 245 --pre-tag weld/current_sp --pre-equals 240 --pre-tolerance 0.5
```

JWS compact 문자열을 표준 출력으로 낸다 (kid = 키 파일 이름). 운영 키로는 쓰지 않는다.

### 저널 검사기

```bash
curl -s localhost:8185/received > /tmp/received.txt
docker run --rm -v iiot-edge_uplink-journal:/var/lib/iiot/buffer -v /tmp/received.txt:/received.txt:ro \
  iiot/edge-testkit:dev journal-inspect --dir /var/lib/iiot/buffer --received /received.txt
```

세그먼트 안의 id 빈틈(유실), 같은 기록 반복(중복), 장치별 수집 시각 역전(순서), 미전송 건수(B02 형식은 `state`, 이전 형식은 커서)와 미확인·확인 건수를 본다. B02 형식에서 재기동 때의 jid 블록 건너뜀(다음 번호가 `jid % 10000 == 1`)은 유실로 세지 않는다. `--export-jids PATH`(또는 `-`)는 data 행의 jid 목록을 CSV `jid,segment,ts_ms,device,state`로 내보내고 범위 요약을 표준 오류로 낸다 (Kafka `jid` 헤더 대조용). `--received`를 주면 커서 이전의 data 기록 가운데 스텁이 받지 못한 값(유실)과 두 번 이상 받은 값(재전송 중복, 허용)을 센다. 유실이나 순서 위반이 있으면 종료 코드 1.

기록 내용을 풀어서 보려면 `--dump N`을 준다. 이때는 판정을 하지 않고 기록만 보여 준다.

```bash
# 가장 최근 세그먼트의 마지막 3건
docker run --rm -v iiot-edge_uplink-journal:/var/lib/iiot/buffer iiot/edge-testkit:dev journal-inspect --dump 3
# 특정 세그먼트의 16번부터 헬스 기록 1건
docker run --rm -v iiot-edge_uplink-journal:/var/lib/iiot/buffer iiot/edge-testkit:dev \
  journal-inspect --dump 1 --segment seg-2026120114 --from-id 16 --kind sys
```

```
seg-2026120115#855  2026-12-01T15:13:59.769Z  kind=1(data)  device=PLC-03  103B
    weld/current                 Float    180.89032      2026-12-01T15:13:59.769Z quality=GOOD
    weld/voltage                 Float    23.241533      2026-12-01T15:13:59.769Z quality=GOOD
```

| 옵션 | 뜻 | 기본값 |
|---|---|---|
| `--dump N` | 보여 줄 기록 수 | (없으면 판정 모드) |
| `--segment` | 세그먼트 이름 (`seg-2026120114`) | 가장 최근 |
| `--from-id` | 이 id부터 N건 | 조건에 맞는 마지막 N건 |
| `--device` | 장치 ID | 전체 |
| `--kind` | `data`, `birth`, `conn`, `sys` | 전체 |

- 저널에는 alias와 seq가 없다. 보낼 때 붙인다 (스펙 03 §7.1). 들어 있으면 `!` 표시가 붙는다.
- 메트릭 값이 그대로 나오므로 개발·시험 환경에서만 쓴다.
- 엣지 호스트(C15) 안의 저널은 `docker cp iiot-edge-host:/var/lib/iiot/buffer/. <디렉터리>`로 꺼내서 그 디렉터리를 마운트한다.

### 번들 정책 검사, 가짜 PLC

- `policy-check --compose compose.yaml [--bundle bundle.yaml] [--template config/driver-service.tmpl.yaml] [--cmd-template config/cmd-links.tmpl.yaml] [--dir <번들 디렉터리>] [--final]`: 계약의 `BundlePolicy`(R1–R13) + 스펙 03 §2 표 + `edge-internal` internal + 허용 `.env` 키 + `bundle.yaml` 형식(B4: `minAgentVer` ≥ 2.1.0) + 두 템플릿 규칙 + 로컬 버스 계정 마운트(S4: uplink·cmd·health는 `/opt/iiot/current/render/localbus/credentials/{c03|c04|c05}` 한 파일만, localbus는 `render/localbus`만, 번들 안의 계정 경로 금지) + `--dir`이면 번들 디렉터리에 `credentials`·`config/localbus`·`compose.dev.yaml`이 없는지(D1·D2). `--final`은 다이제스트 자리 표시(0…0)가 남아 있으면 실패.
- `TESTKIT_MODE=fake-plc`: Modbus TCP 504. 스펙 01 PLC-03과 같은 주소(100 Current, 102 Voltage, 104 CurrentSp, 110 Run.State(2워드), 명령 영역 2000)와 인터록(NAK 4·5·9, 같은 SEQ 재실행 안 함). `POST /fakeplc/fault/{none|timeout|reject|drift}`.

## 5. 공통 배포 번들과 CI

```bash
REGISTRY=localhost:5000 bundle/ci/build-bundle.sh                 # build → push → drivers → cmdlinks → assemble → check → publish
REGISTRY=localhost:5000 bundle/ci/build-bundle.sh push assemble check   # 단계만 골라서
```

| 단계 | 내용 |
|---|---|
| `build` | 이미지 5종(`collector-host`, `cmd-agent`(모듈 `cmd-agent`) 포함)과 시험 키트를 빌드, 수집 드라이버 팩 4종을 `--target driver-packs`로 `out/drivers/{name}/`에 꺼내 driver-tck 결과가 PASS인지 보고, 명령 링크 팩 3종을 `--target cmdlink-packs`로 `out/cmdlinks/{name}/`에 꺼낸다(cmdlink-tck 결과가 있으면 PASS 확인) (`flock`) |
| `push` | `$REGISTRY/iiot/<name>:<version>`(번들 3.1.0, collector-host는 `collectorHost.version` 3.0.0, cmd-agent는 `cmd.version` 3.0.0)으로 올리고 레지스트리가 정한 다이제스트를 `out/digests.env`에 기록 |
| `drivers` | 수집 드라이버 팩 `opcua`·`modbus`·`lora`·`demo` 2.0.0을 **드라이버 서명 키**(`driver-sign-2027.key`, 번들 키 아님)로 `bundlectl push-driver --file … --registry … --key … --ring $RING`, `bundlectl verify-driver --host-ver 3.0.0`. `bundlectl`에 `push-driver`가 없으면 종료 3 |
| `cmdlinks` | 명령 링크 팩 `opcua`·`modbus`·`demo` 2.0.0을 같은 드라이버 서명 키(D-7)로 `bundlectl push-cmdlink --file … --registry … --key … --ring $RING`, `bundlectl verify-cmdlink --ref $REGISTRY/iiot/edge-cmdlink/{name}:{version} --pub … --cmd-ver 3.0.0` (INTERFACES-v2.3 §3). `bundlectl`에 `push-cmdlink`가 없으면 종료 3 |
| `assemble` | `out/bundle/`에 `bundle.yaml`(collectorHost 다이제스트 고정), 다이제스트를 넣은 `compose.yaml`, `config/`(수집 드라이버 템플릿·명령 링크 템플릿·거부 목록), `trust/cmd-sign-*.pub`·`trust/driver-sign-*.pub`(각각 최대 2개) |
| `check` | `policy-check --compose … --bundle … --template config/driver-service.tmpl.yaml --cmd-template config/cmd-links.tmpl.yaml --final`, (있으면) `bundlectl policy`. 위반이면 중단 |
| `publish` | `bundlectl push-bundle`로 `iiot/edge-bundle:v<version>`과 `:ring-5`에 서명해 올리고 `bundlectl verify`. 서명 키 `shared/dev-pki/out/cosign/cosign.key` |

환경변수: `REGISTRY`(기본 `localhost:5000`), `RING`(기본 `ring-5`), `COSIGN_KEY`, `DRIVER_KEY`(기본 `shared/dev-pki/out/driver-sign/driver-sign-2027.key`), `TRUST_DIR`, `BUNDLECTL`, `PLAIN_HTTP`(기본 1), `OUT`. `bundlectl`은 스펙 02 시험 키트의 `iiot/bundlectl:dev`를 쓴다.

### 드라이버 팩과 SDK (B05, INTERFACES §1.1, v2.3 B16)

```
driver.tar.gz  ── driver.yaml (DriverManifest v2), lib/*.jar (드라이버 jar + 의존 jar, SPI 제외), schema/connector.schema.json(필수, D-4), sbom.cdx.json
```

- `driver.yaml` v2: `apiVersion: iiot/v2`, `spiVersion: "2"`, `minHostVer: 3.0.0`, `review: {id, reviewers: 1}`. `capabilities`·`review.level`은 없다(읽기 전용).
- `schema/connector.schema.json`: 장치 1대(`command` 제외)를 검사하는 **커넥터 스키마 프로파일 v1**(`shared/spec00-contract/schemas/connector-schema-profile-v1.md`)만 쓴다. 공식 팩은 `additionalProperties: false`로 장치·`params`·태그를 닫아 두었다. 옛 하드코딩 검사는 여기로 옮겼다(B16-3): opcua `endpoint ^opc\.tcp://`·태그 `addr`(NodeId) 필수·`params.security ∈ [none]`, modbus 태그 `addr ^[0-9]+$`·`params.words 1–8`·`endpoint tcp://` 또는 `params.host`, lora `params.required [brokerUrl, topicFilter]`·`deviceId ^[0-9A-F]{16}$`.

| 도구 | 사용 |
|---|---|
| 포장 (Gradle) | 드라이버 모듈 `build.gradle.kts`에 `apply(from = rootProject.file("driver-sdk/driver-pack.gradle.kts"))`. 입력 `src/driver/driver.yaml`, `src/driver/schema/`, `src/tck/device.yaml`. 작업 `driverPack`(→ `build/driver/driver.tar.gz`, 풀린 `build/driver/pack/`, 간단한 CycloneDX SBOM), `driverTck`(test에 묶임) |
| 포장 (Gradle 없이) | `driver-sdk/pack.sh --manifest driver.yaml --lib <jar 디렉터리> --schema connector.schema.json [--sbom f] [--out driver.tar.gz]` (스키마 필수, `iiot/v2`·spiVersion 2·`capabilities` 없음 확인). Gradle `driverStage`도 스키마가 없으면 실패 |
| 예제 | `driver-sdk/example-driver` (폴링형 `demo`: addr = sine·counter·toggle). 새 드라이버는 이것을 복사해 시작한다. SPI는 `compileOnly("com.myiot:iiot-collector-spi:1.0.0")` |
| 적합성 시험 | `com.myiot.edge.tck.DriverTck --driver-dir <풀린 팩> --device src/tck/device.yaml [--report f] [--host-ver 3.0.0]`. T1 driver.yaml(DriverManifestValidator v2, 없앤 키 `capabilities`·`review.level` 거부), **TS 스키마 필수·프로파일 v1(계약 `ConnectorSchema`)·예시 장치가 계약 2.0 검사(`EdgeConfigValidator.check` + 이 팩 스키마)를 통과**, T2 lib·SPI 미포함·SBOM, T3 팩토리 1개·name·spiVersion "2", T4 격리(호스트 라이브러리 안 보임), T5 describe·mode, T6 connect는 성공 또는 30초 안 DriverException(성공하면 poll/subscribe 계약), **T7 읽기 전용(쓰기 메서드 흔적 없음)**, T8 close 두 번·남은 non-daemon 스레드 없음, T9 금지 API 바이트코드 검사(드라이버 jar는 실패, 의존 jar는 경고). FAIL이 있으면 종료 1 |

공식 수집 드라이버 팩 2.0.0: `opcua`(구독형, 1g, 태그 `addr` = NodeId, `params.security`), `modbus`(폴링형, 512m, 태그 `addr` = 레지스터 번호 문자열·`params.words`, `endpoint tcp://host:port` 또는 `params.host`·`port`·`unitId`), `lora`(구독형, 512m, 태그 `addr` = JSON 필드 경로, `params.brokerUrl`·`topicFilter`·`devEui`·`expectedIntervalSec`·`missFactor`), `demo`(SDK 예제). 모두 `minHostVer` 3.0.0, 쓰기 코드 없음. 명령 영역 쓰기는 명령 링크 팩(`cmdlinks/`)이 한다. driver-tck 결과는 7장.

### 로컬 버스 계정 (번들 3.1.0, 점검 A-02)

번들에는 로컬 버스 계정 파일이 없다 (`config/localbus/credentials/`와 공용 수집 계정 `c01`을 없앴다. `assemble`·`check`가 다시 들어오는 것을 막는다).

| 계정 | 쓰는 서비스 | 권한 (기본 ACL은 이미지 `localbus/acl`, 드라이버 ACL은 `render/localbus/acl.drivers`) |
|---|---|---|
| `c03` | uplink | raw·birth·conn·sys·cmd/ack·shadow/reported 읽기, cmd/req·shadow/desired 쓰기 |
| `c04` | cmd | cmd/req 읽기, cmd/ack 쓰기, raw 읽기(사전조건) |
| `c05` | health | sys·shadow/reported 쓰기, conn·shadow/desired 읽기, **conn 쓰기**(죽은 수집 서비스 대신, B-03) |
| `c01-{name}` | collector-{name} | 엣지 설정에서 그 드라이버가 맡은 장치의 raw·birth·conn 쓰기만 |

- C15 2.1.0이 엣지마다 비밀번호를 무작위로 만들어 `/var/lib/iiot/agent/localbus/{계정}`(0600)에 보관하고, 적용 때마다 `/opt/iiot/current/render/localbus/credentials/{계정}`(0644, 컨테이너 uid 1001이 읽음)으로 쓴다.
- `compose.yaml`: uplink·cmd·health는 `/opt/iiot/current/render/localbus/credentials/{c03|c04|c05}:/etc/iiot-localbus/{…}:ro` 한 파일만, localbus는 `/opt/iiot/current/render/localbus:/etc/iiot-localbus-render:ro`만 붙인다. 수집 서비스는 템플릿대로 `credentials/c01-{name}` → `/etc/iiot-localbus/c01`.
- `localbus-render`는 `/etc/iiot-localbus-render/credentials/`의 파일만 계정으로 만든다. 허용 이름은 `c03`·`c04`·`c05`·`c01-{name}`이고 그 밖의 파일(예: `c01`)은 무시한다. 기본 계정 파일이 없으면 그 계정은 꺼진 채로 뜬다(경고).
- 그래서 번들 3.1.0은 `minAgentVer: 2.1.0`이다 (계정을 렌더링하지 않는 에이전트에서는 어떤 서비스도 버스에 붙지 못한다).

## 6. 서비스별 환경변수·마운트 (통합 담당용)

`.env`의 허용 키만 `compose.yaml`에서 변수로 쓴다. 나머지는 이미지 기본값이다.

| 서비스 | 환경변수 (기본값) | 마운트 |
|---|---|---|
| `localbus` | `LOCAL_BUS_RENDER_DIR`(`/etc/iiot-localbus-render`). **SIGHUP**(`docker kill -s HUP`)이면 `/usr/local/bin/localbus-render`로 passwd·acl을 다시 만들고 Mosquitto에 SIGHUP을 넘긴다(재시작 없음, B16-7) | `/opt/iiot/current/render/localbus` → `/etc/iiot-localbus-render`(ro: `credentials/{c03,c04,c05,c01-{name}}` 파일마다 계정(파일 내용 = 비밀번호, 그 밖의 이름은 무시), `acl.drivers`를 기본 ACL 뒤에 붙임 — `user c01-{name}`과 자기 장치 `raw`·`birth`·`conn` 쓰기 줄만), `/mosquitto/data`, tmpfs `/mosquitto/run` |
| `uplink` | `UPLINK_SETTINGS_FILE`(`/opt/iiot/current/render/uplink.yaml`, 없으면 기본값), `IIOT_BROKER_URL`(필수, `mqtts://`), `IIOT_JOURNAL_RETAIN_HOURS`(72), `IIOT_JOURNAL_REPLAY_FACTOR`(5), `IIOT_JOURNAL_REWIND_SECONDS`(10), `IIOT_JOURNAL_COMMIT_MS`(1000, 엣지 설정 `journal.commitMs`), `IIOT_CONTRACT_VER`(2.0), `IIOT_LOCAL_BUS_URL`(`tcp://localbus:1883`), `UPLINK_CERT`·`UPLINK_KEY`·`UPLINK_CA`(`/etc/iiot/certs/edge.crt`·`edge.key`·`ca.crt`), `UPLINK_JOURNAL_DIR`(`/var/lib/iiot/buffer`), 시험용 `UPLINK_JOURNAL_MAX_BYTES`(0), `UPLINK_REPLAY_MIN_RATE`(1), `UPLINK_TEST_SEQ_SKIP_EVERY`(0) | `/etc/iiot/certs`(ro), `/var/lib/iiot/buffer`(rw), `render/localbus/credentials/c03` → `/etc/iiot-localbus/c03`(ro), `render/uplink.yaml`(ro) |
| `health` | `IIOT_CONTRACT_VER`, `HEALTH_INTERVAL_SEC`(60), `HEALTH_HOST_METRICS`(`/run/iiot/host-metrics.json`), `HEALTH_UPLINK_URL`(`http://uplink:8080`), `HEALTH_CMD_URL`(`http://cmd:8080`), `HEALTH_CONFIG_DIR`(`/opt/iiot/current/render/connectors`), `HEALTH_COLLECTOR_URL_TEMPLATE`(`http://collector-%s:8080`), `HEALTH_COLLECTOR_URLS`(더할 주소, 기본 없음), `HEALTH_STATUS_FILE`(`/run/iiot/status/edge-status.json`), `HEALTH_STATUS_INTERVAL_SEC`(5) | `/run/iiot`(ro), `/run/iiot/status`(rw), 커넥터 설정(ro), `render/localbus/credentials/c05` → `/etc/iiot-localbus/c05`(ro), tmpfs `/tmp` |
| `cmd` | `CMD_EDGE_CERT`(`/etc/iiot/certs/edge.crt`), `CMD_TRUST_DIR`(`/etc/iiot/trust`), `CMD_SWITCH_FILE`(`/etc/iiot/local/cmd-switch`), `CMD_CONFIG_DIR`(`/opt/iiot/current/render/connectors`), `CMD_DATA_DIR`(`/var/lib/iiot/cmd`), `CMD_ACK_TIMEOUT_MS`(2000), `CMD_DONE_TIMEOUT_MS`(10000), `CMD_READBACK_TIMEOUT_MS`(2000), `CMD_LINKS`(명령 링크 이름 목록, C15가 `render/compose.cmd.yaml`로 넣음). 명령 링크 디렉터리 `/opt/iiot/cmdlinks/{name}`(ro, R13) | `/etc/iiot/trust`(ro), `/etc/iiot/local`(ro, 디렉터리), `/etc/iiot/certs/edge.crt`(ro), 커넥터 설정(ro), 볼륨 `cmd-data`, `render/localbus/credentials/c04` → `/etc/iiot-localbus/c04`(ro), tmpfs `/tmp` |
| `collector-{name}` (템플릿) | `COLLECTOR_DRIVER`(필수, 팩 이름), `COLLECTOR_DRIVER_DIR`(`/opt/iiot/driver`), `COLLECTOR_CONFIG_DIR`(`/opt/iiot/current/render/connectors`), `LOCAL_BUS_USER`(`c01-{COLLECTOR_DRIVER}`, 템플릿도 `c01-{name}`), `COLLECTOR_WORK_DIR`(`/tmp/iiot-driver`). LoRa 무수신 배수는 장치 `params.missFactor`(3) | `/opt/iiot/drivers/{name}/{digest}` → `/opt/iiot/driver`(ro), 커넥터 설정(ro), `render/localbus/credentials/c01-{name}` → `/etc/iiot-localbus/c01`(ro), tmpfs `/tmp`, `read_only`, `user 1001:1001` |
| 사이트 스텁 | `TESTKIT_MODE=site-stub`, `STUB_BROKER_URL`, `STUB_SITE`, `STUB_STATE_INITIAL`(online), `STUB_AUTO_REBIRTH`(false), `STUB_CERT`·`STUB_KEY`·`STUB_CA`(`/pki/bridge/client.*`, `/pki/ca.crt`), `STUB_CMD_KEY`(`/pki/cmd-sign/cmd-sign-2026q4.key`) | `shared/dev-pki/out` → `/pki`(ro) |

파일 형식

- **커넥터 설정** `connectors/{deviceId}.yaml`: `edge-config.yaml`(계약 2.0, `iiot/v2`)의 `devices[]` 원소 하나(`deviceId`, `connector`, `endpoint`, `scanIntervalMs`, `params`, `tags[tag,type,engUnit,addr,params]`, `command[link,base,params,whitelist]`) 그대로. 파일 이름이 `deviceId`와 다르거나 1.x 필드·알 수 없는 필드가 있으면 읽지 않는다. 예: `dev/render/connectors/PLC-03.yaml`(OPC UA), `dev/render-fakeplc/connectors/PLC-03.yaml`(Modbus), `A84041000181C061.yaml`(LoRa).
  - Modbus 명령 영역 베이스는 `command.base`(숫자 문자열), 해석은 명령 링크 modbus가 한다. 재읽기 허용오차 등 명령 쪽 `command.params`는 "C04 명령 링크 (B16-4)" 절을 본다.
  - Modbus 태그 `params.words` 기본값: Boolean 1, Int32 2(1이면 16비트 INT), Float 2, Int64·Double 4.
- **로컬 스위치** `/etc/iiot/local/cmd-switch`: 내용이 `enabled`일 때만 켜짐. 파일이 없으면 꺼짐.
- **신뢰 키** `/etc/iiot/trust/{kid}.pub`: Ed25519 SPKI PEM. 다른 종류의 키(`cosign.pub`)는 건너뛴다. 명령마다 다시 읽는다.
- **섀도** desired `{"version":3,"scanIntervalMs":{"PLC-03":500},"logLevel":"DEBUG"}` → reported `{"version":3,"ts":…,"applied":{…},"rejected":[{"key":"…","reason":"NOT_ALLOWED|INVALID"}],"agentVersion":"1.0.0"}`.
- **cmd/ack**: 스펙 00 §5.5 필드 + `plcReason`(`E_PLC_REJECT`일 때 PLC의 `CMD_REASON`).

네트워크: `edge-internal`(internal), `edge-ot`, `edge-uplink`. Compose 프로젝트 `iiot-edge`의 네트워크이므로 다른 스택에서는 `iiot-edge_edge-ot`, `iiot-edge_edge-uplink`를 external로 붙인다. 시뮬레이터는 `edge-ot`에 `plc-sim`, 사이트 브로커는 `edge-uplink`에 `mqtt.p03.local`로 보여야 한다 (서버 인증서 SAN 검증).

edge-internal 안의 서비스 간 HTTP (`InternalApi`): `GET /internal/stats`(C05가 C03·C01·C04에서 지표 수집), `POST /internal/settings`(C05가 수집 주기·로그 수준 적용). 호스트로 게시하지 않는다.
수집 호스트의 `/internal/stats`는 INTERFACES §1.4 형식(`CollectorApi.Stats`: service, driver, driverVer, devices[deviceId, connected, reason, lastCollectTs, tags, tagsGood, ratePerSec, errCnt]) + hostVer·errCount·장치별 scanIntervalMs (v2.3: allowWrite·writeProxy 제거). C04의 `/internal/stats`는 `CmdStatus`(기존 필드 + `last`, `proxyDevices`).

- (v2.3에서 제거) **명령 경로 선택** `WriteRoute`: connector 이름으로 경로를 정하던 규칙은 없앴다. 명령은 장치의 `command.link`(엣지 설정 `commandLinks[]`)가 가리키는 명령 링크 팩으로만 간다 (B16-4).

## 7. 수용 기준

확인 방법: **단위** = 모듈 단위 시험(Docker 안 Gradle), **연기** = `dev/smoke.sh`(개발 모드 compose. 가짜 PLC(Modbus)와 스펙 01 시뮬레이터(OPC UA) 두 구성 모두 전 항목 PASS, 2026-11-30).

> 아래 S3 표의 **연기** 결과는 B02 변경(2026-12-31) 전 코드에서 얻은 것이다. B02 뒤에는 단위 시험(`uplink` 47건, `testkit` 9건 통과)만 다시 돌렸고 `dev/smoke.sh`는 다시 돌리지 않았다.

| # | 시험 | 구현 | 확인 |
|---|---|---|---|
| S3-01 | Sparkplug TCK edge profile + 사내 확장 | 규칙 구현 (BIRTH 순서, alias, seq, bdSeq, Will, STATE 대기, Rebirth) | **미확인**. TCK는 실행하지 않았다. 단위 시험과 스텁의 seq·BIRTH 검사로만 봤다 |
| S3-02 | PLC 20대 × 태그 250개, 1초 주기, p95 500ms, 1시간 유실 0 | 장치별 수집 루프, 저널 배치 커밋 | **미확인** (성능 시험 제외). 장치 1대 × 태그 4개로만 돌렸다 |
| S3-03 | 사이트 스텁 72시간 중단 | 저널 보존 72시간, REPLAY | **미확인** (장시간 시험 제외). 40초 중단으로 같은 경로를 확인했다 |
| S3-04 | STATE offline → 발행 중지, 저널 적재, online 뒤 REPLAY | 예 | **확인** (연기 3·4: offline 중 발행 0건, `buffer_bytes` 증가, online 뒤 `is_historical` 재전송 → LIVE. 10분이 아니라 40초). 단위 `stateOfflineHoldsThenReplaysHistorical` |
| S3-05 | REPLAY 속도 실시간의 5배 이하, 실시간 지연 p95 1초 | 토큰 버킷(유입률 × replayFactor), 실시간은 재전송과 별도로 즉시 전송 | 속도 한도는 **확인** (단위 `replayRateIsLimitedToFactorTimesInflow`). 지연 p95는 **미확인** |
| S3-06 | 연결 강제 끊김 뒤 직전 10초분 재전송, 유실 0 | 예 | **확인** (연기 4b: 스텁 브로커 재시작 → `is_historical` 증가, 저널 검사기 유실 0). 단위 `reconnectResendsLastTenSecondsAsHistorical` |
| S3-07 | seq 누락 주입 뒤 NCMD → BIRTH 재발행 | NCMD Rebirth 처리, 주입 장치 `UPLINK_TEST_SEQ_SKIP_EVERY`, 스텁 seq 누락 감지·자동 Rebirth | NCMD → NBIRTH·DBIRTH 재발행은 **확인** (연기 9, 단위). seq 누락 주입 → 자동 Rebirth의 연결 동작은 **미확인** (기능은 있으나 돌려 보지 않았다) |
| S3-08 | `uplink` 재기동, 로컬 버스 큐로 유실 0 | 영속 세션(3,600초), 장치 정의·커서·bdSeq 복원 | **확인** (연기 4c: 재기동 뒤 LIVE, 1초 주기 태그의 수집 시각 최대 간격 1.5–2.0초, 저널 검사기 유실 0). 단위 `restartKeepsDefinitionsCursorAndBdSeq` |
| S3-09 | 저널 기록 중 전원 차단 | WAL, 1초 커밋, 로컬 버스 PUBACK은 커밋 뒤(B02), jid 예약은 FULL 동기화 | **미확인** (실행하지 않음) |
| S3-10 | 저널 파티션 가득 참 | 오래된 세그먼트 삭제, `buffer_dropped_total` | 단위로만 **확인** (`capacityDropsOldestCountsUnsentAndUnackedAndWarnsAt90`, `maxBytesLimitDropsOldest`). 실제 파티션으로는 미확인 |
| S3-11 | PLC 끊김 → DDEATH, 복귀 → DBIRTH | 예 | **확인** (연기 7b: 가짜 PLC 정지·시뮬레이터 `disconnect` 장애 14초. 10분이 아니다). 단위 `connLossSendsDdeathAndReturnSendsDbirth` |
| S3-12 | 명령 수락 RECEIVED → EXECUTED → VERIFIED | 예 | **확인** (연기 6: Modbus 가짜 PLC와 OPC UA 시뮬레이터 양쪽, readback 245.0). 단위 `acceptedCommandGoesReceivedExecutedVerified` |
| S3-13 | 명령 거부 10종, G4 실패분은 PLC에 쓰지 않음 | 예 | **확인** (연기 7: `E_SIG`×2, `E_TARGET`×2, `E_EXPIRED`, `E_DUP`, `E_WHITELIST`×2, `E_PRECONDITION`, `E_LOCAL_DISABLED`, `E_PLC_REJECT`, `E_PLC_TIMEOUT`, `E_READBACK`). "PLC에 쓰지 않음"은 단위 시험에서 가짜 PLC의 쓰기 기록으로 확인 |
| S3-14 | 만료 명령, 같은 `commandId` 재전송 | 예 | **확인** (연기 7, 단위 `rejectsExpiredAndDuplicate`) |
| S3-15 | 로컬 스위치 끔 → 모든 명령 `E_LOCAL_DISABLED` | 예 | **확인** (연기 7: `dev/local/cmd-switch`를 `disabled`로, 단위) |
| S3-16 | 번들 정책 검사 위반 0건 | 예 | **확인** (단위 `bundleComposePassesPolicyWithZeroViolations`; CI에서 조립한 번들에 `policy-check --final` 0건, `bundlectl policy` OK, 서명 게시·`bundlectl verify` OK) |
| S3-17 | 시각 오차 500ms 주입 → 헬스 지표 반영 | `host-metrics.json`의 `clockOffsetMs` → `_sys/clock_offset_ms` | 단위로만 **확인** (`sysCombinesAllSources`). 연기에서는 예시 파일의 값 3이 `_sys/clock_offset_ms`로 스텁에 도착하는 것까지 봤다. 실제 오차 주입은 미확인 |
| S3-18 | LoRa 센서 100개, 5분 주기 | 드라이버 구현 | 단위로만 **확인** (등록 devEUI만 수신, LNS 시각, 무수신 `conn=false`). 브로커를 띄운 실행과 100개 규모는 **미확인** |

그 밖에 연기 시험에서 본 것: STATE online 전 발행 0건, BIRTH 전 DATA 0건, seq 누락 0건, `_sys/*` NDATA(저널 상태·스위치·`plc_conn`), 섀도(`scanIntervalMs` 적용·`trustKeys` 거부·커넥터 주기 500ms 반영), Prometheus `iiot_uplink_*`.

### B02 업링크 신뢰성 (F12–F20)

확인 방법은 위와 같다. B02 항목은 **단위 시험만** 돌렸다 (2026-12-31). 개발 모드 연기(`dev/smoke.sh`)와 통합 환경에서는 아직 돌리지 않았다.

| # | 시나리오 | 구현 | 확인 |
|---|---|---|---|
| F12 | 상위 1Mbps·300ms·손실 5% 1시간 (`tc netem`) | jid·data/ack, 윈도우, 단계 S0–S3, 샘플러, 재전송, 확정 시각 | **미확인** (netem 시험 안 함). 구성 요소는 단위(`fullWindowCongests…`, `samplingAtS1…`, `unackedRowsAreResent…`, `FlowTest`) |
| F13 | 브리지 처리 60초 정지 | ack 시간 초과(30–300초) 재전송, 미확인은 지우지 않음 | **미확인** (브리지 P4와 연결 시험 안 함). 엣지 쪽 동작만 단위 `unackedRowsAreResentAfterAckTimeout` |
| F14 | 커밋 전 C03 `kill -9` → 로컬 버스 재전달, 유실 0 | manual PUBACK, 커밋 후크에서 PUBACK, 영속 세션 | 단위로만 **확인** (`localPubackIsSentOnlyAfterJournalCommit`, `killBeforeCommitLosesNothingBecauseLocalBusRedelivers`: 커밋 안 한 연결을 버린 뒤 재전달). 실제 Mosquitto + `kill -9`는 **미확인** |
| F16 | `data/ack` 5분 차단 → 시간 초과 후 재전송, 중복만 | 위와 같음. 10분 무응답이면 커서 방식으로 되돌리므로 5분 차단은 ack 방식 그대로 | 단위로만 **확인** (재전송·같은 jid). 스텁 `POST /data-ack?on=false`로 하는 연결 시험은 **미확인** |
| F18 | 50대 동시 72시간분 백필, 동시 백필 10대 이하 | 엣지는 허가(`backfill.allowed`·`maxKBps`)를 따른다 | 엣지 쪽만 단위 **확인** (`backfillRateObeysBridgeGrant`). 사이트 단위 조정은 P4 브리지 몫, 규모 시험 **미확인** |
| F20 | 저널 100% → 오래된 것부터 삭제, `buffer_dropped_total` 증가·경보 | 95%(또는 한도) 삭제, 미송신+미확인을 유실로 셈, 90% `buffer_full_warn` | 단위로만 **확인** (`capacityDropsOldestCountsUnsentAndUnackedAndWarnsAt90`, `maxBytesLimitDropsOldest`). 실제 파티션 **미확인** |
| 적합성 | User Property·`data/ack` 추가 상태로 Sparkplug TCK | DDATA는 QoS 0 유지, BIRTH·NDATA에는 User Property 없음 | **미확인** (TCK 실행 안 함) |

### B05 드라이버 팩 (S3-19–S3-31)

확인 방법: **단위** = 모듈 단위 시험, **TCK** = 드라이버 모듈 test에 묶인 driver-tck, **연기** = `dev/smoke.sh`. C15 쪽(P2)이 아직 없으므로 C15가 하는 단계(서명 검증·풀기·렌더링·롤백)는 이 파트만으로 확인할 수 없다.

| # | 시나리오 | 이 파트의 구현 | 확인 |
|---|---|---|---|
| S3-19 | 새 팩 게시·엣지 설정에 추가 → 번들 다이제스트 불변, `collector-{name}` 1개만 | 번들 compose에 수집 서비스 없음, 템플릿 한 문서 = 서비스 1 + 네트워크 1, 수집 호스트는 팩 하나만 | 템플릿·번들 형식은 단위 **확인** (`bundleHasNoStaticCollectorsAndDriverTemplatePassesR12`). 생성·재시작 0은 C15 몫 **미확인** |
| S3-20 | 무서명 팩, 번들 키로 서명한 팩 → 종료 20 | CI가 드라이버 서명 키(`driver-sign-2027`)로만 서명, 번들 `trust/driver-sign-*.pub` | 검증은 C15 몫 **미확인**. `bundlectl push-driver`가 아직 없어 CI `drivers` 단계는 종료 3 |
| S3-21 | spiVersion 불일치, minHostVer 미달 → 적용 전 거부 | 수집 호스트 3.0.0도 기동 때 `DriverManifestValidator` v2(`iiot/v2`, minHostVer ≤ 3.0.0, spiVersion "2")와 팩토리 spiVersion을 보고 다르면 기동하지 않음 (2차 방어) | 호스트 쪽 단위 **확인** (`HostSpi2Test.rejectsSpi1PackAndOldManifest`). C15 거부는 **미확인** |
| S3-22 | 갱신본 헬스 게이트 미통과 → 그 드라이버만 직전 버전 | 템플릿 헬스체크(기존 collector와 같음), 드라이버 예외는 그 장치만 재연결 | C15 몫 **미확인** |
| S3-23 | 다른 장치 토픽 발행 → ACL 거부 | `localbus-render`가 `acl.drivers`의 허용 줄만 붙인다(자기 장치 raw·birth·conn, 와일드카드·pattern·cmd/* 버림), 계정 `c01-{name}` | localbus 이미지 실행 시험 **확인** (2026-12-31, 아래 S3-37과 같은 실행: 허용 밖 줄 2개 거부 로그). 렌더링은 C15 몫 |
| S3-24 | 자원 상한 초과, `native: true` → 거부 | 수집 호스트 기동 검사(같은 검사기), driver-tck T1 | TCK·검사기 경로만. C15 거부는 **미확인** |
| S3-25 | 쓰기 대행 정상 흐름 | v2.3(B16-4)에서 **폐기**: 수집 드라이버는 읽기 전용. 명령 링크 경로는 S3-35 (C04 담당) | 해당 없음 |
| S3-26 | `allowWrite: false` → 거부 | v2.3에서 **폐기** (`allowWrite` 없음) | 해당 없음 |
| S3-27 | C04 강제 종료 → 3초 안에 HB_EDGE 정지 | v2.3: HB_EDGE는 C04만 올린다(수집 호스트 `heartbeat()`·`cmd/alive` 없음). S3-40 (C04 담당) | 수집 쪽 해당 없음 |
| S3-28 | 다른 컨테이너의 cmd/write 발행 → ACL 거부 | v2.3: `cmd/write` 토픽 자체가 없다. 기본 ACL·드라이버 ACL에서 쓰기 대행 줄 제거 (S3-37) | `Contract20FilesTest.localBusAclHasNoWriteProxyTopics` **확인** |
| S3-29 | 같은 writeId 재전달 → PLC 재실행 0 | v2.3에서 **폐기** (`WriteProxy` 제거). SEQ 재전송 재실행 0은 명령 링크 핸드셰이크 5종(C04·cmdlink-tck 담당) | 해당 없음 |
| S3-30 | 거부 목록 다이제스트 → 적용 안 함·복귀 | `config/driver-denylist.yaml`(`digests: []`) 제공 | C15 몫 **미확인** |
| S3-31 | 기존 3종을 팩으로 옮긴 뒤 기존 기준 재통과, IF-1 | 공식 팩 opcua·modbus·lora 2.0.0(수집 SPI 2), 번들에서 정적 collector 제거 | 단위 **확인** 2026-12-31: `collector-host` 9, `drivers:opcua` 1, `drivers:modbus` 3, `drivers:lora` 3, `driver-sdk:driver-tck` 9 통과, driver-tck 4팩 모두 `TCK RESULT: PASS`(opcua·lora 경고 2, modbus 경고 1 — 의존 jar의 금지 API 참조와 라이브러리 공용 데몬 스레드, demo 경고 0). 연기(`dev/smoke.sh`)는 **미실행** (명령 링크 팩·C04 3.0.0이 아직 빌드되지 않는다) |


### B16 계약 2.0 (S3-19 재, S3-32–S3-37) — 이 파트(수집 쪽) 몫

확인일 2026-12-31. C04·명령 링크(S3-35, S3-38–S3-40)는 C04 담당 절, C15 단계(S3-33·34의 적용 거부, SIGHUP 보내기)는 P2 몫이다.

| # | 시나리오 | 이 파트의 구현 | 확인 |
|---|---|---|---|
| S3-19 (재) | 드라이버 추가 → `collector-{name}` 1개만, 다른 컨테이너 재시작 0 (SIGHUP) | 로컬 버스 진입점(PID 1)이 `localbus-render` → Mosquitto 자식 → `trap HUP`(다시 렌더링 후 `kill -HUP`) 반복. 렌더링은 임시 파일 → `mv`, 실패하면 기존 계정 유지 | localbus 이미지 실행 시험 **확인**: 새 계정 `c01-demo`는 SIGHUP 전 인증 실패(5) → `docker kill -s HUP` 뒤 접속(27, 시간 초과 = 접속 성공), 재시작 0·StartedAt 그대로, `docker stop` 종료 코드 0. C15가 SIGHUP을 보내는 쪽과 컨테이너 생성 1개는 P2 몫 **미확인** |
| S3-32 | 변환한 v2 설정으로 수집 → 변환 전과 같은 raw·birth | 수집 호스트가 v2 `Device`를 그대로 `DriverContext`로, 공식 팩이 `addr`·`params`로 같은 프로토콜 주소를 쓴다. `dev/render*` 커넥터 파일을 v2로 변환 | 단위 **확인** (`HostSpi2Test.deviceContextCopiesV2DeviceAsIs`, `ModbusDriverTest.addrParamsAndConnectFailure`, `LoraDriverTest`의 addr 필드 경로, TCK 예시 장치). 실제 설비 대비 raw 비교는 **미실행** (연기 미실행) |
| S3-33 | 스키마 위반 설정 → 적용 거부 | 공식 스키마 4종이 장치·`params`·태그를 닫고(B16-3 규칙 포함), 수집 호스트는 1.x 필드·알 수 없는 필드가 있는 커넥터 파일을 건너뛴다 | 스키마 규칙 단위 **확인** (`Contract20FilesTest.hardcodedRulesNowLiveInPackSchemas`). C15 종료 20은 P2 몫 **미확인** |
| S3-34 | SPI 1 팩, 스키마 없는 팩 → 게시·적용 거부 | driver-tck TS(스키마 없음·프로파일 밖·예시 불통과 FAIL), T1·T3(SPI 1 FAIL), `driverStage`·`pack.sh`가 스키마 없으면 포장 거부, 수집 호스트 SPI 1 거부 | 단위 **확인** (`DriverTckSchemaTest` 6건, `HostSpi2Test`). `bundlectl push-driver`·C15 거부는 P2 몫 **미확인** |
| S3-36 | 수집 호스트 코드에서 `opcua`·`modbus`·`lora` 검색 → 시험·예시 말고 0건 | `WriteRoute`(BUILTIN_DRIVERS) 제거, `DeviceContext` 정규화 제거 | `grep -rniE 'opcua|modbus|lora' collector-host/src/main edge-common/src/main/java/com/myiot/edge/common/driver` → 0건 **확인** (edge-common `ModbusCodec`은 시험 키트 가짜 PLC용으로 남김) |
| S3-37 | 수집 드라이버 컨테이너가 `cmd/*`에 발행 → ACL 거부, SPI에 쓰기 API 없음 | 기본 ACL에서 쓰기 대행 줄 제거(3.1.0부터 기본 ACL에 수집 계정 `c01` 자체가 없다), 드라이버 ACL은 raw·birth·conn 쓰기만, 수집 호스트는 구독 없음, driver-tck T7(쓰기 메서드 흔적 FAIL) | localbus 이미지 실행 시험 **확인**: `c01-demo`가 `local/v1/cmd/ack`·`raw/DEMO-01`에 발행 → 구독자(c03)는 raw만 받음, `acl.drivers`의 `cmd/result`·`cmd/write` 줄 거부 로그 |
| S3-41 (점검 A-02) | 번들 tar에 `credentials/`가 없다. 두 엣지의 c03 비밀번호가 다르다. 드라이버 컨테이너가 `c01`·남의 `c01-{name}`으로 접속하면 인증 실패 | 번들 3.1.0: `config/localbus/credentials/` 삭제, 기본 ACL에서 `c01` 삭제, `localbus-render`는 `render/localbus/credentials`의 허용 이름만 계정으로, 서비스는 렌더링된 자기 계정 파일만 마운트, `policy-check` S4·D1·B4, `build-bundle.sh assemble`이 credentials를 거부 | 단위 **확인** 2026-12-31(`TestkitTest.assembledBundleHasNoLocalBusCredentials`·`servicesMountOnlyTheirRenderedLocalBusAccount`, `Contract20FilesTest`). localbus 이미지 실행 시험 **확인** 2026-12-31: 렌더링 디렉터리에 `c03`·`c04`·`c05`·`c01-demo`와 금지 이름 `c01` 파일을 두고 기동 → `ignoring credential file c01`, `accounts: base 3 + driver 1`; `c01`(예전 고정 비밀번호)·`c03`(예전 번들 비밀번호)·`c01-demo`(틀린 비밀번호) 접속은 `not authorised`(종료 코드 5), 렌더링된 `c03` 접속 성공; 구독자 c03은 `c01-demo`의 `raw/DEMO-01`과 c05의 `conn/DEMO-01`만 받고 `c01-demo`의 `raw/OTHER-01`·`cmd/ack`, c04의 `conn/DEMO-01`은 받지 못함; SIGHUP 뒤에도 계정 유지. "두 엣지의 비밀번호가 다르다"와 엣지에서의 적용은 C15 2.1.0 몫 (P2) **미확인** |
| 점검 B-03 | 수집 컨테이너가 죽어도 retained `conn(true)`가 남지 않는다 | 수집 호스트 종료 훅 `conn(false, "collector stopped")`, C05 `CollectorWatch`(무응답 3회 → `conn(false, "collector unreachable")`), C05 ACL `conn/+` 쓰기 | 단위 **확인** 2026-12-31(`DeviceWorkerTest` 2건, `CollectorWatchTest` 5건), C05 계정의 conn 발행은 위 localbus 실행 시험에서 **확인**. 실제 컨테이너를 `docker kill`해 15초 뒤 DDEATH를 보는 스택 시험은 **미확인** |

### C04 명령 링크 (B16-4)

- C04 3.0.0에는 프로토콜 코드가 없다. `CMD_LINKS`(C15가 `render/compose.cmd.yaml`로 줌)의 각 이름에 대해 `/opt/iiot/cmdlinks/{name}/lib/*.jar`를 격리 클래스 로더로 올리고(`cmdlink-sdk/cmdlink-host`), 장치마다 `command.link`의 링크로 **프로토콜 중립 핸드셰이크**를 돈다: `CMD_REQ` 내림·확인 → `CMD_SEQ`·`CMD_CODE`·`CMD_VALUE` → `CMD_REQ` → `CMD_ACK`/`CMD_NAK` → `EXECUTED` → `CMD_DONE` → `CMD_RESULT` → `readTag` 재읽기 → `VERIFIED`/`E_READBACK`.
- `command.params`: `ackTimeoutMs`(기본 2000), `doneTimeoutMs`(기본 10000), `readbackTolerance`, `precondition.tolerance`. 링크 스키마는 이 키를 받아야 한다.
- HB_EDGE는 명령 장치마다 1초 주기로 C04가 링크로 쓴다. 링크 호출은 잠금으로 겹치지 않는다.
- 사전조건 현재값(D-9): 로컬 버스 `local/v1/raw/{dev}` 최근값 → 없거나 수집 주기 × 2보다 오래됐거나 BAD면 링크 `readTag`.
- 공식 링크 팩: `cmdlinks/opcua`, `cmdlinks/modbus`, `cmdlinks/demo` (2.0.0, `minCmdVer 3.0.0`, `review.reviewers 2`). 만드는 법은 `docs/guides/cmdlink-developer-guide.md`.

| ID | 시나리오 | 결과 |
|---|---|---|
| S3-35 | 명령 링크 경로 명령 왕복 | **확인**: 통합 `check.sh --cmd`(opcua 링크) `VERIFIED`, 엣지 쌍 `WELD-EDGE-013`에서 `VERIFIED`(운전 상태 아닐 때는 PLC 인터록 `NAK 3`), `cmdlink-tck` 5종 |
| S3-38 | 번들 키 서명·종류 불일치·리뷰어 1인 링크 팩 | C15 시험 키트 **확인** (P2) |
| S3-39 | 링크 갱신이 헬스 게이트 실패 → 그 링크만 직전 버전 | C15 시험 키트 **확인** (P2), cmd 헬스는 링크 적재 실패 시 DOWN |
| S3-40 | C04 강제 종료 → HB_EDGE 정지 | 설계·단위 시험 (HB 주기가 C04 안에만 있음). 실기 미확인 |

## 8. 하지 않은 것, 스펙과 다른 점

### 하지 않은 것

- **B16 통합 확인**: 통합 스택(`check.sh --cmd`)과 엣지 쌍에서 S3-32·S3-33·S3-35·S6-07·S3-19를 확인했다 (B16 사양 §8). `dev/smoke.sh`는 다시 돌리지 않았다.
- **TPM·PKCS#11**: 개인키는 PEM 파일(`/etc/iiot/certs/edge.key`)만 지원한다 (규약 §6). `key.ref`를 읽어 PKCS#11로 TLS를 맺는 코드는 없고, 그래서 `bundle/compose.yaml`의 `devices: /dev/tpmrm0`도 주석으로 막아 두었다 (TPM 없는 개발 호스트·dind에서는 그 매핑 때문에 컨테이너가 만들어지지 않는다). 키 파일이 없으면 C03는 기동하지 않는다.
- **OPC UA 보안**: 보안 정책 None만 쓴다. Basic256Sha256 + 사용자 인증은 구현하지 않았다 (`security`가 `none`이 아니면 연결을 거부한다).
- **상용 SW 연결** (스펙 03 §5.3): `vendor-*` 프로파일과 `local/vendor/#` → 계약 JSON 어댑터는 없다. `connector: vendor` 장치의 명령은 v2.3부터 다른 장치와 같이 `command.link`의 명령 링크로 간다 (상용 SW의 OPC UA에 쓰는 링크를 둔다).
- **B05 C15 쪽** (P2 몫): 팩 받기·서명 검증·풀기, `render/compose.drivers.yaml`·`render/localbus/` 렌더링, 드라이버 단위 롤백, 거부 목록 적용, DOCKER-USER egress 제한. 이 파트는 템플릿·거부 목록 파일·수집 호스트·localbus 병합만 만든다. 그래서 S3-19–24·28·30은 이 파트만으로 끝까지 확인할 수 없다 (7장).
- **B05 드라이버 jar의 slf4j 로그**: 팩 안 라이브러리(Milo, j2mod, HiveMQ)의 slf4j는 호스트 로거에 닿지 않는다(격리). 드라이버 자신의 로그는 `DriverLogger`로 호스트에 간다.
- **driver-tck의 금지 API 검사**는 드라이버 자신의 jar만 실패로 본다. 의존 jar(Netty 등)는 setAccessible·네이티브 로드 참조가 있어 경고로만 내고 SBOM 검수에 맡긴다. 리플렉션 문자열 우회는 찾지 못한다.
- **새 프로토콜 시험 대역**: 시뮬레이터에 프로토콜 서버 SPI(B16-9)와 예제 `demo` 서버가 있다. 새 프로토콜 드라이버·링크를 만들 때 같은 프로토콜 서버를 그 SPI로 추가한다.
- **Sparkplug TCK(S3-01), 성능·장시간 시험(S3-02, S3-03, S3-05의 지연 p95)**: 실행하지 않았다 (규약 §6).
- **전원 차단 시험(S3-09)**: 실행하지 않았다. WAL + 1초 커밋 + "커밋 뒤 로컬 버스 PUBACK"(B02) 순서로 설계만 맞췄다. 커밋 전 행은 PUBACK을 받지 못했으므로 Mosquitto가 다시 보낸다 (Mosquitto 자체의 영속 저장 주기 `autosave_interval 30`은 별개).
- **링 승격·자동 롤백**: CI는 `ring-5` 태그를 옮기는 데까지다.
- **스키마 검사**: `bundle.yaml`은 필드 검사만 한다. JSON Schema 파일은 쓰지 않는다.
- **B02 남은 것**: 섀도 `config.uplink`(L2 승인 대상) 적용 경로 없음 — 태그 그룹은 기동 때 파일에서만 읽는다. (C15가 `render/uplink.yaml`을 렌더링하고 번들 `uplink`가 마운트한다.)
- **Eclipse Tahu 라이브러리**: 쓰지 않는다. 계약 라이브러리가 Tahu의 `sparkplug_b.proto`로 만든 클래스(`org.eclipse.tahu.protobuf`)와 `SparkplugCodec`으로 인코딩한다.

### 스펙과 다르거나 스펙이 정하지 않아 정한 것

| 항목 | 내용 |
|---|---|
| 헬스체크 재시도 | 번들의 서비스 헬스체크를 10초 × 3회(로컬 버스는 5초 × 6회)로 줄였다. 처음에는 10초 × 6회였다. 정지한 컨테이너를 Docker가 약 30초 만에 unhealthy로 판정해야, C15의 재시작(20초 × 2회 연속)과 합쳐 스펙 02의 S2-07 "90초 이내"를 지킨다. 기동 직후는 `start_period` 60초가 막아 준다 (2026-12-01 결정, 스펙 02 README 6장) |
| C04의 엣지 ID | 스펙 00 §9 표는 인증서를 C03에만 마운트한다. C04도 대상 검사(G4-2)에 `{G}`·`{E}`가 필요하고 ID는 인증서에서만 읽어야 하므로 공개 인증서 `edge.crt` 한 파일만 읽기 전용으로 마운트했다 |
| C05의 지표 수집·섀도 적용 경로 | 스펙은 "C03에서", "C05에 전달"만 정한다. `edge-internal` 안의 HTTP(`/internal/stats`, `/internal/settings`)로 했다. 로컬 버스 토픽은 더하지 않았다 |
| 로컬 버스 계정 | 번들에 없다 (3.1.0, 점검 A-02). C15가 엣지마다 만든 `render/localbus/credentials/{계정}` 파일을 서비스가 하나씩 붙인다. `.env` 허용 키에 비밀번호가 없고 R11 취지에 맞춰 환경변수 대신 파일로 넘긴다. 개발 모드만 `dev/render/localbus`의 고정 파일을 쓴다 |
| 죽은 수집 서비스의 `conn` | 스펙은 `conn` 발행자를 C01로만 둔다. 계정 하나에 Will이 하나뿐이라 장치별 Will을 쓸 수 없어, 수집 호스트 종료 훅(`collector stopped`)과 C05의 대신 내기(`collector unreachable`, `/internal/stats` 무응답 3회)로 나눴다. C05 계정에 `conn/+` 쓰기를 더했다 (점검 B-03) |
| `journal.commitMs` | 주기 커밋 간격으로 쓴다. 로컬 버스 PUBACK이 기다릴 때의 커밋 간격은 그 1/10로 정했다 (기본 1,000 → 100ms, 이전의 고정값과 같다). 500건·PUBACK 50건 즉시 커밋은 설정과 무관하다 (점검 B-05) |
| 핸드셰이크 정리 시간 | 앞 요청 정리(REQ=0 뒤 ACK·NAK·DONE 내림) 대기는 `ackTimeoutMs`와 같은 값이다. 넘으면 SEQ·CODE·VALUE·REQ=1을 쓰지 않으므로 이때의 `E_PLC_TIMEOUT`은 PLC 미실행이 확실하다 (점검 A-05) |
| REPLAY 속도 하한 | 실시간 유입이 0이면 한도도 0이 되어 재전송이 끝나지 않는다. 하한 1건/초(`UPLINK_REPLAY_MIN_RATE`)를 두었다. 유입이 0.2건/초보다 많으면 스펙대로 유입률 × `replayFactor`다 |
| 되감기 기준 | "끊기기 직전 10초"는 HOLD에 들어간 시각 − `rewindSeconds` 이후의 기록이다. 재기동 뒤에는 마지막으로 보낸 기록의 시각을 끊긴 시각으로 본다 |
| REPLAY 중 다시 HOLD | 커서는 밀린 분량의 위치에 남는다. 그 사이 실시간으로 보낸 기록은 다음 복귀 때 `is_historical`로 한 번 더 간다 (중복 허용 원칙) |
| 재전송 대상 | data와 sys만 다시 보낸다. 저널의 birth 정의·conn 기록은 현재 상태를 BIRTH·DEATH로 알리므로 재전송하지 않는다. 재전송 때문에 DBIRTH를 낸 장치가 지금 끊겨 있으면 재전송이 끝난 뒤 DDEATH를 낸다 |
| `buffer_bytes` | 저널 파일 크기가 아니라 미송신 + 미확인 페이로드 바이트다 (다 보냈고 다 확인됐으면 0). 파일 크기는 Prometheus `iiot_uplink_journal_bytes` |
| B02 "상태 값" | 샘플러의 즉시 조건 "상태 값 변화"를 Boolean·String 타입 메트릭으로 정했다. Int 상태 코드(`run/state` 등)를 즉시로 보내려면 `alwaysLive` 그룹에 넣는다 |
| B02 CONGESTED 조건 | ack 방식에서 단계가 S1 이상이거나 송신 윈도우가 가득 찼을 때. 미송신 행만 있으면 REPLAY |
| B02 ack 방식 판정 | `data/ack`를 한 번이라도 받으면 켜고 재기동 뒤에도 유지한다. 확인 대상으로 보낸 뒤 10분 동안 ack가 없으면 꺼진다 (브리지를 1.0으로 내린 경우). 꺼진 동안 보낸 행은 확인 없이 완료(3)다 |
| B02 왕복 p95 | 최근 512개 표본 가운데 60초 안에 들어온 것만 본다. 혼잡이 풀린 뒤 오래된 큰 값이 단계를 붙잡지 않게 |
| 사이트 브로커 세션 | Sparkplug 3.0대로 clean start다. 엣지가 끊긴 동안의 `cmd/req`(QoS 1)는 브로커에 쌓이지 않는다 (명령은 TTL이 짧다) |
| `quality` property | 계약 `SparkplugCodec`대로 키 `Quality`, Int32 코드(192·64·0)로 싣는다. DATA에도 항상 싣는다 |
| NDATA의 새 메트릭 | NBIRTH에 없는 `_sys/*` 이름(새 장치의 `plc_conn/{id}` 등)이 나오면 BIRTH를 다시 낸 뒤 NDATA를 보낸다 |
| ACK의 `plcReason` | `E_PLC_REJECT`의 PLC 사유 코드를 계약 `CmdAck`에 없는 필드 `plcReason`으로 더했다 |
| `EXPIRED` | 수신 때 이미 만료면 `REJECTED/E_EXPIRED`, 앞 명령을 기다리다 TTL이 지나면 `EXPIRED`(reasonCode `E_EXPIRED`) |
| 중복 기록 시점 | 검사 1–3을 통과한 `commandId`를 바로 이력에 남긴다. 5–7에서 거부된 명령을 같은 ID로 다시 보내면 `E_DUP`다 |
| `commandId`를 읽을 수 없는 요청 | ACK를 낼 ID가 없어 버리고 지표(`iiot_cmd_rejected_total`)만 올린다 |
| `edge-ot` 네트워크 | internal로 두지 않았다 (설비 망으로 나가야 한다). 운영의 물리 망 연결(macvlan 등)은 C15·설치 쪽 몫이다 |
| 개발 모드 한도 | 메모리 한도를 표보다 낮췄다 (개발 PC). `bundle/compose.yaml`은 표 그대로다 |
| 이미지 Dockerfile | 공용 `java.Dockerfile` 대신 파트 안 `docker/edge-java.Dockerfile`. 진입점(`docker/entrypoint.sh`)이 root로 시작해 `/var/lib/iiot/buffer`·`/var/lib/iiot/cmd`의 소유권을 맞춘 뒤 uid 1001로 내려간다 (C15가 root로 만든 호스트 디렉터리에도 저널을 쓸 수 있게). 인자를 jar에 넘긴다 |
| 재읽기 | 다시 읽은 대상 태그뿐 아니라 PLC가 돌려준 `CMD_RESULT`(적용 후 값)도 목표값 ± 허용오차 안이어야 `VERIFIED`다 (스펙 01의 `readbackDrift` 장애는 `CMD_RESULT`만 바꾼다) |
| LoRa | LNS 접속은 MQTT 3.1.1, 인증 없음 또는 `mqtts` 기본 TLS. 배터리는 `object.battery`·`batteryLevel`·`bat`에서 찾는다. 수집 주기 섀도는 적용하지 않는다 |
| B05 LoRa 동작 변화 | 팩으로 옮기면서 (1) 변경분 판정을 호스트가 하므로 같은 값의 uplink는 raw로 다시 나가지 않는다(rssi·snr처럼 바뀐 것만), (2) 무수신으로 끊긴 센서는 다음 uplink까지 `connect()`가 최대 20초 기다리고 호스트 백오프(최대 30초) 사이에는 LNS 접속을 45초 남겨 둔다, (3) LNS 브로커에 5초 안에 붙지 못하면 그 센서들은 `conn(false, "LNS broker unreachable")`다 (예전에는 기동 때 무조건 conn(true)). 무수신 배수는 환경변수 대신 장치 `params.missFactor` |
| B05 구독형 처리 | 구독형 드라이버(opcua, lora)가 sink로 넘긴 값을 호스트가 수집 주기마다 모아 raw 1건으로 낸다. OPC UA 세션 확인(5초)은 드라이버 안의 데몬 스레드가 하고 실패하면 `sink.disconnected()` |
| 사전조건 신선도 | raw는 변경분만 오므로 태그 단위가 아니라 장치 단위로 본다: 그 장치의 raw가 수집 주기 × 2 안에 하나라도 왔으면 각 태그의 마지막 값을 현재값으로 쓴다. 없거나 오래됐으면 C04가 명령 링크 `readTag`로 직접 읽는다 (v2.3 B16-4) |
| B05 수집 호스트 버전 | 이미지 `iiot/collector-host` 3.0.0(`HostVersion`, v2.3 B16). 다른 서비스의 `agentVersion`(`EdgeVersion` 1.0.0)은 그대로 두었다 (업링크와 같이 올릴 값이라 B02와 맞춰 정한다) |
| R9 | localbus·health·cmd·드라이버 서비스는 `read_only: true` + tmpfs(`/mosquitto/run`, `/tmp`). cmd의 SQLite 네이티브 라이브러리는 noexec tmpfs를 피해 이력 볼륨(`org.sqlite.tmpdir`)에 푼다. uplink 블록은 B02 담당 몫이라 손대지 않았다 |

### 계약 라이브러리에 올릴 후보

- `SysTypes`(uplink): `_sys/*` 메트릭별 Sparkplug datatype 표. 브리지·허브가 같은 표를 쓰면 좋다. B02 신규 이름의 타입(`SysMetrics` 주석과 같다)도 넣었다.
- `InternalApi.JournalStats`(edge-common)의 B02 필드(`uplinkMode`, `samplingDivisor`, `journalUnacked`, `journalUnsent`, `journalCompleteUntilTs`, `journalResent`, `ackRttP95Ms`, `localbusDropped`, nullable — 이전 8개 필드 생성자도 남김): 업링크는 `UplinkStats`로 같은 이름을 낸다. C05 상태 파일은 이 값을 `EdgeStatus.uplink`에 채운다. 계약 `SysMetrics` 옆에 둘 만하다.
- jid 블록 크기 10,000과 User Property 이름 `jid`·`tier`, tier 값 `live`·`backfill`: 지금은 문자열 상수다 (`KafkaHeaderNames.JID`·`TIER`는 Kafka 헤더용).
- 섀도 desired·reported JSON 형식 (`ShadowPolicy`의 키 `version`, `scanIntervalMs`, `logLevel`, `applied`, `rejected`).
- `CmdAck.plcReason` 필드.
- `ModbusCodec`(edge-common): REAL 2워드 big-endian 인코딩·디코딩, 타입별 기본 워드 수. 시뮬레이터(`WordCodec`)와 같은 규칙이다.
- `ConnectorFiles`(edge-common): `connectors/{deviceId}.yaml` 읽기 규칙 (C15가 쓰고 C01·C04가 읽는다).
- `PolicyCheck`(testkit): 스펙 03 §2 서비스 표, 허용 `.env` 키 변수 검사, `bundle.yaml` 형식 검사. `BundlePolicy` 옆에 둘 만하다.
- `CommandSigner.Request`(testkit): 명령 시험 서명기 입력 (P4도 쓴다).
- `LoraUplink`(drivers/lora): ChirpStack 계열 uplink JSON 모델 (스펙 01 LNS 흉내와 공유).
- B05: `CollectorApi.Stats`(수집 호스트 `/internal/stats`, INTERFACES §1.4 + hostVer·errCount·scanIntervalMs), `HostMetrics.lastLocalOp` 필드, C04 `/internal/stats`의 `last`(`CmdStatus`). (v2.2의 `drivers/cmdarea`·`drivers[].allowWrite` 후보는 B16-4로 없어졌다: 핸드셰이크는 `cmdlink-sdk/cmdlink-host`의 `LinkHandshake`, 필드 enum은 명령 링크 SPI `CommandField`다.)
- MQTT client id 조립(`edge-{E}`)과 사이트 스텁 ACL 패턴: `Topics`에 도우미가 없다.
