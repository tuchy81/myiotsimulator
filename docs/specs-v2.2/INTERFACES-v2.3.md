# v2.3 구현 인터페이스 합의 (B16: 계약 2.0, 수집기 일반화, 명령 링크)

> **이력 문서 (현재 기준 아님).** v2.3(B16, 계약 2.0) 파트 간 결합점 합의. 번들 3.0.0·에이전트 2.0.0 기준이다. **§2·§6의 로컬 버스 계정(번들 고정 `c01`·`c03`–`c05` 비밀번호)은 번들 3.1.0·에이전트 2.1.0에서 엣지별 계정으로 바뀌었다** ([점검 보고서 §5.1](../specs-v2.3/AUDIT-2026-12-31.md), 아키텍처 §11.5). 현재 기준은 [아키텍처 v2.5](../specs-v2.3/iiot-platform-architecture.md)와 [구현 사양서 v2.4](../specs-v2.3/iiot-implementation-spec.md)(계약 2.0)이다.

`INTERFACES-v2.2.md`를 이 문서가 고친다. 여기에 없는 항목은 v2.2 그대로다. 사양: `B16-collector-generalization.md` (결정 D-1–D-8).
계약 코드는 `shared/spec00-contract`에 이미 들어가 있다 (계약 `2.0`). **파트는 `shared/`를 고치지 않는다.** 빠진 게 있으면 보고한다.

## 0. 계약 2.0에 이미 있는 것

| 항목 | 위치 |
|---|---|
| `ContractVersion.CURRENT = "2.0"`, `SUPPORTED = [2.0]` (N-1 없음, D-1a) | `ContractVersion` |
| 엣지 설정 v2 레코드: `PackRef`, `Device(deviceId, connector, endpoint, scanIntervalMs, params, tags, command)`, `Tag(tag, type, engUnit, addr, params)`, `Command(link, base, params, whitelist)`, `commandLinks` | `edgeconfig/EdgeConfig` |
| 구조 검사(옛 필드·알 수 없는 필드·`iiot/v1`), 공통 검사, 팩 스키마 검사 | `edgeconfig/EdgeConfigValidator.structure/check/validate` |
| 검증용 팩 목록 | `edgeconfig/PackCatalog` |
| v1 → v2 변환 | `edgeconfig/EdgeConfigMigrator.v1ToV2` |
| 커넥터 스키마 프로파일 v1 검증기 | `connector/ConnectorSchema` (정의: `schemas/connector-schema-profile-v1.md`) |
| `driver.yaml` v2 (`spiVersion "2"`, `capabilities` 없음, `review.reviewers`) | `driver/DriverManifest`, `DriverManifestValidator` |
| `cmdlink.yaml` (`kind: EdgeCommandLink`, `review.reviewers ≥ 2`) | `cmdlink/CommandLinkManifest`, `CommandLinkManifestValidator` |
| 명령 링크 저장소·미디어 타입·파일 이름, `CONNECTOR_SCHEMA_FILE`, `VENDOR_CONNECTOR`, `PROFILES = [core, cmd]` | `BundleSpec` |
| R13 (명령 링크 마운트는 cmd만, `/opt/iiot/cmdlinks/{name}/{hex}:/opt/iiot/cmdlinks/{name}:ro`) | `bundle/BundlePolicy.checkCmdLinkMounts` |
| 수집 SPI 2 (읽기 전용, `DriverContext(deviceId, endpoint, scanIntervalMs, params, tags, workDir, log)`, `TagConfig(tag, type, engUnit, addr, params)`, `Params`) | 모듈 `iiot-collector-spi` |
| 명령 링크 SPI 1 (`CommandLinkFactory`, `CommandLink.write/read/readTag`, `CommandField`, `LinkContext` — `params`=command.params, `deviceParams`=장치 params 읽기 전용) | 새 모듈 `iiot-cmdlink-spi` (`com.myiot:iiot-cmdlink-spi:1.0.0`) |
| 없앤 것: `Topics.Local` 쓰기 토픽, `CmdWrite`·`CmdWriteResult`·`CmdAlive`, `BUILTIN_DRIVERS`, `allowWrite`, `effectiveDrivers()` | — |
| 공용 시험 벡터 `schemas/test-vectors/{connector-schema,migrate}` (형식: 그 디렉터리 README) | Java `ContractV20Test`가 통과. **Go도 같은 벡터를 통과해야 한다** |

## 1. 버전

| 대상 | 버전 |
|---|---|
| 계약 | `2.0` |
| 공통 번들 | `3.0.0` (`contractVer: "2.0"`, `minAgentVer: 2.0.0`) |
| C15 `iiot-agent` | `2.0.0` |
| 수집 호스트 이미지 `iiot/collector-host` | `3.0.0` (수집 SPI `"2"`만 올림) |
| cmd 이미지 `iiot/cmd-agent` | `3.0.0` (명령 링크 SPI `"1"`) |
| 공식 수집 드라이버 팩 `opcua`·`modbus`·`lora`·`demo` | `2.0.1` (`minHostVer: 3.0.0`). 2.0.0과 코드는 같고 재현 가능 빌드로 다시 낸 판 |
| 공식 명령 링크 팩 `opcua`·`modbus`·`demo` | `2.0.1` (`minCmdVer: 3.0.0`) |

## 2. 공통 번들 3.0.0 (P3 `bundle/`)

```yaml
apiVersion: iiot/v2
kind: EdgeBundle
version: 3.0.0
contractVer: "2.0"
minAgentVer: 2.0.0
services: [localbus, uplink, health, cmd]
collectorHost:
  image: ${IIOT_REGISTRY}/iiot/collector-host@sha256:<CI>
  version: 3.0.0
cmd:
  version: 3.0.0                         # minCmdVer 검사용 (이미지는 compose.yaml의 cmd 서비스)
driverTemplate: config/driver-service.tmpl.yaml
cmdLinkTemplate: config/cmd-links.tmpl.yaml
```

- `driver-service.tmpl.yaml`: v2.2와 같되 `{{.AllowWrite}}`·`COLLECTOR_ALLOW_WRITE` 없음.
- `cmd-links.tmpl.yaml` (신규): Go `text/template`, 변수 `.Links` = `[{Name, Version, Digest(hex)}]`. 링크가 하나 이상이면 cmd 서비스 덧씌움을, 없으면 `services: {}`를 만든다.

```yaml
{{- if .Links }}
services:
  cmd:
    environment:
      CMD_LINKS: "{{ range $i, $l := .Links }}{{ if $i }},{{ end }}{{ $l.Name }}{{ end }}"
    volumes:
{{- range .Links }}
      - /opt/iiot/cmdlinks/{{ .Name }}/{{ .Digest }}:/opt/iiot/cmdlinks/{{ .Name }}:ro
{{- end }}
{{- else }}
services: {}
{{- end }}
```

- `trust/`: `driver-sign-*.pub` (수집 드라이버·명령 링크 공용, D-7), `cmd-sign-*.pub`, `cosign.pub`는 그대로.

## 3. 명령 링크 팩 (B16-4) — P2 ↔ P3 ↔ P4

- 압축 `cmdlink.tar.gz`: `cmdlink.yaml`, `lib/*.jar`, `schema/connector.schema.json`(**필수**), `sbom.cdx.json`.
- OCI: 저장소 `iiot/edge-cmdlink/{name}`, 태그 `{version}`·`{ring}`, `artifactType` `application/vnd.iiot.edge.cmdlink.v1`, layer `application/vnd.iiot.edge.cmdlink.layer.v1.tar+gzip`. 서명 형식·키는 드라이버 팩과 같다 (`driver-sign`).
- `bundlectl push-cmdlink (--dir|--file) --registry … --key driver-sign.key [--ring] [--plain-http]`, `bundlectl verify-cmdlink --ref … --pub … [--cmd-ver 3.0.0]`. 게시 때 `cmdlink.yaml` 검사(`review.reviewers ≥ 2`)와 스키마 존재·프로파일 검사.
- C15: 엣지 설정 `commandLinks`를 다이제스트로 풀고 → 서명(드라이버 키) → **저장소가 `iiot/edge-cmdlink/`이고 layer 미디어 타입·`kind`가 명령 링크인지** → `cmdlink.yaml` 검사(`minCmdVer` vs 번들 `cmd.version`) → `/opt/iiot/cmdlinks/{name}/{hex}/`에 풀기(최근 2개) → `render/compose.cmd.yaml` → R1–R13 → `up`. 실행은 `-f compose.yaml -f render/compose.drivers.yaml -f render/compose.cmd.yaml`. 링크 갱신이 헬스 게이트를 못 넘으면 그 링크만 직전 다이제스트로.
- 드라이버 팩도 반대로 확인한다: `iiot/edge-driver/`에 명령 링크 layer·`kind`가 있으면 거부.
- 상태 `state.json`의 적용 조합에 `cmdlinks{name: digest}` 추가. `iiot-agent cmdlink ls|show|rollback`, `cmdlink install --file --dev`.

## 4. C04 (P3 `cmd-agent` 3.0.0)

- 프로토콜 코드 없음. `OpcUaPlcLink`·`ModbusPlcLink`·쓰기 대행 경로·`WriteRoute`를 지운다.
- 시작 때 `CMD_LINKS`의 각 이름에 대해 `/opt/iiot/cmdlinks/{name}/lib/*.jar`를 전용 클래스 로더(부모 = 명령 링크 SPI + JDK)로 올리고 `ServiceLoader<CommandLinkFactory>`에서 이름이 같은 것 하나를 찾는다. `cmdlink.yaml`도 다시 검사한다.
- 장치마다 `command.link`의 팩토리로 `CommandLink`를 만들고, **프로토콜 중립 핸드셰이크**를 돌린다 (구현: `cmdlink-sdk/cmdlink-host`): G4 통과 → `CMD_REQ=false`로 내리고 `CMD_ACK`·`CMD_NAK`·`CMD_DONE`이 내려가기를 기다림 → `CMD_SEQ`·`CMD_CODE`·`CMD_VALUE` 쓰기 → `CMD_REQ=true` → `CMD_ACK`/`CMD_NAK` 대기(`ackTimeoutMs`, 기본 `CommandArea.ACK_TIMEOUT_MS`, `command.params.ackTimeoutMs`로 덮어씀) → `EXECUTED` → `CMD_DONE` 대기 → `CMD_RESULT` 읽기 → `readTag(화이트리스트 태그)` 재읽기 판정 → `VERIFIED`/`E_READBACK`. NAK → `REJECTED(E_PLC_REJECT, plcReason=CMD_REASON)`, 시간 초과 → `REJECTED(E_PLC_TIMEOUT)`, 핸드셰이크 중 `LinkException`·링크의 RuntimeException(`link-error`) → `E_PLC_TIMEOUT`, 재읽기 `readTag` 실패 → `E_READBACK`, 사전조건용 `readTag` 실패 → `E_PRECONDITION`. `command.params`: `ackTimeoutMs`·`doneTimeoutMs`(수 또는 수 문자열), `readbackTolerance`(수), `precondition.tolerance`가 있으면 그것이 우선. 장치별 직렬 실행, `CMD_REQ` 원복 순서는 v2.2 `Handshake`와 같다.
- HB_EDGE: 명령 영역이 있는 장치마다 1초에 한 번 `write(HB_EDGE, counter)` (주기 스레드, 장치 작업과 같은 잠금). C04가 멈추면 멈춘다 (S3-40).
- 사전조건 현재값 (B16 D-9로 결정): 로컬 버스 `local/v1/raw/{dev}` 최근값을 먼저 쓰고, 값이 없거나·수집 주기 × 2보다 오래됐거나·BAD·수가 아니면 링크 `readTag`로 PLC에서 읽는다.
- `/internal/stats`에 링크별 상태(`links: [{name, version, devices: [{deviceId, connected, reason, errCnt}]}]`).

## 5. 수집 호스트 3.0.0 (P3 `collector-host`)

- 수집 SPI `"2"` 팩만 올린다. `WriteProxy`·쓰기 관련 환경변수 제거. `DeviceContext`는 v2 `Device`를 그대로 옮긴다 (정규화 없음 — 옛 필드는 설정에 존재할 수 없다).
- 로컬 버스 계정 `c01-{name}`의 ACL에는 `raw`·`birth`·`conn` 쓰기만 있다.

## 6. 로컬 버스 SIGHUP (B16-7) — P2 ↔ P3

- 로컬 버스 이미지: 파일 생성(`passwd`, `acl`)을 `/usr/local/bin/localbus-render`로 분리. PID 1 셸이 `localbus-render` → `mosquitto &` → `trap 'localbus-render && kill -HUP $MOSQ' HUP` → `wait` 반복. Mosquitto는 SIGHUP에 `password_file`·`acl_file`을 다시 읽는다.
- C15: `render/localbus`가 바뀌면 `docker kill -s HUP <localbus 컨테이너>`. 그 뒤 10초 안에 `docker exec <localbus> mosquitto_sub -h 127.0.0.1 -u c01-{name} -P <비밀번호> -t 'local/v1/raw/#' -C 1 -W 2`처럼 새 계정으로 붙어 보고(타임아웃 종료 코드 27은 성공으로 본다 — 접속은 됐다는 뜻, 인증 실패는 5), 안 되면 그때만 `restart localbus`로 대체하고 경고를 남긴다.
- 드라이버 ACL 형식 (쓰기 줄 없음):

```
user c01-{name}
topic write local/v1/raw/{deviceId}
topic write local/v1/birth/{deviceId}
topic write local/v1/conn/{deviceId}
```

- 기본 ACL `c04`: `read local/v1/cmd/req`, `write local/v1/cmd/ack`, `read local/v1/raw/+`. `cmd/write`·`cmd/result`·`cmd/alive` 줄은 지운다.

## 7. 팩 스키마 검사 지점 (B16-2, D-4)

| 곳 | 방법 |
|---|---|
| (공통) 링크 스키마 검사 대상 | `{endpoint, base, params, deviceParams}` — `deviceParams`는 장치 params 사본 |
| 콘솔 (P4) | 게시·검증 때 `EdgeConfigValidator.check(yaml, edge, catalog)`. catalog는 D11이 미러에서 읽은 수집 드라이버·명령 링크 팩의 스키마 (버전 고정이면 그 버전, 아니면 엣지 ring 태그) |
| C15 (P2) | 동기화 때 팩을 푼 뒤 Go 검증기 (`internal/connschema`, Java와 같은 벡터) |
| `driver-tck`·`cmdlink-tck` (P3) | 스키마 없음·프로파일 밖이면 실패, `src/tck/device.yaml`(드라이버)·`src/tck/command.yaml`(링크) 예시가 스키마 통과 |
| `bundlectl push-driver`·`push-cmdlink` (P2) | 스키마 없음·프로파일 밖이면 게시 거부 |

## 8. 변환 도구 (D-1a)

| 도구 | 파트 |
|---|---|
| 계약 `EdgeConfigMigrator.v1ToV2` (Java) | 계약 (완료) |
| `bundlectl migrate-config --file in.yaml [-o out.yaml]` (Go, 같은 규칙·같은 벡터 `test-vectors/migrate`) | P2 |
| 콘솔 `POST /api/edges/{edge}/config/migrate` (미리보기 + 저장), 화면 버튼, `iiot-site edge config migrate {edge} [--apply]` | P4 |

## 9. 저장소 안 설정 일괄 변환

각 파트는 자기 디렉터리의 엣지 설정·예시·시험 설정을 v2로 바꾼다. `integration/`은 리드가 바꾼다.
