# 명령 링크 개발 안내서 (B16-10)

| 항목 | 내용 |
|---|---|
| 대상 | 명령 링크를 만드는 플랫폼 조직·프로젝트 조직·벤더 개발자, 검수자, 현장 안전 담당 |
| 기준 | 계약 `2.0`, 명령 링크 SPI `"1"` (`com.myiot:iiot-cmdlink-spi:1.0.0`), C04 `iiot/cmd-agent` `3.0.0`, 공식 링크 팩 `2.0.0` |
| 근거 사양 | 현재: `docs/specs-v2.3/iiot-platform-architecture.md`(아키텍처 v2.5) §6.5.2·§10.1, `docs/specs-v2.3/iiot-implementation-spec.md`(구현 사양서 v2.4) §2.4·§2.7·§5.4. 이력(결정 기록): `docs/specs-v2.2/B16-collector-generalization.md` B16-4·B16-10, `docs/specs-v2.2/INTERFACES-v2.3.md` §3–§4 |
| 기준 코드 | 이 문서는 코드를 기준으로 썼다. 사양과 코드가 다른 곳은 본문에 "현재 동작"으로 적었다 |
| 함께 볼 문서 | 수집 드라이버편 [`driver-developer-guide.md`](driver-developer-guide.md) (커넥터 스키마 작성법, 금지 API, 컨테이너 제약은 그 문서를 따른다) |

> **명령 링크는 PLC 명령 영역의 필드를 읽고 쓰기만 한다. 판정하지 않는다.**
> 검증·순서·시간 초과·재읽기 판정·재시도는 모두 C04가 한다. 링크가 판정을 흉내 내면 검수에서 떨어진다.

---

## 1. C04와 링크의 책임 경계

### 1.1 누가 무엇을 하는가

| 일 | C04 (`cmd-agent`) | 명령 링크 |
|---|---|---|
| G4 검증 1–6 (서명·`kid`, 대상, 만료, 중복, 로컬 스위치, 화이트리스트) | 한다 (`G4Verifier`) | 모른다 |
| G4-7 사전조건 | 판정한다 | 값만 준다 (`readTag`, 1.4) |
| 장치별 직렬 실행 (한 장치에 한 명령) | 한다 (장치별 단일 스레드 실행기) | 모른다 |
| 핸드셰이크 순서·시간 초과 | 한다 (`LinkHandshake`) | 부르는 대로 필드 하나를 쓰거나 읽는다 |
| `CMD_SEQ` 값 계산 | 한다 (`CommandArea.seqOf(commandId)`) | 받은 값을 쓴다 |
| 재읽기 판정 (`VERIFIED`·`E_READBACK`) | 한다 (`Readback`) | 태그 현재값만 준다 (`readTag`) |
| HB_EDGE 1초 주기 | 한다 | `write(HB_EDGE, n)`을 받으면 쓴다 |
| 연결 끊김 뒤 재접속 | 한다 (다음 하트비트 때 새 인스턴스로) | `connect()`·`close()`만 |
| 필드 주소 계산 (`command.base` + 오프셋 → 프로토콜 주소) | 모른다 | **한다** |
| 프로토콜 I/O, 타입 변환 (REAL 2워드 등) | 모른다 | **한다** |
| ACK 발행 (`local/v1/cmd/ack`) | 한다 | 모른다 |

| 규칙 | 수준 |
|---|---|
| 링크는 쓰기 필드(`HB_EDGE`, `CMD_SEQ`, `CMD_CODE`, `CMD_VALUE`, `CMD_REQ`) 말고는 PLC에 쓰지 않는다 | MUST |
| 링크는 재시도·대기·순서 바꾸기·값 보정을 하지 않는다. 실패하면 `LinkException`을 던지고 끝낸다 | MUST |
| 링크는 명령 영역과 재읽기 태그 말고 다른 주소를 읽거나 쓰지 않는다 | MUST |
| 링크는 백그라운드에서 PLC에 스스로 쓰지 않는다 (HB_EDGE도 C04가 부를 때만) | MUST |
| 링크는 로컬 버스·파일·네트워크로 다른 곳에 값을 내보내지 않는다 | MUST |

### 1.2 왜 수집 드라이버와 나눴는가 (B16 D-2, D-6)

| 이유 | 내용 |
|---|---|
| 책임이 다르다 | 수집은 대량·읽기, 제어는 안전·쓰기다. 장애 영향과 검수 수준이 다르다 |
| 검수 대상을 줄인다 | 쓰기 코드가 명령 링크 팩에만 있다. 수집 드라이버(SPI 2)에는 쓰기 API가 없다 |
| 판정이 한 곳에 있다 | 링크는 C04 프로세스 안(전용 클래스 로더)에서 돈다. G4·HB_EDGE·직렬 실행이 한 프로세스에 있고 로컬 버스 쓰기 토픽이 없다 (`cmd/write`·`cmd/result`·`cmd/alive`는 없앴다) |
| 프로토콜이 늘어도 규칙은 그대로 | 핸드셰이크·사유 코드는 C04의 프로토콜 중립 코드 하나다 (아키텍처 §10.1) |

### 1.3 명령 한 건의 흐름 (C04 `CommandProcessor` 기준)

```
local/v1/cmd/req 수신 → RECEIVED
 → G4 1–6 (실패: E_SIG·E_TARGET·E_EXPIRED·E_DUP·E_LOCAL_DISABLED·E_WHITELIST)
 → 장치별 실행기 대기 (기다리다 TTL 지남: EXPIRED/E_EXPIRED)
 → 링크 연결 확인 (없음: E_PLC_TIMEOUT)
 → G4-7 사전조건 (실패: E_PRECONDITION)
 → 핸드셰이크 (NAK: E_PLC_REJECT + plcReason, 시간 초과·LinkException: E_PLC_TIMEOUT)
 → DONE → EXECUTED
 → 재읽기 (CMD_RESULT와 readTag가 목표 ± 허용오차 안: VERIFIED, 아니면 E_READBACK)
```

- `EXECUTED`는 핸드셰이크가 `CMD_DONE`까지 끝난 뒤에 나간다 (ACK만 받은 시점이 아니다).
- 핸드셰이크 정리 규칙 (2026-12-31 점검 A-05, `cmdlink-host` `LinkHandshake`): ① 시작할 때 `CMD_REQ=false`를 쓰고 앞 요청의 `CMD_ACK`·`CMD_NAK`·`CMD_DONE`이 내려가기를 기다린다. `ackTimeoutMs` 안에 내려가지 않으면 **새 요청을 쓰지 않고** `E_PLC_TIMEOUT`으로 끝낸다 (PLC 미실행 확정 — 묵은 DONE을 새 결과로 읽지 않기 위해서다). ② 끝난 뒤 `CMD_REQ`를 내리다 링크가 예외를 던져도 이미 얻은 결과(DONE·NAK)는 바뀌지 않고 경고만 남는다. 링크 개발자가 할 일: `read(CMD_ACK|CMD_NAK|CMD_DONE)`이 PLC의 **현재** 값을 돌려주게 한다 (캐시한 값을 돌려주면 ①에서 막히거나 잘못 통과한다, MUST).

### 1.4 사전조건 현재값 (B16 D-9)

사양(B16-4 MUST)은 "사전조건 현재값은 C04가 `local/v1/raw/{deviceId}`로 받는다"이다. 코드(`CommandProcessor.tagReader`, `LatestValues`)는 여기에 대체 경로가 있다.

| 순서 | 동작 |
|---|---|
| 1 | 로컬 버스 최근값을 본다. 신선도는 장치 단위: 그 장치의 raw가 마지막으로 온 지 `2 × scanIntervalMs` 이내 |
| 2 | 다음 중 하나면 **링크 `readTag(tag)`로 PLC를 직접 읽는다**: 그 장치 값이 아직 없음, 오래됨, 그 태그 값 없음, 품질 `BAD` 또는 값 null, 숫자 아님 |
| 3 | `readTag`도 실패하면 `E_PRECONDITION` ("cannot read …") |

- 이 대체 경로는 2026-12-31 결정(B16 D-9)으로 정해진 동작이다. 링크 개발자는 `readTag`가 재읽기뿐 아니라 사전조건에도 불린다고 보고 만든다 (MUST).
- 품질 `BAD`일 때도 링크 읽기로 넘어가는 점은 현장 안전 담당 확인 항목이다 (8.3).

---

## 2. 명령 영역 필드표와 주소 계산

### 2.1 필드표 (`CommandField`, 계약 `CommandArea`와 같은 오프셋)

오프셋·워드는 Modbus holding register 워드 기준이다. 영역 전체는 13워드(`CommandField.WORDS`).

| 이름 (`CommandField`) | 오프셋 | 워드 | 타입 | 방향 (엣지 기준) | C04가 하는 일 |
|---|---|---|---|---|---|
| `HB_EDGE` | +0 | 1 | `UINT16` | WRITE | 1초마다 1씩 올린다 (16비트 순환) |
| `HB_PLC` | +1 | 1 | `UINT16` | READ | (3.0.0은 읽지 않는다) |
| `CMD_SEQ` | +2 | 1 | `UINT16` | WRITE | `commandId` 해시 하위 16비트 (0이면 1) |
| `CMD_CODE` | +3 | 1 | `UINT16` | WRITE | 화이트리스트 명령 코드 |
| `CMD_VALUE` | +4 | 2 | `REAL` | WRITE | 목표값 (상위 워드 먼저) |
| `CMD_REQ` | +6 | 1 | `BOOL` | WRITE | 요청 올림·내림 |
| `CMD_ACK` | +7 | 1 | `BOOL` | READ | 수락 확인 |
| `CMD_NAK` | +8 | 1 | `BOOL` | READ | 거부 확인 |
| `CMD_REASON` | +9 | 1 | `UINT16` | READ | NAK 사유 → ACK의 `plcReason` |
| `CMD_DONE` | +10 | 1 | `BOOL` | READ | 완료 확인 |
| `CMD_RESULT` | +11 | 2 | `REAL` | READ | 적용 후 값 → 재읽기 1차 비교 |

값 타입 (`CommandField.Type`)

| 타입 | `write`에 C04가 넘기는 값 | `read`가 돌려줄 값 | C04가 받아 주는 값 |
|---|---|---|---|
| `UINT16` | `Integer` (0–65535) | `Integer` | `Number` (하위 16비트), `Boolean`(1/0) |
| `REAL` | `Float` | `Float` | `Number` |
| `BOOL` | `Boolean` | `Boolean` | `Boolean`, `Number`(0 아니면 참) |

그 밖의 타입(null 포함)을 돌려주면 C04는 `LinkException("type")`으로 본다.

PLC 거부 사유 (`CommandArea`, 스펙 01 §4.3): `3` 상태(`NAK_STATE`), `4` 범위(`NAK_RANGE`), `5` 모르는 코드(`NAK_UNKNOWN_CODE`), `9` 하트비트 없음(`NAK_NO_HEARTBEAT`, HB_EDGE가 5초 넘게 안 바뀜).

### 2.2 주소 계산 규칙

| 규칙 | 수준 |
|---|---|
| 필드 주소는 링크가 `ctx.commandBase()`(= `command.base`)와 `CommandField`로 계산한다. C04는 주소를 모른다 | MUST |
| 워드 기반 프로토콜은 `base + field.offset()`, 워드 수는 `field.words()` | MUST |
| `REAL`은 IEEE 754 단정도, 상위 워드 먼저 | MUST |
| 이름 기반 프로토콜은 base 아래 같은 이름(`HB_EDGE` … `CMD_RESULT`)으로 정해도 된다 | MAY |
| `base` 표기는 링크가 정하고 `connector.schema.json`으로 검사한다 | MUST |
| 영역이 주소 범위를 넘으면 `connect()`에서 `LinkException("config")` | SHOULD |

### 2.3 예: Modbus (`cmdlinks/modbus`)

- `command.base`: 첫 holding register 번호, 10진 문자열 (0 기준). 스키마 패턴 `^[0-9]+$`, 범위 `base + 13 ≤ 65536`.
- 주소: `ModbusCommandLink.address(base, f) = base + f.offset()`.
- `UINT16`·`BOOL`은 1워드(BOOL은 0/1), `REAL`은 2워드 상위 먼저 (FC16 한 번).

`base: "2000"` (스펙 01 시뮬레이터 PLC-03)

| 필드 | HR |
|---|---|
| `HB_EDGE` | 2000 |
| `HB_PLC` | 2001 |
| `CMD_SEQ` | 2002 |
| `CMD_CODE` | 2003 |
| `CMD_VALUE` | 2004–2005 |
| `CMD_REQ` | 2006 |
| `CMD_ACK` | 2007 |
| `CMD_NAK` | 2008 |
| `CMD_REASON` | 2009 |
| `CMD_DONE` | 2010 |
| `CMD_RESULT` | 2011–2012 |

재읽기(`readTag`)는 태그 `addr`(HR 번호 문자열)와 태그 `params.words`(없으면 타입 기본 워드 수)를 읽는다.

### 2.4 예: OPC UA (`cmdlinks/opcua`)

- `command.base`: 문자열 식별자 NodeId. 스키마 패턴 `^ns=[0-9]+;s=.+$`.
- 주소: `base + ".\"" + 이름 + "\""` (`OpcUaCommandLink.nodeId`, 계약 `CommandArea.node`와 같은 규칙).

| base | `CMD_REQ` 노드 |
|---|---|
| `ns=3;s="DB20"."Cmd"` | `ns=3;s="DB20"."Cmd"."CMD_REQ"` |

재읽기는 태그 `addr`(NodeId)를 읽는다. 이 빌드는 보안 정책 `none`만 지원한다.

> 스펙 01 시뮬레이터 README §3은 OPC UA `command.base`를 `"DB20"."Cmd"`로 적고 있다. 계약 2.0의 opcua 링크 스키마는 `ns=3;s="DB20"."Cmd"`처럼 `ns=…;s=` 접두를 요구한다. 설정에는 접두가 있는 형태를 쓴다.

---

## 3. 명령 링크 SPI 참조 (`com.myiot.edge.cmdlink`, `spiVersion "1"`)

SPI jar는 의존성이 없다. 링크 모듈은 `compileOnly("com.myiot:iiot-cmdlink-spi:1.0.0")`로 쓰고 팩에 넣지 않는다 (C04가 준다).

### 3.1 `CommandLinkFactory`

| 메서드 | 계약 |
|---|---|
| `String name()` | `cmdlink.yaml`의 `name`과 같아야 한다. 다르면 C04가 올리지 않는다 |
| `String spiVersion()` | `"1"` (`SPI_VERSION` 상수를 돌려준다) |
| `CommandLink create(LinkContext ctx)` | 명령 영역이 있는 장치 1대당 1개. **연결하지 않는다** (연결은 `connect()`). null을 돌려주지 않는다 |

- 등록: `src/main/resources/META-INF/services/com.myiot.edge.cmdlink.CommandLinkFactory`에 클래스 이름 한 줄.
- 한 팩에 이름이 같은 팩토리는 하나만 (둘이면 거부).
- C04는 재접속할 때마다 `create()`로 **새 인스턴스**를 만든다. 닫은 인스턴스를 다시 쓰지 않는다.

### 3.2 `CommandLink`

| 메서드 | 계약 | C04가 부르는 때 |
|---|---|---|
| `void connect() throws LinkException` | 장치에 붙는다. 설정 오류·접속 실패는 `LinkException`. 끝없이 기다리지 않는다 (TCK는 30초 안에 끝나야 통과) | 하트비트 스레드에서, 연결이 없을 때마다 (1초 주기) |
| `void write(CommandField f, Object v)` | 쓰기 필드 하나를 쓴다. **읽기 필드(`CMD_ACK` 등)에 쓰라고 하면 `LinkException`** (TCK L6) | HB_EDGE(1초), 핸드셰이크 |
| `Object read(CommandField f)` | 읽기 필드 하나를 읽어 2.1 타입으로 돌려준다 | 핸드셰이크 폴링 (기본 50ms 간격) |
| `Object readTag(String tag)` | 장치 태그 현재값. 태그 `addr`·`type`·`params`는 `ctx.tags()`. `Number` 또는 `Boolean`을 돌려준다. 모르는 태그는 `LinkException("config")` | 재읽기 (200ms 간격, 기본 2초), 사전조건 대체 경로 (1.4) |
| `LinkHealth health()` | 진단. **null 금지** (TCK L6). 연결 전에도 부를 수 있다 | 진단 |
| `void close()` | 스레드·소켓을 모두 닫는다. 두 번 불러도 예외 없음 (TCK L8). 예외를 던지지 않는다 | 통신 오류 뒤, 종료 때 |

### 3.3 스레드 모델

| 규칙 | 수준 |
|---|---|
| C04는 한 인스턴스를 **동시에** 부르지 않는다. 링크가 스스로 잠글 필요는 없다 | (보장) |
| 단, 호출 스레드는 하나가 아니다. 현재 C04는 하트비트 스레드 풀(`cmd-hb`, 2개)과 장치 실행 스레드(`cmd-{deviceId}`)가 장치 잠금(`DeviceLink`의 `synchronized`)을 잡고 번갈아 부른다. 스레드 고정(`ThreadLocal`, 스레드 친화 라이브러리 상태)에 기대지 않는다 | MUST |
| 핸드셰이크 전체를 잠그지 않는다. 명령 중에도 `write(HB_EDGE)`가 끼어든다 (끼어들지 않으면 PLC가 NAK 9) | (보장) |
| 호출 하나는 짧게 끝낸다. 하트비트 스레드 2개를 모든 장치가 나눠 쓰므로 느린 `connect()`·I/O는 다른 장치의 HB_EDGE를 늦춘다. 요청 시간 초과는 수 초 이내로 둔다 | SHOULD |
| C04는 호출하는 동안 스레드 컨텍스트 클래스 로더를 링크 클래스 로더로 바꿔 둔다 | (보장) |
| 링크가 만든 스레드는 `close()`에서 모두 끝낸다 | MUST |

> SPI Javadoc은 "C04는 한 링크 인스턴스를 한 스레드에서만 부른다"라고 적고 있다. 코드상 의미는 "동시에 부르지 않는다"이다 (위 표).

### 3.4 `LinkException`과 사유 코드

`new LinkException(reason, message[, cause])`. `reason`은 짧은 소문자 문자열이다. 공식 링크가 쓰는 값:

| reason | 쓰는 때 (예) |
|---|---|
| `config` | `command.base`·`endpoint`·태그 `addr` 형식 오류, 읽기 필드에 쓰기, 모르는 태그 |
| `refused`, `connect` | 접속 거부, 그 밖의 접속 실패 |
| `timeout` | 요청·접속 시간 초과 |
| `io`, `bad-status` | 읽기·쓰기 실패, 프로토콜 오류 상태 |
| `state` | 연결 전 호출 |
| `type` | 값 타입이 맞지 않음 |
| `security` | 보안 정책 불일치 |
| `interrupted` | 스레드 인터럽트 |

C04가 사유 코드로 바꾸는 규칙 (현재 코드)

| 어디서 났나 | 사유 코드 | 그 뒤 |
|---|---|---|
| 핸드셰이크 중 `write`·`read`의 `LinkException` | `E_PLC_TIMEOUT` (reason은 로그에만) | 연결을 버린다 → 다음 하트비트 때 새 인스턴스로 `connect()` |
| 링크가 던진 `RuntimeException` | C04가 `LinkException("link-error")`로 감싸 위와 같이 처리 | 같음 |
| 명령 때 연결 없음 | `E_PLC_TIMEOUT` | — |
| 사전조건 `readTag` 실패 | `E_PRECONDITION` | 연결 유지 |
| 재읽기 `readTag` 실패 (시간 안에 한 번도 못 읽음) | `E_READBACK` | 연결 유지 |
| `connect()`·`write(HB_EDGE)` 실패 | 명령 없음. `/internal/stats`의 장치 `reason` = `"{reason}: {message}"`, `errCnt` 증가 | 1초 뒤 다시 |

- C04는 `reason` 값으로 분기하지 않는다. 운영자가 원인을 가를 수 있게 위 표의 값을 쓴다 (SHOULD).
- `C04 /internal/stats`: `links: [{name, version, loaded, error, devices: [{deviceId, connected, reason, errCnt}]}]`.

### 3.5 `LinkContext`

| 메서드 | 값 |
|---|---|
| `deviceId()` | 장치 ID |
| `endpoint()` | 장치 `endpoint` (수집 드라이버와 같은 값) |
| `commandBase()` | `command.base` |
| `params()` | `command.params` (링크 고유 설정, 읽기 전용 맵) |
| `deviceParams()` | 장치 `params` (수집 드라이버와 같은 값, 읽기 전용 맵) |
| `tags()` | 장치 태그 `Tag(tag, type, addr, params)` — 재읽기용 |
| `workDir()` | 장치별 작업 디렉터리 (C04: `/var/lib/iiot/cmd/links/{deviceId}`) |
| `log()` | `LinkLogger` (`info`, `warn(msg, t)`, `debug`). C04가 장치 ID·링크 이름을 붙여 낸다 |

`params`와 `deviceParams`

| 규칙 | 수준 |
|---|---|
| 접속 값(예: Modbus `host`·`port`·`unitId`, OPC UA `security`)은 장치 `params` 한 곳에 적고 링크는 `deviceParams()`에서 읽는다 | SHOULD |
| 같은 키가 둘 다 있으면 **`command.params`가 이긴다** | MUST |
| `deviceParams`의 키는 수집 드라이버 스키마가 정한다. 링크는 자기가 읽는 키만 본다 | MUST |

`cmdlinks/modbus`의 병합 예:

```java
static Map<String, Object> merged(LinkContext ctx) {
    Map<String, Object> m = new java.util.HashMap<>();
    if (ctx.deviceParams() != null) m.putAll(ctx.deviceParams());
    if (ctx.params() != null) m.putAll(ctx.params());   // command.params 우선
    return m;
}
```

C04가 읽는 `command.params` 키 (링크는 무시한다)

| 키 | 뜻 | 기본 | 비고 |
|---|---|---|---|
| `ackTimeoutMs` | ACK·NAK 대기 | 2000 (`CMD_ACK_TIMEOUT_MS`) | 0보다 큰 수 또는 숫자 문자열만, 아니면 기본 |
| `doneTimeoutMs` | DONE 대기 | 10000 (`CMD_DONE_TIMEOUT_MS`) | 같음 |
| `readbackTolerance` | 재읽기 허용오차 | 목표값의 0.1% (최소 0.001) | 수(Number)만. 명령의 `precondition.tolerance`가 있으면 그것이 먼저다 |

재읽기 대기 시간은 `command.params`가 아니라 C04 환경변수 `CMD_READBACK_TIMEOUT_MS`(기본 2000)다.

### 3.6 `LinkHealth`

`record LinkHealth(boolean connected, String reason, long errorCount, String linkVersion)`. `linkVersion`은 `cmdlink.yaml`의 `version`과 맞춘다 (SHOULD). C04 3.0.0의 `/internal/stats`는 `DeviceLink` 자체 상태(연결 여부, 마지막 오류)를 내므로 `health()`는 진단 보조다.

### 3.7 C04 핸드셰이크 (`cmdlink-host` `LinkHandshake`)

링크가 받게 될 호출 순서다. TCK도 같은 코드를 쓴다.

| 단계 | 호출 | 시간 |
|---|---|---|
| 1 앞 요청 정리 | `write(CMD_REQ, false)` → `CMD_ACK`·`CMD_NAK`·`CMD_DONE`이 모두 내려갈 때까지 `read` | 최대 `ackTimeoutMs` (넘어도 진행) |
| 2 값 쓰기 | `write(CMD_SEQ)` → `write(CMD_CODE)` → `write(CMD_VALUE)` | — |
| 3 요청 | `write(CMD_REQ, true)` | — |
| 4 ACK 대기 | `read(CMD_NAK)` 참 → `read(CMD_REASON)` → NAK. `read(CMD_ACK)` 참 → 5 | `ackTimeoutMs` 넘으면 TIMEOUT |
| 5 DONE 대기 | `read(CMD_DONE)` 참 → `read(CMD_RESULT)` → DONE. 그 사이 `CMD_NAK` 참이면 NAK | `doneTimeoutMs` 넘으면 TIMEOUT |
| 6 원복 | 결과와 상관없이 `write(CMD_REQ, false)` | — |
| 7 재읽기 (DONE일 때만) | `CMD_RESULT`가 목표 ± 허용오차 밖이면 즉시 `E_READBACK`. 안이면 `readTag(화이트리스트 태그)`를 허용오차 안에 들 때까지 | `CMD_READBACK_TIMEOUT_MS` |

폴링 간격은 50ms다. 링크는 `read` 한 번을 한 번의 프로토콜 읽기로 끝낸다 (캐시하지 않는다, SHOULD).

---

## 4. `cmdlink.yaml`과 `connector.schema.json`

### 4.1 팩 모듈 구성

```
cmdlinks/{name}/
  build.gradle.kts                            extra["cmdlinkHarness"] + apply(from = rootProject.file("cmdlink-sdk/cmdlink-pack.gradle.kts"))
  src/cmdlink/cmdlink.yaml                    팩 선언 (필수)
  src/cmdlink/schema/connector.schema.json    설정 스키마 (필수, D-4)
  src/tck/command.yaml                        cmdlink-tck 예시 장치 (필수)
  src/main/java/…                             링크 코드
  src/main/resources/META-INF/services/com.myiot.edge.cmdlink.CommandLinkFactory
```

포장 결과 (`cmdlink.tar.gz`, 풀린 `build/cmdlink/pack/`): `cmdlink.yaml`, `lib/*.jar`, `schema/connector.schema.json`, `sbom.cdx.json`.

| 규칙 | 수준 |
|---|---|
| 링크 코드 패키지를 `com.myiot.edge.cmdlink` 바로 아래에 두지 않는다. 그 패키지 클래스는 C04 쪽(SPI)에서만 가져온다. 공식 링크는 `com.myiot.edge.link.{name}` | MUST |
| 의존 jar는 모두 `lib/`에 넣는다 (Gradle `runtimeClasspath`가 자동으로 들어간다). 링크 클래스 로더의 부모는 SPI + JDK뿐이라 C04의 Jackson·계약 라이브러리 등은 보이지 않는다 | MUST |
| `iiot-cmdlink-spi-*.jar`를 `lib/`에 넣지 않는다 | MUST |
| 네이티브 라이브러리 금지 (`native: false`) | MUST |

### 4.2 `cmdlink.yaml` (`CommandLinkManifest`, 스키마 `shared/spec00-contract/schemas/cmdlink-manifest.schema.json`)

```yaml
apiVersion: iiot/v2
kind: EdgeCommandLink
name: modbus
version: 2.0.0
spiVersion: "1"
minCmdVer: 3.0.0
maker: 플랫폼 개발·운영 조직
egress: [ { proto: tcp, port: 502 } ]
native: false
review: { id: LNK-2027-0002, reviewers: 2 }
```

| 키 | 규칙 | 검사 |
|---|---|---|
| `apiVersion` | `iiot/v2` | 필수 |
| `kind` | `EdgeCommandLink` (수집 드라이버 팩과의 경계) | 필수 |
| `name` | `^[a-z][a-z0-9]{1,15}$`, 팩토리 `name()`과 같음 | 필수 |
| `version` | semver | 필수 |
| `spiVersion` | `"1"` (따옴표) | 필수 |
| `minCmdVer` | C04 최소 버전. 번들 `cmd.version`(현재 3.0.0)보다 크면 거부 | 선택 |
| `maker` | 제작 조직 | 선택 |
| `egress` | 링크가 나가는 목적지 `{proto: tcp\|udp, port: 1–65535}` | 선택 |
| `native` | `false`만 | 선택 |
| `review` | `{id, reviewers}`, **`reviewers ≥ 2`** | 필수 |

같은 규칙을 쓰는 검사기: Java `CommandLinkManifestValidator` (C04 적재, cmdlink-tck L1, 콘솔 D11), Go `internal/cmdlinkpack` (C15, `bundlectl`), `pack.sh`의 간이 검사.

### 4.3 `connector.schema.json`

형식은 [커넥터 스키마 프로파일 v1](../../shared/spec00-contract/schemas/connector-schema-profile-v1.md)의 부분집합만 쓴다. 키워드 표와 작성 요령은 [수집 드라이버편](driver-developer-guide.md)을 따른다. 명령 링크만 다른 점은 **검사 대상 객체**다.

```json
{ "endpoint": "장치 endpoint", "base": "command.base", "params": { "command.params" }, "deviceParams": { "장치 params" } }
```

- 값이 없는 키는 넣지 않는다 (예: `command.params`가 없으면 `params` 키 자체가 없다).
- 오류 경로는 `devices[{deviceId}].command.…`로 나온다.

| 규칙 | 수준 |
|---|---|
| 최상위에 `endpoint`·`base`·`params`·`deviceParams`를 선언한다. 최상위 `additionalProperties: false`면 넷 다 `properties`에 있어야 한다 | MUST |
| `deviceParams`는 `additionalProperties: false`로 막지 않는다 (수집 드라이버가 정한 키가 들어 있다) | MUST |
| `params`에 C04 예약 키 `ackTimeoutMs`·`doneTimeoutMs`·`readbackTolerance`를 허용한다 (`params`가 `additionalProperties: false`일 때 특히) | MUST |
| `base` 형식을 `pattern`으로 좁힌다 | SHOULD |
| 접속 값이 `endpoint`·`params`·`deviceParams` 중 어디서 와도 되면 `anyOf`로 적는다 (modbus 예) | MAY |

C04 예약 키 선언 (공식 팩 세 개가 같은 줄을 쓴다):

```json
"ackTimeoutMs": { "type": "integer", "minimum": 100, "maximum": 60000, "description": "C04 ACK·NAK 대기 (기본 2000)" },
"doneTimeoutMs": { "type": "integer", "minimum": 100, "maximum": 600000, "description": "C04 DONE 대기 (기본 10000)" },
"readbackTolerance": { "type": "number", "minimum": 0, "description": "C04 재읽기 허용오차 (기본 목표값의 0.1%)" }
```

스키마 검사 지점: 콘솔 게시(`EdgeConfigValidator.check`), C15 동기화(Go `internal/connschema`), cmdlink-tck L3, `bundlectl push-cmdlink`. 스키마가 없거나 프로파일 밖이면 모두 거부한다 (D-4).

### 4.4 `src/tck/command.yaml`

계약 2.0 `devices[]` 원소 하나다. 화이트리스트 첫 항목을 TCK가 쓴다.

```yaml
deviceId: PLC-04
connector: modbus
endpoint: tcp://127.0.0.1:1          # 닿지 않는 주소: L6이 "LinkException으로 끝남"을 본다
params: { unitId: 1 }                # 접속 값은 장치 params에 한 번만
tags:
  - { tag: weld/current_sp, type: Float, engUnit: A, addr: "104" }
command:
  link: modbus                       # cmdlink.yaml name과 같아야 한다
  base: "2000"
  whitelist: [ { commandCode: 1201, tag: weld/current_sp, min: 80.0, max: 320.0 } ]
```

| 규칙 | 수준 |
|---|---|
| `command.link` = 팩 이름, `command.whitelist` 1개 이상, 각 항목에 `min`·`max` | MUST (TCK L3·L7) |
| `{endpoint, base, params, deviceParams}`가 팩 스키마를 통과 | MUST (TCK L3) |

---

## 5. 빠른 시작

호스트에 Gradle이 없다. 빌드는 규약대로 컨테이너에서, `/tmp/iiot-docker.lock`을 잡고 한다. 명령은 저장소 루트에서 친다. 아래에서 `E=l2-edge/containers/spec03-edge-runtime`이다.

### 5.1 `demo` 복사

```bash
E=l2-edge/containers/spec03-edge-runtime
cp -r $E/cmdlinks/demo $E/cmdlinks/mylink
rm -rf $E/cmdlinks/mylink/build
```

| 고칠 곳 | 내용 |
|---|---|
| `$E/settings.gradle.kts` | `include(…)`에 `"cmdlinks:mylink"` 추가 |
| `cmdlinks/mylink/build.gradle.kts` | `archivesName` → `iiot-cmdlink-mylink`. 프로토콜 라이브러리를 `implementation`으로. `extra["cmdlinkHarness"]` (6.3) |
| `src/main/java/com/myiot/edge/link/demo/` | 패키지를 `com.myiot.edge.link.mylink`로 옮기고 클래스 이름 변경. 팩토리 `NAME = "mylink"`, `VERSION` |
| `src/main/resources/META-INF/services/com.myiot.edge.cmdlink.CommandLinkFactory` | 새 팩토리 클래스 이름 |
| `src/cmdlink/cmdlink.yaml` | `name: mylink`, `version`, `maker`, `egress`, `review.id` (`reviewers: 2` 유지) |
| `src/cmdlink/schema/connector.schema.json` | `$id`, `endpoint`·`base`·`params` 규칙 (4.3) |
| `src/tck/command.yaml` | `command.link: mylink`, 예시 장치 |
| 링크 클래스 | `write`·`read`·`readTag`·`connect`·`close`의 몸통을 프로토콜 I/O로. demo의 `DemoArea`(가짜 PLC)는 지운다 |

### 5.2 빌드 + 단위 시험 + cmdlink-tck

```bash
flock /tmp/iiot-docker.lock docker build --progress=plain \
  -f l2-edge/containers/spec03-edge-runtime/docker/edge-java.Dockerfile --target test \
  --build-arg MODULE=cmdlinks:mylink .
```

- `test` 작업이 `cmdlinkTck`에 묶여 있어 TCK까지 돈다. 끝에 `build/cmdlink/tck-report.txt` 내용이 출력된다. 마지막 줄이 `TCK RESULT: PASS`여야 한다.
- `--progress=plain`이 없으면 RUN 출력이 접혀 보이지 않는다.

### 5.3 포장

Dockerfile의 `cmdlink-packs` 단계는 공식 팩(`opcua`·`modbus`·`demo`)만 꺼낸다. 새 링크는 같은 Gradle 이미지로 작업을 직접 돌린다 (아래 명령은 저장소 스크립트에 있는 것이 아니라 같은 이미지·같은 작업 이름으로 만든 예다).

```bash
flock /tmp/iiot-docker.lock docker run --rm -u "$(id -u):$(id -g)" -e GRADLE_USER_HOME=/tmp/gradle \
  -v "$PWD":/src -w /src/l2-edge/containers/spec03-edge-runtime gradle:8.10.2-jdk21 \
  gradle --no-daemon :cmdlinks:mylink:cmdlinkPack :cmdlinks:mylink:cmdlinkTck
```

| 결과 | 경로 (`$E/cmdlinks/mylink/`) |
|---|---|
| 팩 | `build/cmdlink/cmdlink.tar.gz` |
| 풀린 팩 (개발 마운트용) | `build/cmdlink/pack/` |
| TCK 결과 | `build/cmdlink/tck-report.txt` |

Gradle을 쓰지 않는 조직은 `pack.sh`로 같은 형식을 만든다:

```bash
l2-edge/containers/spec03-edge-runtime/cmdlink-sdk/pack.sh --manifest cmdlink.yaml --lib <jar 디렉터리> \
  --schema connector.schema.json [--sbom sbom.cdx.json] [--out cmdlink.tar.gz]
```

`pack.sh`는 `apiVersion`·`kind`·`spiVersion`·`reviewers ≥ 2`·이름·`native`·SPI jar 없음만 본다. 스키마 프로파일 검사와 핸드셰이크 시험은 cmdlink-tck로 따로 돌린다:

```bash
java -cp <cmdlink-tck 클래스패스> com.myiot.edge.linktck.CmdlinkTck --link-dir <풀린 팩> \
  --command command.yaml [--harness none|params|modbus|opcua] [--report out.txt] [--cmd-ver 3.0.0]
```

종료 코드: 0 통과, 1 FAIL 있음, 2 인자 오류.

### 5.4 엣지에 `--dev` 설치 (서명 없음, 개발 빌드 전용)

엣지 쌍(`integration/edges.sh`)에서 C15 `iiot-agent`로 설치한다.

```bash
# 1) 엣지 쌍 (설비 호스트 안에 스펙 01 시뮬레이터). 엣지 설정은 commandLinks와 장치 command.link를 넣은 본
integration/edges.sh up WELD-EDGE-013 --cmd-enabled --config my-edge-config.yaml
# 2) 팩을 엣지 PC 컨테이너로 복사 (이름: iiot-edge-host-{slug}, edges.sh ls로 확인)
docker cp $E/cmdlinks/mylink/build/cmdlink/cmdlink.tar.gz iiot-edge-host-<slug>:/tmp/cmdlink.tar.gz
# 3) 설치 → 동기화 1회
integration/edges.sh exec WELD-EDGE-013 -- iiot-agent cmdlink install --file /tmp/cmdlink.tar.gz --dev
integration/edges.sh exec WELD-EDGE-013 -- iiot-agent cmdlink ls
```

엣지 설정에 들어가야 할 것 (`l2-edge/host/spec02-deploy-agent/testkit/configs/edge-config-cmdlink.yaml` 참조):

```yaml
profiles: [core, cmd]
commandLinks:
  - name: mylink
devices:
  - deviceId: PLC-03
    # … endpoint, params, tags …
    command:
      link: mylink
      base: '…'
      whitelist: [ { commandCode: 1201, tag: weld/current_sp, min: 80.0, max: 320.0 } ]
```

| 조건 | 내용 |
|---|---|
| 빌드 | `iiot-agent` 개발 빌드(`-tags prod` 아님). 운영 빌드는 `--dev`를 거부한다 |
| 모드 | 엣지가 `--dev`(`IIOT_DEV=1`)로 돌 때만 로컬 설치본이 레지스트리보다 우선한다 |
| 이름 | 엣지 설정 `commandLinks`에 그 이름이 있어야 쓰인다. `cmd` 프로파일이 꺼져 있으면 받지 않는다 |
| 검사 | 서명만 건너뛴다. `cmdlink.yaml` 검사(`reviewers ≥ 2` 포함)와 스키마 필수는 그대로다 |
| 되돌리기 | `iiot-agent cmdlink rollback mylink` (직전 버전 없으면 종료 22) |

> 콘솔 게시 검사는 미러에 있는 팩의 스키마로 장치를 검사한다 (S4-26). 미러에 없는 링크를 쓰는 설정은 콘솔에서 게시되지 않는다. 이 경우 개발 환경에서는 `bundlectl push-config --no-validate`로 엣지 설정을 올린다. 이 경로(`--dev` 설치 → 시뮬레이터 명령 왕복)는 코드로 확인했고 끝까지 돌려 보지는 않았다.

### 5.5 시뮬레이터로 핸드셰이크 확인

엣지 런타임 개발 모드(`$E/dev`)가 가장 짧다. 시뮬레이터 구성은 `dev/.env.sim.example`(`DEV_CMD_LINKS=opcua`, 커넥터 `dev/render`)이다.

```bash
cd l2-edge/containers/spec03-edge-runtime
bundle/ci/build-bundle.sh build                       # 이미지·공식 팩 (out/drivers, out/cmdlinks)
DEV_ENV_FILE=dev/.env.sim.example dev/up.sh up -d
SMOKE_TARGET=sim flock /tmp/iiot-docker.lock dev/smoke.sh   # 6·7단계가 명령 수락·NAK·무응답·재읽기 불일치
```

- `dev/compose.dev.yaml`은 `opcua`·`modbus`·`demo` 세 이름만 cmd에 붙인다. 새 이름은 개인 덧씌움 파일을 하나 더 붙여 쓴다 (저장소 파일은 고치지 않는다):

```yaml
# my-cmdlink.override.yaml  (경로는 bundle/ 기준)
services:
  cmd:
    volumes:
      - ../cmdlinks/mylink/build/cmdlink/pack:/opt/iiot/cmdlinks/mylink:ro
```

```bash
DEV_CMD_LINKS=mylink DEV_RENDER_DIR=../dev/render-mylink \
docker compose --env-file dev/.env.sim.example -f bundle/compose.yaml -f dev/compose.dev.yaml -f my-cmdlink.override.yaml up -d
```

  `dev/render-mylink/connectors/PLC-03.yaml`은 `dev/render/connectors/PLC-03.yaml`을 복사해 `command.link: mylink`와 그 링크의 `base`로 바꾼 것이다.

- 명령 보내기: 사이트 스텁 `POST http://localhost:8185/cmd` (본문 예는 `dev/smoke.sh` 6단계).
- 장애 주입: 시뮬레이터 `/api/faults`에 `cmdReject`·`cmdTimeout`·`readbackDrift` (`dev/smoke.sh`의 `plc_fault`).
- 결과: 스텁 `GET /acks`, C04 `GET http://localhost:8183/internal/stats`의 `links`.

시뮬레이터에 새 프로토콜이 없으면 먼저 시뮬레이터에 프로토콜 서버를 넣는다 (`l1-equipment/spec01-equipment-simulator/README.md` §11). 프로토콜 서버는 명령 영역 어댑터(`CommandAreaAccess`)로 필드를 읽고 쓰기만 하고, ACK·NAK·DONE·인터록·같은 `CMD_SEQ` 처리·`HB_PLC`는 시뮬레이터 공통 `command/CommandProcessor`가 한다. 그래서 어느 프로토콜로 붙어도 판정이 같다.

---

## 6. `cmdlink-tck`와 핸드셰이크 5종

### 6.1 검사 항목 (`CmdlinkTck`)

풀린 팩을 C04와 같은 로더(`cmdlink-host` `CommandLinkLoader`)로 올려 본다. FAIL이 하나라도 있으면 종료 1, 보고서 끝줄 `TCK RESULT: FAIL`.

| ID | 검사 | FAIL / WARN |
|---|---|---|
| L1 | `cmdlink.yaml` (`CommandLinkManifestValidator`, `minCmdVer`는 `--cmd-ver` 기준, 기본 3.0.0) | 위반은 FAIL |
| L2 | `lib/*.jar` 있음, SPI 클래스 미포함, 서비스 등록 jar 있음, `sbom.cdx.json` | SBOM 없음은 WARN |
| L3 | 스키마 있음·프로파일 v1 안, `command.yaml`의 `{endpoint, base, params, deviceParams}`가 스키마 통과, `command.link` = 팩 이름, 화이트리스트 1개 이상 | FAIL |
| L4 | 금지 API 바이트코드 검사: 프로세스 실행, 네이티브 로드, 서버 소켓, `System.exit`·`Runtime.exit/halt`, `setAccessible`·`trySetAccessible`, `Unsafe` | 링크 자신의 jar는 FAIL, 의존 jar는 WARN |
| L5 | 이름이 같은 팩토리 1개, `spiVersion "1"`, 격리(C04 라이브러리가 안 보임) | FAIL |
| L6 | `create()`가 null 아님, `health()` null 아님, `connect()`가 성공하거나 `LinkException`으로 30초 안에 끝남, `write(CMD_ACK, true)`가 `LinkException` | FAIL |
| L7 | 핸드셰이크 5종 (6.2) | 하네스 `none`이면 WARN, 시나리오 실패는 FAIL |
| L8 | `close()` 두 번 예외 없음 | FAIL |

금지 API의 이유와 컨테이너 제약(읽기 전용 루트, 비-root, 포트 미게시)은 [수집 드라이버편](driver-developer-guide.md)과 같다.

### 6.2 핸드셰이크 5종 (`HandshakeScenarios`)

C04와 같은 코드(`LinkHandshake`, `Readback`)로 링크를 돌려 C04가 낼 판정을 본다. 시험 시간은 `ackTimeoutMs` 1500, `doneTimeoutMs` 4000, 폴링 25ms, 재읽기 1000ms다. 시나리오마다 새 링크 → `connect()` → `write(HB_EDGE)` → 명령 → `close()`. 값은 화이트리스트 `min`–`max`의 50%·60%·70% 지점이다.

| 시나리오 | PLC 쪽 장애 | 기대 판정 | 추가 확인 |
|---|---|---|---|
| S1 수락 | 없음 | `VERIFIED` | `CMD_REQ=0` 뒤 1초 안에 ACK·NAK·DONE이 내려감 |
| S2 거부 (NAK) | 사유 3으로 NAK | `REJECTED` `E_PLC_REJECT`, `plcReason` = 3 | NAK 앞뒤로 태그 값이 그대로, ACK·NAK·DONE 내려감 |
| S3 무응답 | ACK·NAK 안 냄 | `REJECTED` `E_PLC_TIMEOUT` | 걸린 시간이 `ackTimeoutMs` 이상 `ackTimeoutMs + 2초` 이하 |
| S4 재읽기 불일치 | 적용값 = 목표 + 3.0 | `REJECTED` `E_READBACK` | — |
| S5 SEQ 재전송 | 없음 | 첫 명령 `VERIFIED`, 같은 `CMD_SEQ`로 다른 값을 다시 보내면 `REJECTED` `E_READBACK` | PLC가 같은 `CMD_SEQ`를 다시 실행하지 않아 태그가 첫 값 그대로 |

S5는 "최대 1회 실행"을 PLC 인터록과 링크가 함께 지키는지 본다. 링크가 `CMD_SEQ`를 빼먹거나 순서를 바꿔 쓰면 여기서 떨어진다.

### 6.3 하네스 고르기 (`extra["cmdlinkHarness"]`, 기본 `none`)

| 하네스 | 가짜 PLC | 링크가 따라야 할 설정 | 쓰는 팩 |
|---|---|---|---|
| `params` | 링크가 스스로 흉내 낸다. TCK가 `command.params`에 `fault`(`none`·`reject`·`silent`·`drift`), `nakReason`, `drift`를 넣는다 | 그 키를 해석하는 메모리 PLC | `demo` |
| `modbus` | TCK 안 Modbus TCP 서버(j2mod, 127.0.0.1 임의 포트) + `FakePlc` | `base` = HR 번호(정수 문자열), 태그 `addr` = HR 번호, Float는 2워드 상위 먼저, `unitId`는 `command.params` 또는 `deviceParams` | `modbus` |
| `opcua` | TCK 안 OPC UA 서버(Milo, 보안 None, 익명) + `FakePlc` | `base` = 문자열 NodeId, 필드 노드 `base."이름"`, 태그 `addr` = NodeId. `base`의 `ns`는 서버가 예약하지 않은 번호(보통 2 이상) | `opcua` |
| `none` | 없음 (L7 WARN) | — | 새 프로토콜 |

`modbus`·`opcua` 하네스는 엔드포인트를 가짜 PLC 주소로 바꿔 링크를 만든다. 링크는 `endpoint()`로 접속해야 한다.

### 6.4 새 프로토콜의 가짜 PLC 하네스가 갖출 것

하네스가 없는 프로토콜은 `none`으로 TCK를 통과한 뒤, **검수 전에 시뮬레이터로 5종을 돌린다** (B16-4 검수 조건). 하네스를 새로 만들 때(`Harness.FakePlcHarness`를 상속, `start(dev)`가 엔드포인트를 돌려줌) 프로토콜 서버는 `FakePlc`의 영역을 노출만 하고, 다음 동작은 `FakePlc`가 한다:

| 항목 | 동작 |
|---|---|
| 명령 영역 | 13워드, 2.1의 이름·타입·방향. R 필드는 PLC만 바꾼다 |
| 요청 | `CMD_REQ` 0→1 뒤 `ackDelay`(150ms)에 ACK 또는 NAK, `doneDelay`(600ms)에 대상 태그 적용·`CMD_RESULT`·`CMD_DONE` |
| 인터록 | HB_EDGE 5초 정지 → NAK 9, 화이트리스트 코드 아님 → NAK 5, 범위 밖 → NAK 4 |
| 원복 | `CMD_REQ=0` → ACK·NAK·DONE을 0으로 |
| 같은 `CMD_SEQ` | 다시 실행하지 않음 (ACK·DONE은 내되 값은 그대로) |
| 장애 | `forceNak`(사유), `silent`(무응답), `drift`(적용값 어긋남) |
| 태그 | `readTag`가 읽을 장치 태그 현재값 (`command.yaml` 태그의 `addr`에 노출) |
| 수명 | 시나리오 사이에 장애를 끄고(`healthy()`), 끝나면 서버를 닫는다 |

하네스는 TCK(`cmdlink-sdk/cmdlink-tck`) 코드이므로 플랫폼 조직이 넣는다. 벤더는 시뮬레이터 결과를 검수 기록에 붙인다.

---

## 7. 검수·서명

### 7.1 검수 조건 (아키텍처 §6.5.2 MUST)

| 조건 | 내용 | 기계 검사 |
|---|---|---|
| 소스 제출 | jar만으로는 받지 않는다. 검수자가 빌드해 같은 결과가 나와야 한다 | 아니오 (사람) |
| 2인 코드 리뷰 | 서로 다른 검수자 2명. 기록 번호를 `review.id`에, 인원을 `review.reviewers`(≥ 2)에 | `reviewers ≥ 2`만: cmdlink-tck L1, `pack.sh`, `bundlectl push-cmdlink`, C15, C04 적재, 콘솔 D11 |
| 시뮬레이터 핸드셰이크 5종 | 수락·거부·무응답·재읽기 불일치·SEQ 재전송 | cmdlink-tck L7 (하네스가 있을 때) |
| cmdlink-tck 통과 | `TCK RESULT: PASS`, 경고는 검수 기록에서 설명 | 번들 CI가 공식 팩의 PASS를 확인 |

검수자 확인 목록

| 항목 | 확인 |
|---|---|
| 쓰기 대상 | 쓰기 필드 5개의 주소만 쓰는가. 주소 계산이 `base + offset`(또는 이름 규칙) 하나뿐인가 |
| 읽기 대상 | 명령 영역과 `ctx.tags()`의 `addr`만 읽는가 |
| 판정 없음 | 재시도·대기 루프·값 보정·순서 바꿈·스스로 쓰는 스레드가 없는가 |
| 예외 | 실패가 모두 `LinkException`으로 나가는가. 삼키는 예외가 없는가 |
| 자원 | `close()`가 스레드·소켓을 모두 닫는가. 시간 초과가 수 초인가 |
| 목적지 | 접속 대상이 `endpoint`·`params`·`deviceParams`에서만 오는가. `egress` 선언과 맞는가 |
| 의존성 | SBOM의 의존 jar와 L4 WARN 항목 |

### 7.2 서명과 게시

| 항목 | 값 |
|---|---|
| 서명 키 | 드라이버 서명 키 `driver-sign-{연도}` (수집 드라이버와 공용, D-7). 번들 키(cosign)로 서명한 팩은 거부 |
| 서명 주체 | 플랫폼 조직 CI. 벤더·프로젝트 조직은 서명하지 않는다 |
| 저장소 | `iiot/edge-cmdlink/{name}`, 태그 `{version}`(불변)·`{ring}`(이동) |
| 미디어 타입 | artifactType `application/vnd.iiot.edge.cmdlink.v1`, layer `application/vnd.iiot.edge.cmdlink.layer.v1.tar+gzip` |
| 공개키 | 공통 번들 `trust/driver-sign-*.pub` |

```bash
bundlectl push-cmdlink --file cmdlink.tar.gz --registry <host> --key driver-sign.key [--ring ring-5] [--plain-http]
bundlectl verify-cmdlink --ref <registry>/iiot/edge-cmdlink/<name>:<version> --pub driver-sign.pub [--cmd-ver 3.0.0] [--plain-http]
```

- `push-cmdlink`는 `cmdlink.yaml`(`reviewers ≥ 2`), 스키마 필수·프로파일 v1, 팩 안에 `driver.yaml` 없음을 보고 게시한다. 실패하면 종료 1.
- 공식 팩은 `bundle/ci/build-bundle.sh`의 `build`(Dockerfile `--target cmdlink-packs` → `out/cmdlinks/{name}/`, TCK PASS 확인) → `cmdlinks`(같은 두 명령) 단계가 한다. `bundlectl`에 `push-cmdlink`가 없으면 그 단계는 종료 3.

### 7.3 경계 (같은 키로 서명하므로 종류가 경계다)

| 검사 지점 | 거부하는 것 |
|---|---|
| C15 (`iiot-agent`) | 드라이버 키로 검증되지 않은 팩, 번들 키 서명, `iiot/edge-cmdlink/*`에 있는 수집 드라이버 팩(미디어 타입·`driver.yaml`), `iiot/edge-driver/*`에 있는 명령 링크 팩, `kind` 불일치, `reviewers < 2`, `minCmdVer` > 번들 `cmd.version`, 스키마 없음, 거부 목록(`driver-denylist.yaml`) 다이제스트 → 종료 20, 풀지 않음 |
| C15 적용 | `/opt/iiot/cmdlinks/{name}/{hex}/`에 풀고(링크별 최근 2개) `render/compose.cmd.yaml`로 **cmd 서비스에만** 읽기 전용 마운트 (R13). 헬스 게이트 실패 시 바뀐 링크만 직전 다이제스트로 (종료 21) |
| C04 | 시작 때 `cmdlink.yaml`·스키마 존재·팩토리 이름·`spiVersion` 재검사. 실패한 링크는 이유와 함께 남기고 C04는 뜬다. 그 링크 장치의 명령은 `E_PLC_TIMEOUT`, 헬스 DOWN |
| 콘솔 D11 | 명령 링크 탭: 서명(드라이버 키만), `reviewers ≥ 2`, 종류·저장소 불일치는 그 버전을 무효로 표시. `iiot-site cmdlink list\|show` (`l35-dmz/spec04-site-stack/README.md`) |

운영 확인 명령 (엣지): `iiot-agent cmdlink ls [--json]`, `iiot-agent cmdlink show NAME`, `iiot-agent cmdlink rollback NAME`.

---

## 8. 남는 위험과 현장 안전 담당 확인 사항

### 8.1 남는 위험 (아키텍처 §6.5.2, O-21)

검수를 통과한 링크가 명령 영역 밖 주소에 쓰는 것을 **실행 시점에 막을 기술 수단은 없다**. 링크는 C04 프로세스 안에서 PLC와 같은 연결을 쥐고 있다.

| 방어 | 무엇을 막나 | 한계 |
|---|---|---|
| ① 2인 검수 + 소스 제출 | 의도·실수로 다른 주소를 쓰는 코드 | 사람의 검토다 |
| ② PLC 인터록 (G5) | 명령 영역의 잘못된 코드·범위·하트비트 없음 | 명령 영역 밖 쓰기는 PLC 프로그램의 보호에 달렸다 |
| ③ 링크별 목적지 제한 (`egress`) | 엉뚱한 장비로의 접속 | 같은 PLC의 다른 주소는 못 막는다. 현재 C15(`internal/cmdlinkpack`)는 `egress`를 읽고 검사만 하며, cmd 컨테이너 네트워크를 이 값으로 제한하는 코드는 없다 (작업 중) |
| ④ 줄인 인터페이스 (필드 I/O만) | 링크가 판정·재시도를 하는 일 | 링크 안의 프로토콜 라이브러리는 아무 주소나 쓸 수 있다 |
| 금지 API 검사·컨테이너 제약 | 프로세스 실행, 서버 소켓, 종료 등 | 문자열 리플렉션 우회는 못 찾는다 |

수용 여부와 L3 명령의 링크 제한은 **현장 안전 담당**이 정한다 (O-21, 미결).

### 8.2 위험 등급 (아키텍처 §10.1)

| 등급 | 승인 | 링크 |
|---|---|---|
| L1 | 자동 | 검수 통과 링크 |
| L2 | 1인 승인 + 사전조건 | 검수 통과 링크 |
| L3 | 2인 승인 | **플랫폼 조직이 만든 공식 링크로만** (SHOULD) |
| E-stop·안전 PLC 기능 | 원격 금지 | 명령 링크로 만들지 않는다 (MUST) |

### 8.3 현장 안전 담당 확인 목록

| # | 확인 | 근거 |
|---|---|---|
| 1 | PLC 프로그램이 명령 영역(+0–+12) 밖 쓰기를 엣지 계정·연결에 대해 막는가 (PLC 쓰기 보호, 읽기 전용 영역, 전용 연결) | O-21, G5 |
| 2 | 명령 코드·값 범위·설비 상태 인터록이 PLC에 있는가 (엣지 화이트리스트만 믿지 않는다) | §10.1 |
| 3 | HB_EDGE가 5초 넘게 멈추면 PLC가 거부(NAK 9)하는가 | 스펙 01 §4.3 |
| 4 | 같은 `CMD_SEQ`를 다시 실행하지 않는가 | 핸드셰이크 S5 |
| 5 | `CMD_REQ=0`에 ACK·NAK·DONE을 내리는가 | 3.7 |
| 6 | 이 링크로 보낼 명령의 위험 등급. L3면 공식 링크인가 | 8.2 |
| 7 | 링크 `egress`가 이 설비의 주소·포트와 맞는가 | `cmdlink.yaml` |
| 8 | 검수 기록(`review.id`)에 2인 이름, 소스 해시, 시뮬레이터 5종 결과가 있는가 | 7.1 |
| 9 | 사전조건 현재값이 오래됐거나 품질 BAD일 때 링크로 직접 읽어 판정하는 동작(1.4) | 결정됨 (B16 D-9): 허용. 현장에서는 그 `readTag` 주소가 명령 대상 설비의 실제 값인지 확인한다 |
| 10 | 로컬 명령 스위치(`/etc/iiot/local/cmd-switch`)를 현장에서 끌 수 있고, 끄면 `E_LOCAL_DISABLED`가 나는가 | §10.1 |

---

## 9. 문제 해결

| 증상 | 원인 | 조치 |
|---|---|---|
| TCK L1 `review.reviewers must be >= 2 for a command link` | `reviewers: 1` | 2인 검수 후 `reviewers: 2` (개발 중에도 필요) |
| TCK L1 `minCmdVer 3.1.0 > cmd 3.0.0` | C04보다 높은 최소 버전 | `minCmdVer: 3.0.0` 또는 생략 |
| TCK L2 `contains command link SPI classes` | SPI를 `implementation`으로 넣음 | `compileOnly("com.myiot:iiot-cmdlink-spi:1.0.0")` |
| TCK L3 `does not match …` / `additionalProperties` 오류 | `command.yaml`이 스키마와 어긋남. 흔히 `deviceParams`·C04 예약 키를 스키마에 안 넣음 | 4.3 규칙대로 스키마 수정 |
| TCK L3 스키마 거부 (`$ref`, `format` 등) | 프로파일 v1 밖 키워드 | 프로파일 표의 키워드만 |
| TCK L4 `forbidden API in …` | 링크 jar에 금지 API | 코드에서 뺀다 (의존 jar는 WARN, 검수에서 설명) |
| TCK L5 `no CommandLinkFactory named` | 서비스 파일 클래스 이름 오타, 팩토리 `name()` ≠ `cmdlink.yaml` `name` | 둘을 맞춘다 |
| TCK L5 `NoClassDefFoundError` | C04 쪽 라이브러리(Jackson, 계약)를 썼음 | 의존성을 `implementation`으로 넣어 `lib/`에 포함 |
| TCK L6 `connect() did not return within 30s` | 접속 시간 초과가 없음 | 접속·요청 시간 초과를 수 초로 |
| TCK L6 `write(CMD_ACK) must throw LinkException` | 읽기 필드 쓰기를 막지 않음 | `if (f.dir() != CommandField.Dir.WRITE) throw new LinkException("config", …)` |
| TCK L7 S3 `ACK wait should be ~1500 ms` | 링크 안에서 대기·재시도 | 대기 루프 제거. 판정은 C04 |
| TCK L7 S5 `PLC re-executed the same CMD_SEQ` | 가짜 PLC 문제 또는 링크가 `CMD_SEQ`를 다른 주소에 씀 | 주소 계산 확인 |
| TCK L7 opcua `command.base namespace … is reserved` | `base`의 `ns`가 서버 예약 번호 | `ns=2` 이상 |
| TCK L7 WARN `skipped (--harness none)` | 하네스 없음 | 시뮬레이터로 5종을 돌려 검수 기록에 붙인다 |
| `push-cmdlink` 종료 1 | `cmdlink.yaml`·스키마 검사 실패, 팩에 `driver.yaml` | 메시지대로 고친다 |
| `iiot-agent cmdlink install` → `개발 빌드의 --dev 에서만` | 운영 빌드이거나 `--dev` 없음 | 개발 빌드에서 `--dev` |
| 설치했는데 C04가 안 씀 | 엣지 설정 `commandLinks`에 이름 없음, `cmd` 프로파일 꺼짐, 장치 `command.link` 다름 | 엣지 설정 확인 |
| C04 로그 `command link X not loaded`, 헬스 DOWN | `CMD_LINKS`의 팩 적재 실패 (매니페스트·스키마·팩토리) | `/internal/stats` `links[].error` 확인. C15는 그 링크만 직전 다이제스트로 되돌린다 |
| 모든 명령 `E_PLC_TIMEOUT` | 링크 미연결 | `/internal/stats` 장치 `connected`·`reason`(`{reason}: {message}`) |
| `E_PLC_REJECT`, `plcReason` 9 | HB_EDGE가 PLC에 안 닿음 (주소 틀림, 하트비트 쓰기 실패) | `HB_EDGE` 주소·쓰기 확인 |
| `E_PLC_REJECT`, `plcReason` 4·5·3 | PLC 인터록 (범위·코드·상태) | 정상 거부. 링크 문제 아님 |
| `E_READBACK` (`CMD_RESULT` 불일치) | `CMD_RESULT` REAL 워드 순서 틀림 | 상위 워드 먼저 |
| `E_READBACK` (태그 불일치) | 태그 `addr`·`words`·타입 해석 틀림, 허용오차 너무 작음 | `readTag` 확인, `readbackTolerance` |
| `E_PRECONDITION` `cannot read …` | 최근 수집값이 없거나 오래돼 링크로 읽었는데 `readTag` 실패 | `readTag`와 수집 상태 확인 (1.4) |
| 다른 장치 HB_EDGE가 가끔 늦음 | 한 링크의 `connect()`·I/O가 오래 걸림 | 시간 초과를 줄인다 (3.3) |
| 개발 compose에서 새 링크가 안 붙음 | `compose.dev.yaml`은 `opcua`·`modbus`·`demo`만 마운트 | 5.5의 덧씌움 파일 |
