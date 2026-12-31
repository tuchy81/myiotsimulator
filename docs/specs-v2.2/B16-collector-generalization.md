# B16 수집기 일반화와 명령 링크 분리 — 해야 할 항목과 추가 개발 사양

> **이력 문서 (현재 기준 아님).** B16 사양과 구현 결과 (계약 1.1 → 2.0 전환 때의 기준). 결정 D-1–D-9와 §8 구현 결과는 기록으로 남기고, 현재 동작은 현재 문서를 본다. 전환 절차는 [계약 1.x → 2.0 전환 절차서](../guides/migration-1x-to-2.0.md). 현재 기준은 [아키텍처 v2.5](../specs-v2.3/iiot-platform-architecture.md)와 [구현 사양서 v2.4](../specs-v2.3/iiot-implementation-spec.md)(계약 2.0)이다.

| 항목 | 내용 |
|---|---|
| 문서 상태 | 결정 반영본 (구현 착수용) |
| 작성일 | 2026-12-31 |
| 기준 코드 | `main` `e9c9767` (v2.2 1.5차 + B09 병합본) |
| 기준 문서 | 아키텍처 v2.2 §6.5–§6.5.2, §10.1, 구현 사양서 v2.2 B05, `INTERFACES-v2.2.md` §1 |
| 계약 변경 | `1.1` → **`2.0`** (호환 깨짐: 옛 필드 제거, 쓰기 대행 토픽 제거) |
| SPI 변경 | 수집 SPI `"1"` → **`"2"`** (읽기 전용), 명령 링크 SPI `"1"` 신설 |
| 뒤집는 결정 | 아키텍처 §6.5.2 "jar 드라이버의 PLC 쓰기 대행" (2026-12-31 결정 ③) → 수집 드라이버는 쓰지 않는다. 쓰기는 C04의 명령 링크만 한다 |

---

## 0. 결정 기록

| # | 결정 | 내용 |
|---|---|---|
| D-1 | 옛 필드 즉시 제거 | 태그 `nodeId`·`address`·`words`·`field`, 장치 `security`·`host`·`port`·`unitId`·`brokerUrl`·`topicFilter`·`devEui`·`expectedIntervalSec`를 계약에서 지운다. 계약은 **2.0** |
| D-1a | N-1 지원 예외 | 아키텍처 §13 "계약 N, N-1 동시 지원"을 이번 전환에 한해 적용하지 않는다. 1.x 엣지·설정은 2.0 스택과 섞어 쓰지 않고 일괄 전환한다 (개발 환경만 있는 지금 시점이라 가능). 기존 설정은 변환 도구로 바꾼다 |
| D-2 | 수집기와 명령 쓰기 분리 | 수집 드라이버는 읽기 전용. PLC 쓰기는 C04가 올리는 **명령 링크** 플러그인(별도 SPI·별도 팩·별도 검수)이 한다. 쓰기 대행 토픽(`cmd/write`·`cmd/result`·`cmd/alive`)과 `allowWrite`는 없앤다 |
| D-3 | 로컬 버스 무재시작 | 드라이버 ACL·계정이 바뀌면 재시작 대신 SIGHUP으로 다시 읽게 한다. S3-19 "다른 컨테이너 재시작 0"을 지킨다 |
| D-4 | 스키마 필수 | 모든 팩(공식·외부, 수집 드라이버·명령 링크)은 `schema/connector.schema.json`을 반드시 낸다. 없으면 콘솔 게시·C15 적용 거부 |
| D-5 | 스키마 범위 | JSON Schema의 정해진 부분집합("커넥터 스키마 프로파일 v1")만. Java·Go가 직접 구현, 공용 시험 벡터 |
| D-6 | 명령 링크 실행 위치 | C04 프로세스 안 (전용 클래스 로더). 판정·HB_EDGE·직렬 실행이 한 곳에 있고 로컬 버스 쓰기 토픽이 필요 없다 |
| D-7 | 명령 링크 서명 키 | 수집 드라이버와 같은 **드라이버 서명 키** `driver-sign-{연도}`를 쓴다. 쓰기 코드와 읽기 코드의 구분은 서명 키가 아니라 팩 종류(`kind: EdgeCommandLink`)·저장소·검수 기록(`review.reviewers: 2`)으로 한다 |
| D-8 | 아키텍처 문서 | 구현과 함께 v2.3으로 개정 (§6.5.2, §10.1, §11.2, §11.4, §12.1) |
| D-9 | 사전조건 현재값 | 로컬 버스 `local/v1/raw/{deviceId}` 최근값을 먼저 쓰고, 값이 없거나·수집 주기 × 2보다 오래됐거나·BAD·수가 아니면 C04가 명령 링크 `readTag`로 PLC에서 다시 읽는다. 그 읽기가 실패하면 `E_PRECONDITION`. (수집은 변경분만 보내므로 값이 안 바뀌는 장치도 명령할 수 있게 하기 위함. 2026-12-31 결정) |

---

## 1. 배경: 지금 일반화가 덜 된 곳

v2.2에서 수집 SPI와 수집 호스트는 프로토콜과 무관하게 만들어졌다. 그러나 그 바깥에 내장 3종(opcua·modbus·lora)을 이름으로 특별 취급하는 곳이 남아 있고, 수집 드라이버가 PLC 쓰기까지 맡는 구조가 책임을 섞는다.

| # | 곳 | 지금 동작 | 문제 |
|---|---|---|---|
| G1 | 계약 태그 필드 `EdgeConfig.Tag` | `nodeId`(OPC UA), `address`·`words`(Modbus), `field`(LoRa) + 새 드라이버용 `addr`·`params` | 같은 뜻(태그 주소)이 필드 4개로 흩어져 있고, 프로토콜이 늘면 계약을 늘리고 싶은 압력이 생긴다 |
| G2 | 계약 장치 필드 `EdgeConfig.Device`, SPI `DriverContext` | 프로토콜 전용 필드 8개, SPI에 `host()`·`port()`·`unitId()` | G1과 같다 |
| G3 | 엣지 설정 검증 (Java `EdgeConfigValidator`, Go `edgeconfig`) | 내장 3종 필수 항목을 하드코딩 | 새 드라이버는 같은 수준의 검사를 받지 못한다. 같은 규칙을 두 벌로 유지한다 |
| G4 | 드라이버 고유 설정 검증 | 공식 팩 3종에 `schema/connector.schema.json`이 있지만 아무도 읽지 않는다 | 잘못된 설정이 게시까지 통과한다 |
| G5 | C04 쓰기 경로 `WriteRoute` | connector가 내장 3종이면 C04 내장 `PlcLink`, 그 밖이면 수집 드라이버 쓰기 대행 | 경로를 이름으로 정한다. C04에 OPC UA·Modbus 코드가 박혀 있다 |
| G6 | 수집 드라이버의 쓰기 | 수집 SPI에 `write()`·`heartbeat()`, 수집 호스트에 `WriteProxy`, 로컬 버스에 쓰기 토픽 3개 | 수집(대량·읽기)과 제어(안전·쓰기)의 책임·검수 수준·장애 영향이 섞인다. 읽기만 하려는 벤더 드라이버도 쓰기 가능한 SPI를 받는다 |
| G7 | 개발자 안내서 | 파트 README 표 몇 줄 | 과제 조직·벤더가 따라 할 문서가 없다 |
| G8 | 시뮬레이터 프로토콜 서버 | `SimRuntime`이 OPC UA·Modbus 서버를 직접 만든다 | 새 프로토콜 서버를 끼울 자리가 없다 (B05 (9) MUST) |
| G9 | 드라이버 추가 때 로컬 버스 재시작 | C15가 `restart localbus` | S3-19와 어긋난다. 업링크가 수 초 끊긴다 |
| G10 | 실기 확인 | C15 경로로 띄운 드라이버는 opcua 하나 | 새 팩 추가 흐름(S6-07)을 돌려 본 적이 없다 |

이번 범위에서 다루지 않는 것: 배열·묶음 값 타입(B13), 드라이버별 egress 방화벽 규칙(운영 호스트 SHOULD).

---

## 2. 해야 할 항목

| ID | 항목 | 해결 | 변경 파트 | 우선 |
|---|---|---|---|---|
| B16-1 | 계약 2.0: 장치·태그 필드 정규형만 남김, 변환 도구 | G1, G2 | 스펙 00, P2, P3, P4 | 1 |
| B16-2 | 계약 2.0: 커넥터 스키마 프로파일 v1과 검증기 (Java·Go, 공용 시험 벡터) | G4 | 스펙 00, P2, P4, P3 SDK | 1 |
| B16-3 | 내장 3종 하드코딩 검사 제거 → 공식 팩 스키마로 | G3 | 스펙 00, P2, P3 | 1 |
| B16-4 | 명령 링크 분리: 명령 링크 SPI·팩, C04 프로토콜 중립화, 쓰기 대행 제거 | G5, G6 | 스펙 00, P2, P3, P4 | 1 |
| B16-5 | 수집 SPI 2 (읽기 전용, 정규형 접근) | G2, G6 | 스펙 00 (SPI), P3 | 1 |
| B16-6 | 공식 팩 2.0.0: 수집 드라이버 opcua·modbus·lora, 명령 링크 opcua·modbus | G1–G6 | P3 | 1 |
| B16-7 | 로컬 버스 SIGHUP 재적재 | G9 | P2, P3 | 1 |
| B16-8 | 콘솔: 스키마 검증, D11에 명령 링크·스키마, 변환 버튼, CLI | G4 | P4 | 2 |
| B16-9 | 시뮬레이터 프로토콜 서버 SPI | G8 | P1 | 2 |
| B16-10 | 개발자 안내서 (수집 드라이버편, 명령 링크편) | G7 | 문서, P3 | 1 |
| B16-11 | 일괄 전환과 실기 확인 (S6-07 등) | G10, D-1a | `integration/`, 전 파트 | 1 |

진행 순서: B16-1·2·4·5 계약 → B16-3·7 소비처 → B16-6 팩 → B16-8·9 콘솔·시뮬레이터 → B16-10 안내서 → B16-11 전환·확인.

---

## 3. 항목별 사양

### B16-1 장치·태그 필드 정규형 (계약 2.0)

**결정: 계약이 아는 필드는 모든 프로토콜에 공통인 것만 둔다. 프로토콜 고유 값은 `addr`(태그 주소 1개)와 `params`(나머지)로만 쓴다.**

```yaml
apiVersion: iiot/v2
kind: EdgeConfig
edgeNodeId: WELD-EDGE-012
groupId: HHI-D01-P03
ring: ring-25
brokerUrl: mqtts://mqtt.p03.local:8883
profiles: [core, cmd]
drivers:                             # 수집 드라이버 팩 (읽기 전용)
  - name: opcua
commandLinks:                        # 명령 링크 팩 (B16-4)
  - name: opcua
devices:
  - deviceId: PLC-03
    connector: opcua                 # drivers[].name
    endpoint: opc.tcp://10.0.0.1:4842
    scanIntervalMs: 1000
    params: { security: none }
    tags:
      - { tag: weld/current,    type: Float, engUnit: A, addr: 'ns=3;s="DB10"."Weld"."Current"' }
      - { tag: weld/current_sp, type: Float, engUnit: A, addr: 'ns=3;s="DB10"."Weld"."CurrentSp"' }
    command:
      link: opcua                    # commandLinks[].name (B16-4)
      base: 'ns=3;s="DB20"."Cmd"'
      params: {}
      whitelist: [ { commandCode: 1201, tag: weld/current_sp, min: 80.0, max: 320.0 } ]
```

| 계층 | 계약 2.0 필드 |
|---|---|
| 설정 | `apiVersion: iiot/v2`, `kind`, `edgeNodeId`, `groupId`, `ring`, `brokerUrl`, `profiles`, `journal`, `uplink`, `drivers`, `commandLinks`, `devices` |
| 장치 | `deviceId`, `connector`, `endpoint`, `scanIntervalMs`, `params`, `tags`, `command` |
| 태그 | `tag`, `type`, `engUnit`, `addr`, `params` |
| 명령 | `link`, `base`, `params`, `whitelist` (기존 `options`는 `params`로 이름 변경) |
| 드라이버 참조 | `name`, `version` (`allowWrite` 제거) |
| 명령 링크 참조 | `name`, `version` |

| 규칙 | 수준 |
|---|---|
| `apiVersion: iiot/v1` 설정과 옛 필드는 거부한다 (`field nodeId is not allowed in iiot/v2; use addr`) | MUST |
| 알 수 없는 최상위·장치·태그 필드는 거부한다. 드라이버 고유 값은 `params`에만 둔다 (지금은 모르는 필드를 무시해서 오타가 숨는다) | MUST |
| `profiles`의 `conn-{name}`은 2.0에서 받지 않는다. 수집은 `drivers`로만 켠다 | MUST |
| `addr`의 표기와 `params`의 키는 팩의 스키마가 정한다 (B16-2) | MUST |

변환 도구 (D-1a 일괄 전환용)

| 도구 | 동작 |
|---|---|
| 계약 `EdgeConfigMigrator.v1ToV2(yaml)` | `iiot/v1` 설정을 `iiot/v2`로 기계적으로 바꾼다. 프로토콜을 몰라도 되는 규칙만 쓴다 (아래 표) |
| `iiot-site edge config migrate {edge}` / 콘솔 "2.0으로 변환" | 저장된 설정을 변환해 미리 보여 주고, 확인하면 저장한다 (게시는 따로) |
| `bundlectl migrate-config --file …` | 시험 키트·저장소 안 설정 파일 변환 |

| 옛 필드 | 2.0 | 규칙 |
|---|---|---|
| 태그 `nodeId` / `field` | `addr` | 문자열 그대로 |
| 태그 `address` | `addr` | 10진 문자열 (`40001` → `"40001"`) |
| 태그 `words` | `params.words` | 그대로 |
| 장치 `security`, `host`, `port`, `unitId`, `brokerUrl`, `topicFilter`, `devEui`, `expectedIntervalSec` | `params.{같은 이름}` | 그대로 |
| `profiles`의 `conn-{name}` | `drivers: [{name}]` | 프로파일 목록에서 뺀다 |
| `drivers[].allowWrite`, `command.options.writeVia` | 제거 | 명령이 있는 장치는 `command.link` = (내장 링크가 있는 connector면 그 이름, 없으면 변환 실패로 표시) |
| `command.options` | `command.params` | 그대로 |
| 한 태그에 옛 필드 둘 이상 (예: `nodeId`와 `field`) | — | 변환 실패로 표시하고 사람이 고친다 |

### B16-2 커넥터 스키마 프로파일 v1 (계약 2.0)

**결정: 팩 고유 설정은 팩이 내는 `schema/connector.schema.json`으로 검사한다. 스키마는 JSON Schema 부분집합만 쓰고, Java와 Go가 직접 구현한다. 모든 팩이 스키마를 반드시 낸다.**

| 항목 | 값 |
|---|---|
| 위치 | 팩의 `schema/connector.schema.json` (수집 드라이버 팩, 명령 링크 팩 모두) |
| 수집 드라이버 스키마의 검사 대상 | 장치 1대 객체 (`endpoint`, `scanIntervalMs`, `params`, `tags[]`의 `addr`·`params`) |
| 명령 링크 스키마의 검사 대상 | `{endpoint, base, params, deviceParams}` (장치 endpoint, `command.base`·`params`, 장치 `params` 사본) |
| 허용 키워드 | `type`, `properties`, `required`, `additionalProperties`(불리언만), `enum`, `const`, `pattern`, `minimum`, `maximum`, `minLength`, `maxLength`, `items`, `minItems`, `maxItems`, `anyOf`, `oneOf`, `not`. 주석용 `$schema`, `$id`, `title`, `description`, `examples`는 무시 |
| 허용하지 않는 것 | `$ref`, `$defs`, `if`/`then`/`else`, `format`, `dependentRequired` 등 나머지 전부. 쓰면 스키마 자체를 거부한다 |
| 오류 형식 | `devices[PLC-03].params.security: must be one of [none, basic256sha256]` |
| 공용 시험 벡터 | `shared/spec00-contract/schemas/test-vectors/connector-schema/*.json`. Java `ConnectorSchema`와 Go `connschema`가 같은 벡터를 통과해야 한다 |
| 프로파일 정의 문서 | `shared/spec00-contract/schemas/connector-schema-profile-v1.md` |

| 검사하는 곳 | 시점 | 실패하면 |
|---|---|---|
| 콘솔 | 엣지 설정 검증·게시 (스키마는 D11 카탈로그가 미러의 팩에서 읽음) | 게시 거부 (S4-26) |
| C15 | 동기화: 팩을 풀고 렌더링하기 전 | 적용 안 함, 종료 20 (S3-33) |
| `driver-tck`, `cmdlink-tck` | 팩 제작·검수 | 스키마 없음·프로파일 밖·예시 설정 불통과면 실패 |
| `bundlectl push-driver`·`push-cmdlink` | 게시 | 스키마가 없으면 거부 (D-4) |

### B16-3 내장 3종 하드코딩 검사 제거

| 지우는 하드코딩 | 옮겨 가는 곳 |
|---|---|
| opcua: `endpoint`가 `opc.tcp://`, 태그 `nodeId` 필수 | 수집 드라이버 `opcua` 스키마 |
| modbus: `host` 또는 `endpoint`, 태그 `address` 필수 | 수집 드라이버 `modbus` 스키마 (`addr.pattern: ^[0-9]+$`) |
| lora: `brokerUrl`·`topicFilter` 필수 | 수집 드라이버 `lora` 스키마 (`params.required`) |
| `CONNECTORS` 고정 목록, `BUILTIN_DRIVERS` | 제거. connector는 "`drivers`에 있는 이름 또는 `vendor`" |
| `BundleSpec.PROFILES`의 `conn-*` | 제거 |

- 남는 공통 검사 (계약 Java·Go): ID 형식, 장치·태그 중복, 태그 이름 규칙, `type`이 계약 `TagType`, connector가 `drivers`에 있음, `command.link`가 `commandLinks`에 있음, 화이트리스트 태그가 장치 태그에 있음·범위, 알 수 없는 필드 거부.
- 완료 판정: 계약·C15·수집 호스트·C04 코드에서 `opcua`·`modbus`·`lora` 문자열이 시험 코드와 예시 말고는 나오지 않는다 (S3-36).

### B16-4 명령 링크 분리 (D-2)

**결정: 수집 드라이버는 읽기만 한다. PLC 명령 영역에 쓰는 코드는 "명령 링크"라는 별도 플러그인으로 만들고, C04만 올린다. C04는 프로토콜을 모르고 핸드셰이크 판정만 한다.**

구조

| 구성 | 역할 |
|---|---|
| C04 (`cmd`) | G4 검증 1–7, 장치별 직렬 실행, **프로토콜 중립 핸드셰이크 상태 기계**(`CMD_REQ` 내림·확인 → `CMD_SEQ`·`CMD_CODE`·`CMD_VALUE` 쓰기 → `CMD_REQ` → `CMD_ACK`/`CMD_NAK` → `CMD_DONE` → `CMD_RESULT` 읽기, 시간 초과), 재읽기 판정, HB_EDGE 주기, ACK 발행. 명령 링크 팩을 전용 클래스 로더로 올린다 |
| 명령 링크 | 프로토콜 하나의 **명령 영역 필드 읽기·쓰기만** 한다. 판정·재시도·시간 초과·순서는 C04가 한다 |
| 수집 드라이버 | 읽기 전용 (B16-5) |

명령 링크 SPI (`com.myiot.edge.cmdlink`, `spiVersion "1"`, 새 모듈 `shared/spec00-contract/iiot-cmdlink-spi`)

```java
package com.myiot.edge.cmdlink;

public interface CommandLinkFactory {
    String name();                                  // cmdlink.yaml의 name
    String spiVersion();                            // "1"
    CommandLink create(LinkContext ctx);            // 장치 1대당 1개
}

public interface CommandLink extends AutoCloseable {
    void connect() throws LinkException;
    /** 명령 영역 필드 하나를 쓴다. field: HB_EDGE, CMD_SEQ, CMD_CODE, CMD_VALUE, CMD_REQ. */
    void write(CommandField field, Object value) throws LinkException;
    /** 명령 영역 필드 하나를 읽는다. field: HB_PLC, CMD_ACK, CMD_NAK, CMD_REASON, CMD_DONE, CMD_RESULT. */
    Object read(CommandField field) throws LinkException;
    /** 재읽기: 장치 태그의 현재값 (태그의 addr, type은 LinkContext.tags()). */
    Object readTag(String tag) throws LinkException;
    LinkHealth health();
    @Override void close();
}
```

- `CommandField`의 이름·타입·방향은 계약 `CommandArea`(아키텍처 §10.1 "명령 전용 영역 +0–+12")에서 가져온다. 필드가 PLC 어디에 있는지(`base` + 오프셋 → 프로토콜 주소)는 명령 링크가 계산한다.
- `LinkContext`: `deviceId`, `endpoint`, `commandBase`, `params`(= `command.params`), `deviceParams`(= 장치 `params`, 읽기 전용), `tags`(재읽기용 `tag`·`type`·`addr`), `workDir`, `log`. 접속 값(예: Modbus `unitId`)은 장치 `params` 한 곳에만 적는다.

명령 링크 팩

| 항목 | 값 |
|---|---|
| 저장소 | `iiot/edge-cmdlink/{name}`, 태그 `{version}`·`{ring}` |
| artifactType / layer | `application/vnd.iiot.edge.cmdlink.v1` / `application/vnd.iiot.edge.cmdlink.layer.v1.tar+gzip` |
| 내용 | `cmdlink.yaml`, `lib/*.jar`, `schema/connector.schema.json`(필수), `sbom.cdx.json` |
| 서명 키 | 드라이버 서명 키 `driver-sign-{연도}` (D-7, 수집 드라이버와 공용. 번들 키와는 별도). 공개키는 공통 번들 `trust/driver-sign-*.pub` |
| 검수 | 소스 제출 필수, 2인 코드 리뷰(`review.reviewers: 2`), 시뮬레이터 핸드셰이크 5종(수락·거부·무응답·재읽기 불일치·SEQ 재전송) — 기존 "쓰기 권한 드라이버" 검수 조건을 그대로 옮긴다 |

```yaml
apiVersion: iiot/v2
kind: EdgeCommandLink
name: opcua                     # ^[a-z][a-z0-9]{1,15}$
version: 2.0.0
spiVersion: "1"
minCmdVer: 3.0.0                # C04(cmd 이미지) 최소 버전
maker: 플랫폼 개발·운영 조직
egress: [ { proto: tcp, port: 4840 } ]
native: false
review: { id: LNK-2027-0001, reviewers: 2 }
```

C04 컨테이너에 붙이기 (C15)

| 항목 | 사양 |
|---|---|
| 보관 | `/opt/iiot/cmdlinks/{name}/{digest}/`, 링크별 최근 2개 |
| 렌더링 | 공통 번들의 `config/cmd-links.tmpl.yaml`로 `render/compose.cmd.yaml` (cmd 서비스에 링크 디렉터리를 읽기 전용으로 붙이는 덧씌움)을 만든다. 실행은 `-f compose.yaml -f render/compose.drivers.yaml -f render/compose.cmd.yaml` |
| 정책 R13 (신규) | cmd 서비스에 추가되는 마운트는 `/opt/iiot/cmdlinks/{name}/{digest}:/opt/iiot/cmdlinks/{name}:ro`만. 다른 서비스에는 명령 링크 디렉터리를 붙일 수 없다 |
| 롤백 | 링크 갱신 뒤 헬스 게이트(cmd 헬스 + 링크 연결) 실패 시 그 링크만 직전 다이제스트로 |
| 명령 없는 엣지 | `commandLinks`가 비면 `compose.cmd.yaml`도 비고, `cmd` 프로파일이 꺼져 있으면 링크를 받지도 않는다 |

| 규칙 | 수준 |
|---|---|
| 드라이버 서명 키로 검증되지 않은 팩은 풀지 않는다. 번들 키로 서명한 팩은 거부 | MUST |
| C15는 팩의 `kind`와 저장소가 맞아야 받는다. `iiot/edge-cmdlink/*`에 있는 수집 드라이버 팩, `iiot/edge-driver/*`에 있는 명령 링크 팩은 거부 (같은 키로 서명하므로 종류 확인이 경계다) | MUST |
| 명령 링크 팩은 `review.reviewers`가 2 이상이어야 게시(`bundlectl push-cmdlink`)·적용된다 | MUST |
| 수집 드라이버 팩에는 쓰기 API가 없다 (SPI 2). 수집 호스트 컨테이너는 로컬 버스에 `raw`·`birth`·`conn`만 발행한다 | MUST |
| HB_EDGE는 C04만 올린다. C04가 멈추면 HB_EDGE가 멈춘다 (기존 동작 유지, 쓰기 대행의 `cmd/alive` 불필요) | MUST |
| 사전조건 현재값은 C04가 `local/v1/raw/{deviceId}` 최근값을 먼저 쓰고, 없거나 오래됐으면(수집 주기 × 2, BAD, 수 아님) 명령 링크 `readTag`로 PLC에서 읽는다 (D-9) | MUST |
| 위험 등급 L3 명령은 플랫폼 조직이 만든 공식 링크로만 (SHOULD) | SHOULD |

계약에서 없애는 것

| 대상 | 이유 |
|---|---|
| 토픽 `local/v1/cmd/write/{deviceId}`, `local/v1/cmd/result/{deviceId}`, `local/v1/cmd/alive` | 쓰기가 C04 프로세스 안으로 들어와 버스를 거치지 않는다 |
| 페이로드 `CmdWrite`, `CmdWriteResult`, `CmdAlive` | 같다 |
| `EdgeConfig.Driver.allowWrite`, `DriverManifest.capabilities`의 `write`, `review.level: write` | 수집 드라이버는 읽기 전용 |
| 로컬 버스 ACL의 c04 `cmd/write` 발행, 드라이버 계정의 쓰기 관련 줄 | 같다 |
| `WriteRoute`, 수집 호스트 `WriteProxy`, C04의 쓰기 대행 경로, C04 내장 `OpcUaPlcLink`·`ModbusPlcLink` | 명령 링크 팩으로 대체 |

아키텍처 영향 (v2.3에 반영할 것)

- §6.5.2 "jar 드라이버의 PLC 쓰기 대행"을 "명령 링크"로 바꿔 쓴다. 남는 위험(검수 통과한 코드가 명령 영역 밖에 쓰는 것을 실행 시점에 막을 수 없음)은 그대로이지만, 그 코드가 **수집 드라이버가 아니라 명령 링크 팩에만** 있게 되어 검수 대상이 줄어든다. O-21은 명령 링크 기준으로 다시 묻는다.
- §10.1 G4–G5 사이의 경로 설명, §11.2 서명 키 표(드라이버 서명 키가 명령 링크도 서명), §11.4 R13, §12.1 배포 아티팩트 4종.

### B16-5 수집 SPI 2 (읽기 전용)

```java
package com.myiot.edge.spi;   // spiVersion "2"

public interface CollectorDriver extends AutoCloseable {
    void connect() throws DriverException;
    List<TagDescriptor> describe();
    Mode mode();
    default List<TagSample> poll() throws DriverException { throw new UnsupportedOperationException(); }
    default void subscribe(SampleSink sink) throws DriverException { throw new UnsupportedOperationException(); }
    DriverHealth health();
    @Override void close();
    enum Mode { POLL, SUBSCRIBE }
}

public interface DriverContext {
    String deviceId();
    String endpoint();
    int scanIntervalMs();
    Map<String, Object> params();
    List<TagConfig> tags();
    java.nio.file.Path workDir();
    DriverLogger log();
    record TagConfig(String tag, String type, String engUnit, String addr, Map<String, Object> params) {}
}
```

| SPI 1 → 2 | 변경 |
|---|---|
| 제거 | `CollectorDriver.write()`, `heartbeat()`, `CommandWrite`, `WriteOutcome`, `DriverContext.host()`·`port()`·`unitId()`·`commandBase()`, `TagConfig`의 `nodeId`·`address`·`words`·`field` |
| 추가 | `Params` 도우미 (`string(params, key, default)`, `integer`, `bool`, `required` → 없으면 `DriverException("config", …)`) |
| 수집 호스트 | `spiVersion "2"` 팩만 올린다. `"1"` 팩은 거부 (D-1a 일괄 전환) |
| `driver.yaml` | `apiVersion: iiot/v2`, `spiVersion: "2"`, `capabilities` 제거(읽기 전용이 기본), `review.level` 제거 |

### B16-6 공식 팩 2.0.0

| 팩 | 종류 | 변경 |
|---|---|---|
| `opcua` | 수집 드라이버 | SPI 2, 태그 `addr`(NodeId), `params.security`. 쓰기 코드 제거 |
| `modbus` | 수집 드라이버 | SPI 2, 태그 `addr`(정수 문자열), `params.words`, 장치 `endpoint`(`tcp://host:port`) 또는 `params.host`·`port`·`unitId`. 쓰기 코드 제거 |
| `lora` | 수집 드라이버 | SPI 2, 태그 `addr`(JSON 필드), `params.brokerUrl`·`topicFilter`·`devEui`·`expectedIntervalSec` |
| `opcua` | 명령 링크 | 기존 C04 `OpcUaPlcLink`와 `drivers/cmdarea`의 OPC UA 부분을 옮김 |
| `modbus` | 명령 링크 | 기존 C04 `ModbusPlcLink`와 `drivers/cmdarea`의 Modbus 부분을 옮김 |
| `demo` | 수집 드라이버 (예제) | SPI 2 |
| `demo` | 명령 링크 (예제) | 메모리 안 가짜 명령 영역. 안내서와 `cmdlink-tck` 예제용 |

- 번들: 공통 번들 `3.0.0`, `contractVer: "2.0"`, 수집 호스트 `3.0.0`, cmd 이미지 `3.0.0`, `minAgentVer: 2.0.0`.
- `drivers/cmdarea` 모듈은 명령 링크 공통 도우미로 바꾸거나 없앤다 (핸드셰이크 상태 기계는 C04로).

### B16-7 로컬 버스 SIGHUP 재적재 (D-3)

| 항목 | 사양 |
|---|---|
| 동작 | `render/localbus`(드라이버 ACL·계정)가 바뀌면 C15가 `localbus` 컨테이너에 `SIGHUP`을 보낸다. 재시작하지 않는다 |
| 로컬 버스 | 진입 스크립트의 파일 생성 부분을 `/usr/local/bin/localbus-render`로 분리. Mosquitto 앞단의 작은 감시 프로세스(셸 `trap HUP`)가 SIGHUP을 받으면 `localbus-render`로 `passwd`·`acl`을 다시 만들고 `mosquitto`에 SIGHUP을 넘긴다 (Mosquitto는 SIGHUP에 `password_file`·`acl_file`을 다시 읽는다) |
| 확인 | C15는 SIGHUP 뒤 새 드라이버 계정으로 로컬 버스 접속을 시험한다 (`localbus` 헬스와 별도). 10초 안에 안 되면 그때만 재시작으로 대체하고 경고 |
| 수용 기준 | S3-19 재통과: 드라이버 추가 때 `localbus`·`uplink`·`health`·`cmd` 재시작 0 |

### B16-8 콘솔 (사이트 콘솔 P4)

| 항목 | 내용 |
|---|---|
| 게시 검증 | 계약 공통 검증 + 수집 드라이버·명령 링크 스키마 검증 (B16-2). 장치·경로별 오류 |
| `iiot/v1` 설정 | 게시 거부. "2.0으로 변환" 버튼으로 변환 결과(변환 실패 표시 포함)를 보여 주고 저장 |
| D11 | 수집 드라이버와 명령 링크를 탭으로 나눠 표시 (저장소, 태그, 서명 검증 — 링크는 명령 링크 키로, 쓰는 엣지 수). 상세에 스키마 표 |
| 엣지 설정 편집 | `commandLinks` 선택, 장치 명령의 `link` 선택 |
| CLI | `iiot-site edge config validate|migrate`, `iiot-site cmdlink list|show` |
| 매뉴얼 | `docs/manuals/site-console-*.md` 개정 |

### B16-9 시뮬레이터 프로토콜 서버 SPI (P1)

```java
package com.myiot.sim.protocol;

public interface ProtocolServerFactory { String name(); ProtocolServer create(ProtocolContext ctx); }

public interface ProtocolServer extends AutoCloseable {
    void start() throws Exception;      // 가상 PLC의 태그와 명령 영역을 이 프로토콜로 노출
    @Override void close();
}
```

| 항목 | 내용 |
|---|---|
| 등록 | `ServiceLoader<ProtocolServerFactory>`. 기존 OPC UA·Modbus 서버를 이 인터페이스로 옮긴다 |
| 설정 | `sim.yaml`의 PLC마다 `protocol:` (기본값은 지금 동작과 같게) |
| 명령 영역 | 프로토콜 서버는 명령 영역 필드를 읽고 쓰는 어댑터만. ACK·NAK·DONE·인터록 판정은 공통 `command` 패키지 |
| 장애 주입 | 끊기·지연·무응답을 공통 API가 `ProtocolContext.faults()`로 전달 |
| 예제 | `demo` 프로토콜 서버 (안내서용) |

### B16-10 개발자 안내서

| 문서 | 내용 |
|---|---|
| `docs/guides/driver-developer-guide.md` | 수집 드라이버편. ① 구조 한 장 (수집 호스트·SPI 2·팩·C15) ② 빠른 시작 (`demo` 복사 → 빌드 → `driver-tck` → 포장 → `--dev` 설치 → 엣지 쌍 확인) ③ SPI 2 참조 (메서드별 계약, 스레드 모델, 예외 `reason`, 품질·시각) ④ 설정 정규형과 `connector.schema.json` 작성법 (프로파일 키워드 표, 예) ⑤ 금지 API와 컨테이너 제약 ⑥ `driver.yaml` 참조 ⑦ 포장·서명·게시·검수 ⑧ 시뮬레이터에 프로토콜 서버 넣기 ⑨ 문제 해결 |
| `docs/guides/cmdlink-developer-guide.md` | 명령 링크편. ① C04와 링크의 책임 경계 (판정은 C04, 링크는 필드 I/O) ② 명령 영역 필드표와 주소 계산 ③ 명령 링크 SPI 참조 ④ `cmdlink.yaml`·스키마 ⑤ `cmdlink-tck`와 핸드셰이크 5종 시험 ⑥ 검수(소스·2인 리뷰)·서명 키 ⑦ 남는 위험과 현장 안전 담당 확인 사항 |
| `driver-sdk/README.md`, `cmdlink-sdk/README.md` | 디렉터리 안내, 명령 요약, 안내서 링크 |

### B16-11 일괄 전환과 실기 확인 (D-1a)

| 단계 | 내용 |
|---|---|
| 1 | 저장소 안 설정 전부 변환: `integration/edge-config.yaml`, P2 시험 키트 설정, P3 `dev/render*`, P4 시험·예시, 매뉴얼 예시 |
| 2 | 공통 번들 3.0.0, 수집 드라이버 팩 2.0.0, 명령 링크 팩 2.0.0 게시 |
| 3 | 통합 스택: 콘솔 DB의 기존 엣지 설정을 `migrate`로 변환 후 게시. 1.x로 등록된 엣지 쌍은 `down -v` 후 다시 등록 |
| 4 | 실기 확인: `check.sh --cmd`(명령 왕복이 명령 링크 경로로 `VERIFIED`), `edges.sh up` 쌍에서 S6-07·S3-33·S3-37 |

---

## 4. 계약 2.0 변경 목록

| 대상 | 변경 |
|---|---|
| `ContractVersion` | `CURRENT = "2.0"`, `SUPPORTED = [2.0]` (D-1a 예외로 N-1 없음) |
| `EdgeConfig` | `apiVersion: iiot/v2`, 옛 필드 제거, `commandLinks` 추가, `Command.link`·`params`, `Driver.allowWrite` 제거, 알 수 없는 필드 거부 |
| `EdgeConfigValidator` | 하드코딩 제거, 공통 검사만, `validate(c, edge, catalog)`의 catalog에 스키마 포함 |
| `EdgeConfigMigrator` (신규) | v1 → v2 변환 |
| `connector/ConnectorSchema` (신규) | 프로파일 v1 검증기 |
| `driver/DriverManifest` | `apiVersion: iiot/v2`, `spiVersion "2"`, `capabilities`·`review.level` 제거 |
| `cmdlink/CommandLinkManifest`·`Validator` (신규) | `cmdlink.yaml` |
| `CommandArea` | 필드 이름·타입·방향을 명령 링크 SPI와 공유하는 목록으로 정리 (B06 후보였던 `CmdField` 흡수) |
| `Topics.Local` | `cmd/write`·`cmd/result`·`cmd/alive` 제거 |
| `payload` | `CmdWrite`·`CmdWriteResult`·`CmdAlive` 제거 |
| `BundleSpec` | `CMDLINK_*` 상수, `cmdlinkRepo()`, `BUILTIN_DRIVERS`·`conn-*` 프로파일 제거 |
| `BundlePolicy` | R13 (cmd 서비스의 명령 링크 마운트) |
| SPI | `iiot-collector-spi` → `spiVersion "2"`. 신규 모듈 `iiot-cmdlink-spi` |
| 스키마·문서 | `edge-config.schema.json` v2, `driver-manifest`·`cmdlink-manifest`, `connector-schema-profile-v1.md` |
| 시험 벡터 | `test-vectors/migrate/` (v1 → v2), `test-vectors/connector-schema/` — Java·Go 공용 |
| `INTERFACES` | `INTERFACES-v2.3.md`로 개정 (§1 드라이버 팩, 신규 명령 링크 절, 쓰기 대행 절 삭제) |

---

## 5. 수용 기준

| ID | 시나리오 | 기대 |
|---|---|---|
| S0-20 | 변환 시험 벡터 (Java·Go) | 같은 입력에 같은 v2 결과·같은 변환 실패 |
| S0-21 | 커넥터 스키마 시험 벡터 (Java·Go) | 같은 통과·오류. 프로파일 밖 키워드는 스키마 거부 |
| S0-22 | `iiot/v1` 설정·옛 필드·알 수 없는 필드 | 콘솔·C15 모두 거부, 필드별 사유 |
| S3-32 | 변환한 v2 설정으로 수집 | 변환 전과 같은 `local/v1/raw`·birth |
| S3-33 | 스키마 위반 설정을 미러에 직접 게시 (콘솔 우회) | C15 종료 20, 기존 수집 유지 |
| S3-34 | SPI 1 팩, 스키마 없는 팩 | 게시(`bundlectl`)·적용(C15) 거부 |
| S3-35 | 명령 링크 경로 명령 왕복 (opcua·modbus) | `RECEIVED → EXECUTED → VERIFIED`, PLC 값 반영, 핸드셰이크 5종 통과 |
| S3-36 | 계약·C15·수집 호스트·C04 코드에서 `opcua`·`modbus`·`lora` 검색 | 시험 코드·예시 말고 0건 |
| S3-37 | 수집 드라이버 컨테이너가 `cmd/*` 토픽에 발행 시도 | 로컬 버스 ACL 거부. 수집 SPI에 쓰기 API 없음 |
| S3-38 | 번들 키로 서명한 명령 링크 팩, 저장소·`kind`가 어긋난 팩, `review.reviewers` 1인 명령 링크 팩 | 풀지 않음, 종료 20 |
| S3-39 | 명령 링크 갱신이 헬스 게이트 실패 | 그 링크만 직전 버전, 수집 무중단 |
| S3-40 | C04 강제 종료 | 3초 안에 HB_EDGE 정지 (기존 S3-27과 같은 기대, 링크 경로) |
| S3-19 (재) | 드라이버 추가 | `collector-{name}` 1개만 생성, 다른 컨테이너 재시작 0 (SIGHUP) |
| S4-26 | 스키마 위반 설정을 콘솔에서 게시 | 게시 거부, 장치·경로별 사유 |
| S4-27 | 콘솔 "2.0으로 변환" | 변환 미리보기, 변환 실패 항목 표시, 저장 후 S0-22 통과 |
| S1-11 | 시뮬레이터에 `demo` 프로토콜 서버 플러그인 추가 | 시뮬레이터 코드 수정 없이 기동, 기존 시나리오 7종 재통과 |
| S6-07 | 엣지 쌍에 `demo` 수집 드라이버 추가 | 그 엣지에만 `collector-demo`, 재시작 0 |
| DOC-1 | 안내서만 보고 새 수집 드라이버 팩 만들기 | 안내서 명령 그대로 빌드 → TCK → 포장 → `--dev` 설치 성공 |
| DOC-2 | 안내서만 보고 `demo` 명령 링크로 `cmdlink-tck` 통과 | 같음 |

---

## 6. 남은 결정

없음. D-1–D-8은 §0에 기록했다. 구현 중 새로 생기는 결정은 이 절에 추가한다.

---

## 7. 작업 분담 (안)

| 묶음 | 범위 | 의존 |
|---|---|---|
| 계약 (리드) | `shared/spec00-contract`: 2.0 필드, 변환기, 스키마 검증기, 명령 링크 매니페스트, R13, SPI 2·명령 링크 SPI, 시험 벡터, `INTERFACES-v2.3.md` | — |
| P2 C15 | `edgeconfig` v2·Go 변환기·`connschema`, 명령 링크 수신·검증·렌더링·롤백, R13, SIGHUP, `bundlectl push-cmdlink`·`verify-cmdlink`·`migrate-config`, `iiot-agent cmdlink ls|show|rollback`, 시험 키트 | 계약 |
| P3 엣지 런타임 | 수집 호스트 3.0.0 (SPI 2, 쓰기 제거), C04 3.0.0 (중립 핸드셰이크, 링크 로더, 내장 링크 제거), 공식 팩 2.0.0 (수집 3종 + 링크 2종 + demo 2종), `driver-tck`·`cmdlink-tck`, 로컬 버스 SIGHUP, 번들 3.0.0, SDK README | 계약 |
| P4 콘솔 | v2 검증·스키마·변환 UI, D11 명령 링크, CLI, 매뉴얼 | 계약 |
| P1 시뮬레이터 | 프로토콜 서버 SPI, OPC UA·Modbus 이전, `demo` 서버 | — |
| 문서 | 안내서 2종, 아키텍처 v2.3 (`docs/specs-v2.3/iiot-platform-architecture.md`) | P3 SDK 확정 후 |
| 통합 | 저장소 설정 일괄 변환, 번들·팩 게시, 통합 스택 전환, 실기 확인 | 전부 |

---

## 8. 구현 결과 (2026-12-31)

| 항목 | 상태 | 근거 |
|---|---|---|
| B16-1 계약 2.0 정규형, 변환기 | 완료 | 계약 `ContractV20Test`, 공용 벡터 `test-vectors/migrate` (Java·Go 같은 결과) |
| B16-2 커넥터 스키마 프로파일 v1 | 완료 | `ConnectorSchema`(Java)·`internal/connschema`(Go), 공용 벡터 `test-vectors/connector-schema` |
| B16-3 하드코딩 검사 제거 | 완료 | 계약·C15·수집 호스트·C04에 프로토콜 이름 없음 (시험·예시·변환기의 옛 링크 목록 제외) |
| B16-4 명령 링크 분리 | 완료 | C04 3.0.0, 링크 팩 opcua·modbus·demo, `cmdlink-tck` 핸드셰이크 5종 통과. 계약에 `LinkContext.deviceParams()` 추가(접속 값 중복 제거) |
| B16-5 수집 SPI 2 | 완료 | 수집 호스트 3.0.0, `driver-tck` |
| B16-6 공식 팩 2.0.0 | 완료 | 수집 4종 + 링크 3종 게시·서명 검증 |
| B16-7 로컬 버스 SIGHUP | 완료 | 실기: 드라이버 추가 때 다른 컨테이너 재시작 0 |
| B16-8 콘솔 | 완료 | 단위 31건, 격리 e2e 46건 |
| B16-9 시뮬레이터 프로토콜 서버 SPI | 완료 | 단위 37건, 시나리오 7종, 외부 플러그인 jar 적재 확인 |
| B16-10 안내서 | 완료 | `docs/guides/driver-developer-guide.md`, `docs/guides/cmdlink-developer-guide.md`, SDK README 2종 |
| B16-11 일괄 전환·실기 확인 | 완료 | 아래 표 |

통합 스택 실기 확인 (계약 2.0 전환 후)

| ID | 결과 |
|---|---|
| `check.sh --cmd` | 통과 9 / 실패 0. 명령이 C04 `opcua` 명령 링크로 `VERIFIED` |
| S6-01 | 쌍 `WELD-EDGE-013` 꾸러미 등록, 번들 3.0.0 + 수집 `opcua` + 링크 `opcua`, `iiot.raw`에 `contractVer 2.0`·`jid` 헤더 |
| S3-35 | 쌍에서 명령 링크 경로 `RECEIVED → EXECUTED → VERIFIED`, 시뮬레이터 `ACCEPT`. 운전 상태가 아닐 때는 PLC 인터록 `NAK 3`으로 `E_PLC_REJECT` (설계대로) |
| S4-27 | 콘솔 DB의 v1 설정 게시 거부 + 변환 미리보기(문제 0) + 저장 |
| S6-07, S3-19 | `demo` 드라이버 추가 → `collector-demo`만 생성, 나머지 5개 컨테이너 ID 동일·재시작 0, 수집 2/2 GOOD |
| S3-22 | (첫 시도에서) 실패한 드라이버만 직전 상태로 롤백, 나머지 무중단 |
| S4-26 | 스키마 위반 설정 → 콘솔 검증에서 장치·경로별 4건 (드라이버 스키마 + 링크 스키마의 `deviceParams`) |
| S3-33 | 위반 설정을 미러에 직접 게시(서명 정상) → C15 종료 20, 기존 수집 유지 |

통합 확인에서 찾아 고친 결함

| 결함 | 원인 | 수정 |
|---|---|---|
| 드라이버 추가가 헬스 게이트에서 항상 롤백 | C15가 `compose up --wait` 뒤에 로컬 버스 SIGHUP을 보내 새 드라이버 계정이 없었다 (시험 키트는 가짜 로컬 버스라 드러나지 않음) | SIGHUP을 `up` 앞으로. 호출 순서 단위 시험 추가 |
| 재시도로 성공한 드라이버 때문에 이후 동기화가 모두 종료 20 | 실패 기록이 지금 돌고 있는 다이제스트에도 적용됨 | 적용 중인 다이제스트는 실패로 보지 않음. 단위 시험 추가 |
| 로컬 버스가 읽기 전용 루트에서 뜨지 않음 (v2.2) | `mosquitto_passwd`가 쓸 `/tmp` 없음 | tmpfs `/tmp` |
| Kafka 접속 패키지·카탈로그가 계약 1.1 | Kafka 영역은 B16 파트 밖 | `kafka-area*.yaml`, `topics.yaml` `contractVer: "2.0"` |

남은 것

- 명령 링크·드라이버 `egress` 선언을 실제 방화벽(DOCKER-USER)으로 강제하지 않는다 (운영 호스트 SHOULD).
- 번들이 바뀌어 `current` 링크가 새 릴리스를 가리킬 때, 로컬 버스 이미지가 그대로면 컨테이너가 옛 `render/localbus`를 계속 본다 (C15 `settle`이 `/opt/iiot` 마운트 컨테이너를 재시작해 대부분 덮지만, 실기로 확인하지 않았다).
- 2쌍 이상(S6-02·S6-04), 장애·성능·TCK(B01)는 돌리지 않았다.
