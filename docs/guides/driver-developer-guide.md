# 수집 드라이버 개발 안내서 (수집 SPI 2, 계약 2.0)

새 프로토콜의 **수집 드라이버 팩**을 만드는 사람을 위한 안내서다. 대상은 플랫폼 개발·운영 조직, 과제 조직, 벤더 개발자다.
근거 사양: 현재 — `docs/specs-v2.3/iiot-platform-architecture.md`(아키텍처 v2.5) §6.5.1·§11.4·§11.5, `docs/specs-v2.3/iiot-implementation-spec.md`(구현 사양서 v2.4) §2.3·§2.7·§5.2. 이력(결정 기록) — `docs/specs-v2.2/B16-collector-generalization.md`(B16-10), `docs/specs-v2.2/INTERFACES-v2.3.md`.
이 문서는 사양이 아니라 **코드 기준**으로 썼다. 사양과 코드가 다른 곳은 코드의 동작을 적었다 (2026-12-31 기준).

| 문서 표기 | 뜻 |
|---|---|
| MUST | 지키지 않으면 TCK·게시·적용 중 어딘가에서 거부되거나, 현장에서 수집이 멈춘다 |
| SHOULD | 권장. 어기면 검수에서 지적받는다 |
| `R` | 저장소 경로 `l2-edge/containers/spec03-edge-runtime` 의 줄임 |
| (작업 중) | 사양에는 있지만 코드에 아직 없거나 다른 조직이 고치는 중인 것 |

명령은 모두 **저장소 루트**에서 실행한다고 가정한다.

---

## ① 구조 한 장

```
  제작 조직                       플랫폼 개발·운영 조직                      사이트                     엣지 PC
 ┌──────────────┐  제출   ┌──────────────────────────────┐ 미러 ┌──────────────────┐ 설정 ┌──────────────────────────────┐
 │ 드라이버 jar  │───────▶│ 검수(driver-tck·SBOM·리뷰)    │────▶│ 사이트 콘솔 D11   │────▶│ C15 iiot-agent                │
 │ driver.yaml   │        │ 서명(CI, driver-sign 키)      │     │ 엣지 설정 drivers │     │  서명·driver.yaml·스키마 검사  │
 │ connector.    │        │ 게시 iiot/edge-driver/{name}  │     │ 게시 검사(스키마) │     │  collector-{name} 1개 생성    │
 │  schema.json  │        │  태그 {version}, ring-*       │     └──────────────────┘     │   └ 수집 호스트 + 팩(ro)      │
 └──────────────┘        └──────────────────────────────┘                               │      └ 로컬 버스 raw·birth·conn│
                                                                                          └──────────────────────────────┘
```

| 구성 | 누가 만드나 | 하는 일 | 위치 |
|---|---|---|---|
| 수집 SPI 2 | 플랫폼 (계약) | 드라이버가 구현하는 Java 인터페이스. 의존성 없음, 읽기 전용 | `shared/spec00-contract/iiot-collector-spi` (`com.myiot.edge.spi`) |
| 수집 호스트 (C01) | 플랫폼 | 팩 하나를 격리 클래스 로더로 올리고 장치마다 수집 루프를 돈다. 로컬 버스 토픽·JSON, 주기, 재연결 백오프, 변경분 판정, 타입 변환을 맡는다. 프로토콜 코드는 없다 | `R/collector-host` (이미지 `iiot/collector-host` 3.0.0) |
| 드라이버 팩 | 제작 조직 | 프로토콜만 다룬다: 접속, 값 읽기, 품질 판정 | `driver.tar.gz` = `driver.yaml` + `lib/*.jar` + `schema/connector.schema.json` + `sbom.cdx.json` |
| 드라이버 SDK | 플랫폼 | 예제 `demo`, 적합성 시험 `driver-tck`, 포장 스크립트 | `R/driver-sdk` ([README](../../l2-edge/containers/spec03-edge-runtime/driver-sdk/README.md)) |
| C15 `iiot-agent` | 플랫폼 | 팩을 받아 서명·`driver.yaml`·거부 목록·스키마를 검사하고, 공통 번들의 템플릿으로 `collector-{name}` 서비스를 만든다 | `l2-edge/host/spec02-deploy-agent` |
| 사이트 콘솔 | 플랫폼 | D11에서 미러의 팩 카탈로그(서명·스키마 표)를 보여 주고, 엣지 설정 게시 때 팩 스키마로 장치를 검사한다 | `l35-dmz/spec04-site-stack` |

- 드라이버 1개 = 컨테이너 1개(`collector-{name}`)다. 한 컨테이너에 드라이버는 하나만 올라간다 (MUST, `DriverLoader`가 강제).
- 드라이버 jar만 바뀌면 그 드라이버 컨테이너만 다시 만든다. 다른 수집과 업링크는 끊기지 않는다.
- **수집 드라이버는 읽기 전용이다.** SPI 2에는 쓰기 API가 없고, 드라이버 컨테이너의 로컬 버스 계정 `c01-{name}`은 자기 장치의 `raw`·`birth`·`conn`에만 발행할 수 있다. 비밀번호는 C15가 엣지마다 만들고, 공용 계정 `c01`은 번들 3.1.0에서 없앴다 (남의 계정으로 붙으면 인증 실패).
  PLC 쓰기(명령)는 C04가 올리는 **명령 링크 팩**이 한다. 쓰기가 필요하면 [명령 링크 개발 안내서](cmdlink-developer-guide.md)를 본다.

---

## ② 빠른 시작

예제 드라이버 `demo`(장비 없이 사인파·카운터를 만드는 폴링형)를 복사해 `acme`라는 드라이버를 만들고, 엣지 쌍에 올려 본다.
호스트에는 Gradle이 없으므로 Gradle은 컨테이너(`gradle:8.10.2-jdk21`)에서 돌린다.

### 1. 복사와 이름 바꾸기

```bash
R=l2-edge/containers/spec03-edge-runtime
cp -r $R/driver-sdk/example-driver $R/drivers/acme
rm -rf $R/drivers/acme/build
mkdir -p $R/drivers/acme/src/main/java/com/example/iiot/acme
mv $R/drivers/acme/src/main/java/com/myiot/edge/driver/demo/*.java $R/drivers/acme/src/main/java/com/example/iiot/acme/
rm -rf $R/drivers/acme/src/main/java/com/myiot
```

| 파일 | 바꿀 것 |
|---|---|
| `$R/settings.gradle.kts` | `include(…)` 목록에 `"drivers:acme"` 추가. 이 Gradle 빌드 안에 있어야 `driver-pack.gradle.kts`와 `driver-tck`를 쓸 수 있다 |
| `drivers/acme/build.gradle.kts` | `archivesName` → `iiot-driver-acme`, `version` |
| `src/main/java/…/*.java` | `package` 줄, 팩토리 `name()` → `"acme"`, `VERSION` |
| `src/main/resources/META-INF/services/com.myiot.edge.spi.CollectorDriverFactory` | 팩토리 클래스 전체 이름 한 줄 (예: `com.example.iiot.acme.DemoDriverFactory`) |
| `src/driver/driver.yaml` | `name: acme`, `version`, `maker`, `mode`, `egress`, `resources`, `review` (⑥) |
| `src/driver/schema/connector.schema.json` | `$id`, `"connector": { "const": "acme" }`, `params`·`addr` 규칙 (④) |
| `src/tck/device.yaml` | `connector: acme`, 예시 장치 (스키마를 통과해야 한다) |

- 패키지는 `com.myiot.edge.spi` 아래에 두지 않는다 (MUST). 그 패키지의 클래스는 항상 호스트에서 오므로 드라이버 쪽 클래스는 보이지 않는다.
- SPI 의존성은 `compileOnly("com.myiot:iiot-collector-spi:1.0.0")` 그대로 둔다. `1.0.0`은 계약 빌드의 산출물 버전이고 SPI 버전(`"2"`)과는 별개다. SPI jar는 팩에 넣지 않는다 (호스트가 준다).

### 2. 빌드·적합성 시험·포장

```bash
docker run --rm -u "$(id -u):$(id -g)" -v iiot-gradle-home:/home/gradle/.gradle -v "$PWD":/src \
  -w /src/l2-edge/containers/spec03-edge-runtime gradle:8.10.2-jdk21 \
  gradle --no-daemon -q :drivers:acme:driverPack :drivers:acme:driverTck
cat $R/drivers/acme/build/driver/tck-report.txt      # 마지막 줄 "TCK RESULT: PASS (fail 0, warn N)"
```

| 결과 | 내용 |
|---|---|
| `build/driver/pack/` | 풀린 팩 (`driver.yaml`, `lib/`, `schema/`, `sbom.cdx.json`) |
| `build/driver/driver.tar.gz` | 게시·설치할 팩 |
| `build/driver/tck-report.txt` | driver-tck 결과 (⑨) |

- 이미지의 `gradle` 사용자는 uid 1000이다. 개발 PC의 uid가 다르면 `-u` 를 빼고 돌린 뒤 `build/` 소유권을 고친다.
- 단위 시험까지 한 번에: `:drivers:acme:test`. `test`는 `driverTck`에 묶여 있다.
- 저장소 규약대로 이미지 빌드로 돌릴 수도 있다 (결과물은 꺼내지 않고 로그에 시험 결과와 TCK 보고서만 찍는다):
  `flock /tmp/iiot-docker.lock docker build -f $R/docker/edge-java.Dockerfile --target test --build-arg MODULE=drivers:acme .`
- `docker/edge-java.Dockerfile`의 `driver-packs` 단계와 `bundle/ci/build-bundle.sh`는 공식 팩 4종(`opcua`·`modbus`·`lora`·`demo`)만 만든다. 새 드라이버는 위 명령으로 만든다.

### 3. 개발 레지스트리에 게시 (개발 키)

사이트 콘솔은 **미러에 있고 드라이버 서명 키로 서명된 팩**만 카탈로그에 넣고, 엣지 설정 게시 때 그 팩의 스키마로 장치를 검사한다.
그래서 처음 한 번은 개발 레지스트리에 올려야 엣지 설정을 게시할 수 있다. 통합 스택(`integration/up.sh`)과 개발 PKI(`shared/dev-pki`)가 떠 있어야 한다.

```bash
docker run --rm --network host -v "$PWD/$R/drivers/acme/build/driver:/drv:ro" \
  -v "$PWD/shared/dev-pki/out/driver-sign:/k:ro" iiot/bundlectl:dev \
  push-driver --file /drv/driver.tar.gz --registry localhost:5000 --key /k/driver-sign-2027.key --ring ring-25 --plain-http

docker run --rm --network host -v "$PWD/shared/dev-pki/out/trust:/trust:ro" iiot/bundlectl:dev \
  verify-driver --ref localhost:5000/iiot/edge-driver/acme:0.1.0 --pub /trust/driver-sign-2027.pub --host-ver 3.0.0 --plain-http

(cd l35-dmz/spec04-site-stack/install && ./iiot-site edge driver list --refresh)   # D11 카탈로그에 acme가 보이는지
```

- `0.1.0`은 `driver.yaml`의 `version`으로 바꾼다. `--ring`은 엣지 쌍의 링과 같게 둔다 (`edges.sh up`의 기본은 `ring-25`).
- `driver-sign-2027.key`는 **개발 PKI의 키**다. 운영 키는 플랫폼 CI만 갖는다 (⑦).

### 4. 엣지 쌍에서 확인

엣지 설정 파일을 만든다 (예: `acme-edge.yaml`). 명령이 없으므로 `profiles: [core]`이고 `commandLinks`는 두지 않는다.

```yaml
apiVersion: iiot/v2
kind: EdgeConfig
edgeNodeId: WELD-EDGE-013
groupId: HHI-D01-P03
ring: ring-25
brokerUrl: mqtts://mqtt.p03.local:8883
profiles: [core]
drivers:
  - name: acme            # version을 비우면 엣지의 ring 태그를 따른다
devices:
  - deviceId: ACME-01
    connector: acme
    scanIntervalMs: 1000
    params: { amplitude: 5.0, periodSec: 30 }
    tags:
      - { tag: demo/sine,  type: Float, engUnit: A, addr: sine }
      - { tag: demo/count, type: Int64, addr: counter }
```

```bash
# 새 쌍: 설정 본을 이 파일로 (edgeNodeId·ring은 edges.sh가 바꿔 쓴다). demo 계열은 설비가 필요 없다
integration/edges.sh up WELD-EDGE-013 --config "$PWD/acme-edge.yaml" --no-sim

# 이미 떠 있는 쌍: 콘솔에 저장·게시하고 바로 동기화
(cd l35-dmz/spec04-site-stack/install && ./iiot-site edge config put WELD-EDGE-013 -f ../../../acme-edge.yaml \
   && ./iiot-site edge publish WELD-EDGE-013)
integration/edges.sh sync WELD-EDGE-013

# 확인
integration/edges.sh ps WELD-EDGE-013                                   # collector-acme 가 healthy
integration/edges.sh exec WELD-EDGE-013 -- iiot-agent driver ls
integration/edges.sh exec WELD-EDGE-013 -- iiot-agent driver show acme
integration/edges.sh exec WELD-EDGE-013 -- iiot-agent logs collector-acme --tail 50
```

### 5. 고쳐 가며 다시 올리기 (`--dev` 로컬 설치)

코드를 고칠 때마다 게시할 필요는 없다. 개발 빌드의 C15는 **무서명 팩의 로컬 설치**를 받는다. 로컬 설치한 팩이 레지스트리 팩보다 우선한다.

```bash
# 2단계 gradle 명령으로 다시 빌드한 뒤
docker cp $R/drivers/acme/build/driver/driver.tar.gz iiot-edge-host-weld-edge-013:/tmp/acme.tar.gz
integration/edges.sh exec WELD-EDGE-013 -- iiot-agent driver install --file /tmp/acme.tar.gz --dev   # 설치 뒤 동기화 1회
integration/edges.sh exec WELD-EDGE-013 -- iiot-agent driver show acme    # "서명: 서명 없음 (개발 빌드 로컬 설치)"
```

- `driver install`은 개발 빌드(`!prod` 빌드 태그)이면서 `--dev`(또는 `IIOT_DEV=1`)일 때만 동작한다 (아키텍처 §6.5.1 MUST). 운영 빌드에는 없다.
- 엣지 설정의 `drivers`에 그 이름이 있어야 쓰인다. 엣지 설정 게시는 여전히 콘솔 카탈로그의 스키마로 검사하므로, **스키마를 바꿨다면** 3단계처럼 새 `version`으로 다시 게시한다.
- 엣지 컨테이너 이름은 `iiot-edge-host-{엣지 ID 소문자}`다.

---

## ③ SPI 2 참조

패키지 `com.myiot.edge.spi`, `CollectorDriverFactory.SPI_VERSION = "2"`. 의존성이 없는 jar이고 드라이버 클래스 로더의 부모에는 이 jar와 JDK만 보인다.

### 3.1 형식 한눈에

| 형식 | 요약 |
|---|---|
| `CollectorDriverFactory` | 진입점. `name()`, `spiVersion()`, `create(DriverContext)`. `META-INF/services/com.myiot.edge.spi.CollectorDriverFactory`로 등록 |
| `CollectorDriver` | 장치 1대. `connect()`, `describe()`, `mode()`, `poll()` 또는 `subscribe(sink)`, `health()`, `close()` |
| `DriverContext` | 장치 설정 (`deviceId`, `endpoint`, `scanIntervalMs`, `params`, `tags`, `workDir`, `log`) |
| `DriverContext.TagConfig` | `record(tag, type, engUnit, addr, params)` |
| `TagDescriptor` | `record(tag, type, engUnit)`. birth에 실리는 태그 정의 |
| `TagSample` | `record(tag, value, quality, ts)`. `good(tag, v)`, `bad(tag)` 도우미 |
| `SampleSink` | 구독형이 값을 넘기는 곳. `accept(sample)`, `disconnected(reason)` |
| `DriverException` | 연결·통신·설정 오류. `reason()` + message |
| `DriverHealth` | `record(connected, reason, errorCount, driverVersion)` |
| `DriverLogger` | `info`, `warn(msg, t)`, `debug` |
| `Params` | `params` 값 꺼내기 도우미 |

### 3.2 수명 주기와 스레드 모델 (수집 호스트 `DeviceWorker`)

장치 1대마다 전용 스레드(`device-{deviceId}`, 데몬, 컨텍스트 클래스 로더 = 드라이버 로더)가 아래를 반복한다.

| # | 호스트 동작 | 드라이버 메서드 |
|---|---|---|
| 1 | 드라이버 객체 만들기 — **연결 시도마다 새로** 만든다 (재연결, 섀도로 수집 주기 변경 때도) | `factory.create(ctx)` |
| 2 | 접속 | `connect()` |
| 3 | 태그 정의 읽기 → `local/v1/birth/{deviceId}` (retained) → `local/v1/conn/{deviceId}` `connected=true` (retained) | `describe()` |
| 4 | 방식 결정 | `mode()` |
| 5a | POLL: `scanIntervalMs`마다 고정 간격으로 호출. 한 주기 넘게 밀리면 밀린 주기는 건너뛴다 | `poll()` |
| 5b | SUBSCRIBE: 한 번 호출한 뒤 `scanIntervalMs`마다 sink에 쌓인 값을 모아 처리. `sink.disconnected(r)`가 오면 재연결 | `subscribe(sink)` |
| 6 | 주기마다 변경된 태그만 모아 `local/v1/raw/{deviceId}` 1건 (아래 3.5) | — |
| 7 | 1–5 어디서든 예외 → `conn(false, 사유)` → `close()` → 백오프 1초에서 두 배씩 최대 30초 → 1로. 접속에 성공하면 백오프는 1초로 돌아간다 | `close()` |

- 1–5와 7의 `close()`는 모두 같은 장치 스레드에서 불린다. 한 드라이버 객체를 여러 스레드가 동시에 부르지는 않는다.
- 장치가 여럿이면 드라이버 객체도 여럿이고 **서로 다른 스레드에서 동시에** 돈다. 팩토리와 static 상태, 장치 사이에 공유하는 자원(예: `lora`의 브로커 접속 공유)은 스레드 안전해야 한다 (MUST).
- 호스트는 `connect()`·`poll()`에 시간 제한을 걸지 않는다. 막히면 그 장치의 수집이 멈춘다. 소켓·요청 시간 제한을 드라이버가 건다 (MUST). driver-tck는 `connect()` 30초, `poll()`·`subscribe()` 각 15초를 넘기면 실패로 본다.
- `poll()`은 `scanIntervalMs` 안에 끝나야 한다 (SHOULD). 늦으면 주기를 건너뛴다.
- `subscribe()`는 구독을 걸고 **바로 돌아온다** (MUST). 값은 드라이버 자신의 스레드(라이브러리 콜백 등)에서 `sink.accept`로 넘긴다. sink는 스레드 안전하다.
- 드라이버 예외는 무엇이든(`RuntimeException`, `LinkageError` 포함) 그 장치의 재연결로만 처리하고 호스트를 멈추지 않는다. 단 `StackOverflowError`를 뺀 `VirtualMachineError`(OOM 등)는 그대로 던진다.
- 호스트가 멈출 때는 장치 루프에 정지를 알리고 0.5초 기다린 뒤 끝낸다. 막혀 있는 `poll()` 뒤의 `close()`는 불리지 않을 수 있다.
- 태그가 없는 장치는 수집하지 않는다. 장치의 `connector`가 `COLLECTOR_DRIVER`(= 팩 이름)인 커넥터 파일만 이 컨테이너가 맡는다.

### 3.3 메서드별 계약

| 메서드 | 계약 |
|---|---|
| `CollectorDriverFactory.name()` | `driver.yaml`의 `name`과 같아야 한다 (MUST, 다르면 호스트가 팩토리를 찾지 못해 기동하지 않는다) |
| `spiVersion()` | `SPI_VERSION`("2")을 돌려준다 (MUST, 다르면 호스트가 기동하지 않는다) |
| `create(ctx)` | 장치 1대당 객체 1개. 네트워크에 닿지 않는다 (SHOULD, 연결은 `connect()`에서). `null`을 돌려주지 않는다. 검사 예외를 던질 수 없으므로 설정 오류는 `connect()`에서 `DriverException("config", …)`으로 내는 편이 사유가 잘 남는다. `demo`처럼 생성자에서 `IllegalArgumentException`으로 감싸 던져도 그 장치의 오류 + 백오프로 처리된다 |
| `connect()` | 접속하고 필요한 준비를 마친다. 실패는 **`DriverException`으로만** 낸다 (MUST, driver-tck T6: 다른 예외는 실패). 시간 제한 안에 끝난다 |
| `describe()` | birth에 실을 태그 목록. 아래 3.6 |
| `mode()` | `POLL` 또는 `SUBSCRIBE`. `driver.yaml`의 `mode`와 같아야 한다 (MUST, T5). 호스트는 `driver.yaml`이 아니라 이 값으로 루프를 고른다 |
| `poll()` | POLL 전용. 태그별 현재값 목록. 매번 **모든 태그**를 돌려줘도 된다 (변경분 판정은 호스트). 통신 오류는 `DriverException` (재연결), 태그 하나의 오류는 그 태그를 `BAD`로. `null`은 빈 목록으로 다룬다(TCK는 실패) |
| `subscribe(sink)` | SUBSCRIBE 전용. 구독을 걸고 돌아온다. 연결이 끊기면 `sink.disconnected(reason)`를 부르고 더는 값을 넘기지 않는다 |
| `health()` | `null`이 아닌 `DriverHealth` (T6). **현재 수집 호스트는 이 메서드를 부르지 않는다.** 장치 상태(`/internal/stats`)는 호스트가 자기 관찰로 만든다 |
| `close()` | 드라이버가 만든 스레드·소켓·라이브러리 자원을 모두 닫는다 (MUST). 두 번 불러도 예외가 없어야 한다 (T8). 끝난 뒤 non-daemon 스레드가 남으면 T8 실패, daemon 스레드가 남으면 경고 |

### 3.4 예외와 `reason`

```java
throw new DriverException("timeout", "connect 10.0.0.1:4840: no response in 3000 ms", e);
```

| 항목 | 내용 |
|---|---|
| `reason` | 짧은 영문 소문자 사유 코드. driver-tck 보고서에 `reason=`으로 찍힌다 |
| 공식 팩이 쓰는 값 | `config`(설정 오류, `Params`가 쓴다), `timeout`, `refused`, `connect`, `io`, `state`, `security`, `subscribe`, `interrupted`, `lns-unreachable`, `no-uplink` |
| 호스트가 붙이는 값 | `disconnected`(sink 끊김 알림), `driver`(팩토리가 null), `collector stopped`(호스트 종료) |
| `conn(false)`의 사유 | **현재 호스트는 예외의 message를 쓴다** (message가 null일 때만 `reason`). SPI 주석("reason은 conn(false)의 사유")과 다르다. 그래서 message는 한 줄로 짧게, 비밀번호·토큰 없이 쓴다 (MUST) |

- `/internal/stats`의 장치 `reason`과 `edge-status.json`의 `collectors[].devices[].reason`도 같은 문자열이다.

### 3.5 값·품질·시각

| 항목 | 규칙 |
|---|---|
| `value` 형식 | `Number`, `Boolean`, `String`, 또는 `null`만 (MUST, T6). 호스트가 `describe()`의 타입으로 바꾼다 (예: Float로 선언한 태그에 `Integer`를 줘도 된다) |
| 변환 실패 | 문자열을 수로 못 바꾸는 등 변환에 실패하면 그 값은 `BAD`·값 없음으로 나간다 |
| `quality` | `"GOOD"`, `"UNCERTAIN"`, `"BAD"` (대소문자 무시). `null`은 GOOD, 그 밖의 문자열은 BAD. TCK는 세 값만 허용 |
| `BAD`·`null` 값 | `BAD`이거나 값이 `null`이면 값 없이 `BAD`로 나간다. BAD로 **바뀔 때마다** 장치 오류 수가 1 오른다 |
| `ts` | 수집 시각, UTC 밀리초. 설비·서버가 준 시각(예: OPC UA SourceTimestamp, LNS 수신 시각)이 있으면 넣는다. `0`이면 호스트가 그 주기의 현재 시각을 넣는다 |
| 변경분 | 값이나 품질이 바뀐 태그만 raw로 나간다. **시각만 바뀐 것은 나가지 않는다.** 재연결하면 다시 전부 나간다 |
| 선언 안 한 태그 | `describe()`에 없는 태그의 샘플은 버린다 (TCK는 실패) |
| 구독형 여러 값 | 한 주기 안에 같은 태그가 여러 번 오면 차례로 판정하고 바뀐 것은 모두 한 raw 메시지에 들어간다 |

### 3.6 `describe()` 규칙

| 규칙 | 수준 |
|---|---|
| 설정의 태그(`ctx.tags()`)를 **모두** 포함한다 (빠지면 T5 실패, 호스트는 빠진 태그의 값을 버린다) | MUST |
| 연결 상태와 무관하게 같은 목록을 돌려준다. TCK는 `connect()` **전에**, 호스트는 **후에** 부른다 | MUST |
| `type`은 보통 설정의 `type`을 그대로 쓴다 (`demo`처럼) | SHOULD |
| `type`은 계약 TagType 이름이다: `Boolean`, `Int32`, `Int64`, `Float`, `Double`, `String` (+별칭 `Int16`·`Int`·`DINT`→Int32, `Real`→Float, `LReal`→Double, `bool`). `UInt16`(→Int32)·`UInt32`·`UInt64`(→Int64)는 `describe()`에서만 받는다 — 엣지 설정의 태그 `type`으로는 계약 검사가 거부한다 | MUST |
| 드라이버가 스스로 만드는 태그를 더할 수 있다 (예: `lora`의 `rssi`·`snr`·`battery`). 이름은 `^[a-z0-9_]+(/[a-z0-9_]+)*$`를 따르고, 같은 이름이 설정에 있으면 더하지 않는다 | SHOULD |

### 3.7 `DriverContext`와 `Params`

| 메서드 | 값 |
|---|---|
| `deviceId()` | 장치 ID (`^[A-Z0-9-]{1,32}$`) |
| `endpoint()` | 접속 주소 1개. 형식은 드라이버가 정하고 스키마로 검사한다. 없으면 `null` |
| `scanIntervalMs()` | 수집 주기. 설정에 없으면 1000, 100 미만이면 100. 섀도로 바뀌면 드라이버를 새 값으로 다시 만든다 |
| `params()` | 장치 `params` 사본 (수정 불가 `Map`). 값은 YAML이 읽은 JDK 형식(`String`, `Integer`, `Long`, `Double`, `Boolean`, `List`, `Map`) |
| `tags()` | `TagConfig` 목록 (수정 불가). `addr`은 태그 주소 1개(표기는 드라이버가 정함), `params`는 태그별 값(없으면 빈 맵) |
| `workDir()` | 드라이버가 쓸 수 있는 유일한 경로. `/tmp/iiot-driver/{deviceId}` (tmpfs, 재시작하면 사라진다). 호스트가 미리 만든다 |
| `log()` | 로거 이름 `driver.{connector}`, 장치 ID를 앞에 붙인다. 수준은 섀도 `logLevel`로 바뀐다 (기본 info) |

- 명령 영역(`command`)은 드라이버에 넘어오지 않는다.
- 팩 안 라이브러리(Milo, j2mod 등)의 slf4j 로그는 격리 때문에 호스트 로거에 닿지 않는다. 드라이버가 남길 로그는 `ctx.log()`로 낸다 (SHOULD).

`Params` (형식이 틀리거나 필수 값이 없으면 `DriverException("config", "params.{key} …")`):

| 메서드 | 동작 |
|---|---|
| `string(p, key, def)` | 없으면 `def`, 있으면 `String.valueOf` |
| `requiredString(p, key)` | 없거나 빈 문자열이면 예외 |
| `integer(p, key, def)` | `Number`면 `intValue()`, 문자열이면 파싱, 실패하면 예외 |
| `number(p, key, def)` | `Double`로. 규칙은 `integer`와 같다 |
| `bool(p, key, def)` | `Boolean`이면 그대로, 아니면 `Boolean.parseBoolean` (예외 없음) |

---

## ④ 설정 정규형과 `connector.schema.json`

### 4.1 장치 정규형 (계약 2.0, `apiVersion: iiot/v2`)

계약이 아는 장치 필드는 모든 프로토콜에 공통인 것뿐이다. **프로토콜 고유 값은 태그 `addr`(주소 1개)와 `params`(나머지)로만** 쓴다.

```yaml
devices:
  - deviceId: PLC-07                 # 계약: ^[A-Z0-9-]{1,32}$, 엣지 안에서 유일
    connector: modbus                # 계약: drivers[].name 중 하나
    endpoint: tcp://10.0.0.2:502     # 공통, 형식은 팩 스키마
    scanIntervalMs: 1000             # 공통, 계약: 100 이상
    params: { unitId: 1 }            # 팩 고유 (팩 스키마)
    tags:
      - tag: weld/current            # 계약: ^[a-z0-9_]+(/[a-z0-9_]+)*$, 장치 안에서 유일
        type: Float                  # 계약: TagType (3.6)
        engUnit: A
        addr: "100"                  # 팩 고유 표기 (팩 스키마)
        params: { words: 2 }         # 팩 고유 (팩 스키마)
    command: { … }                   # 명령 링크 몫. 수집 드라이버 스키마 검사에서 빠진다
```

- 장치·태그에 계약에 없는 키(`nodeId`, `address`, `words`, `host` 같은 1.x 필드 포함)가 있으면 계약 구조 검사가 거부한다. 1.x 필드는 오류 문구에 옮길 곳(`addr`, `params.words` 등)이 나온다.
- 수집 호스트도 같은 구조 검사로 커넥터 파일을 읽고, 어긋난 파일은 건너뛰고 경고한다. 팩 스키마 검사는 호스트가 아니라 아래 검사 지점이 한다.

### 4.2 스키마가 검사하는 객체와 검사 지점

수집 드라이버 스키마는 **장치 1대 객체 전체**를 검사한다: `deviceId`, `connector`, `endpoint`, `scanIntervalMs`, `params`, `tags[]`(`tag`, `type`, `engUnit`, `addr`, `params`).
`command`는 빼고, 값이 없는(null) 필드도 빼고 넘긴다.

| 지점 | 검사 | 실패하면 |
|---|---|---|
| `driver-tck` TS | 스키마 있음 + 프로파일 v1 + `src/tck/device.yaml`이 계약 검사와 스키마를 통과 | `TCK RESULT: FAIL` |
| `driver-pack.gradle.kts` `driverStage`, `pack.sh` | 스키마 파일 있음 | 포장 거부 |
| `bundlectl push-driver` | 스키마 있음 + 프로파일 v1 (+`driver.yaml` 검사) | 게시 거부 |
| 사이트 콘솔 (검증·게시) | `EdgeConfigValidator.check(yaml, edge, catalog)`, catalog = 미러 팩의 스키마 | 게시 거부, 장치·경로별 오류 표시 |
| C15 동기화 | 팩을 푼 뒤 Go 검증기(`internal/connschema`, Java와 같은 시험 벡터) | 종료 20 |

### 4.3 커넥터 스키마 프로파일 v1 키워드

정의: `shared/spec00-contract/schemas/connector-schema-profile-v1.md`, 검증기 `com.myiot.contracts.connector.ConnectorSchema`(Java)와 `internal/connschema`(Go). JSON Schema 2020-12의 아래 부분집합만 쓴다.

| 키워드 | 규칙 |
|---|---|
| `type` | 문자열 또는 배열. `object`, `array`, `string`, `integer`(소수부 0인 수 포함), `number`, `boolean`, `null` |
| `properties`, `required` | `required` 위반은 값이 없거나 null일 때 |
| `additionalProperties` | **불리언만**. `false`면 `properties`에 없는 키를 거부 |
| `enum`, `const` | 수는 값으로 비교 (`1` = `1.0`) |
| `pattern` | **부분 일치**. `^`·`$`로 고정한다. Java·Go 공통 문법만 (문자 클래스, 수량자, `^ $ | ( )`). 역참조·전후방 탐색 금지 |
| `minimum`, `maximum` | 포함 경계 |
| `minLength`, `maxLength` | 코드 포인트 수 |
| `items`, `minItems`, `maxItems` | `items`는 스키마 하나 (튜플 형식 없음) |
| `anyOf`, `oneOf`, `not` | 실패는 그 키워드가 걸린 객체 경로에 하나만 낸다 |
| 무시 (주석) | `$schema`, `$id`, `title`, `description`, `examples`, `default`, `$comment` |
| **그 밖 전부** | `$ref`, `$defs`, `if`/`then`/`else`, `format`, `dependentRequired`, `patternProperties`, `exclusiveMinimum` 등을 쓰면 **스키마 자체를 거부**한다 |

오류 경로 형식: `devices[PLC-07].tags[weld/current].addr: does not match ^[0-9]+$` (배열 원소는 `tag` 또는 `deviceId`, 없으면 번호).

### 4.4 작성 예

`modbus` 공식 팩의 스키마(`R/drivers/modbus/src/driver/schema/connector.schema.json`)를 줄여 옮긴다. "`endpoint` 또는 `params.host` 중 하나는 있어야 한다"를 `anyOf`로 쓴 예다.

```json
{
  "$schema": "https://json-schema.org/draft/2020-12/schema",
  "$id": "urn:iiot:edge-driver:modbus:connector:2",
  "type": "object",
  "required": ["deviceId", "connector", "tags"],
  "additionalProperties": false,
  "anyOf": [
    { "required": ["endpoint"] },
    { "required": ["params"], "properties": { "params": { "required": ["host"] } } }
  ],
  "properties": {
    "deviceId": { "type": "string" },
    "connector": { "const": "modbus" },
    "endpoint": { "type": "string", "pattern": "^tcp://[^/:]+(:[0-9]{1,5})?$" },
    "scanIntervalMs": { "type": "integer", "minimum": 100, "maximum": 3600000 },
    "params": {
      "type": "object",
      "additionalProperties": false,
      "properties": {
        "host": { "type": "string", "minLength": 1 },
        "port": { "type": "integer", "minimum": 1, "maximum": 65535 },
        "unitId": { "type": "integer", "minimum": 0, "maximum": 255 }
      }
    },
    "tags": {
      "type": "array",
      "minItems": 1,
      "items": {
        "type": "object",
        "required": ["tag", "type", "addr"],
        "additionalProperties": false,
        "properties": {
          "tag": { "type": "string" },
          "type": { "type": "string" },
          "engUnit": { "type": "string" },
          "addr": { "type": "string", "pattern": "^[0-9]+$", "maxLength": 5 },
          "params": {
            "type": "object",
            "additionalProperties": false,
            "properties": { "words": { "type": "integer", "minimum": 1, "maximum": 8 } }
          }
        }
      }
    }
  }
}
```

| 작성 원칙 | 수준 |
|---|---|
| 장치·`params`·태그·태그 `params`를 `additionalProperties: false`로 닫는다 (오타를 게시 전에 잡는다). 공식 팩 4종이 모두 그렇게 한다 | SHOULD |
| `connector`는 `const: "{name}"` | SHOULD |
| 드라이버 코드가 필수로 읽는 값은 스키마에서도 `required`로 둔다 (설정 오류를 엣지가 아니라 콘솔에서 잡는다) | SHOULD |
| `src/tck/device.yaml`은 이 스키마를 통과하는 대표 장치로 쓴다. 닿지 않는 주소를 쓰면 TCK는 `connect()`가 `DriverException`으로 끝나는지만 본다 (공식 팩 방식) | MUST (TS) |

### 4.5 자주 하는 실수

| 실수 | 결과 | 고치기 |
|---|---|---|
| 최상위에 `additionalProperties: false`를 걸고 `deviceId`·`connector`·`scanIntervalMs`·`tags`를 `properties`에 안 적음 | 모든 장치가 거부된다 | 공통 키 6개(`deviceId`, `connector`, `endpoint`, `scanIntervalMs`, `params`, `tags`)를 모두 적는다 |
| 태그 `items`에 `type`·`engUnit`을 안 적고 닫음 | 모든 태그 거부 | `tag`, `type`, `engUnit`, `addr`, `params`를 적는다 |
| `properties`에 `command`를 적음 | 효과 없음 (검사 전에 빠진다) | 지운다. 명령 쪽은 명령 링크 스키마 몫 |
| `$defs`/`$ref`로 공통 정의 재사용 | TS 실패, 게시 거부 | 펼쳐 쓴다 |
| `additionalProperties: { "type": "string" }` | 프로파일 위반 | 불리언만 쓴다 |
| `format: "ipv4"`, `exclusiveMinimum` | 프로파일 위반 | `pattern`, `minimum`으로 바꾼다 |
| `pattern: "[0-9]+"` (고정 안 함) | `"12a"`도 통과 (부분 일치) | `^[0-9]+$` |
| 전후방 탐색 `(?=…)`, 역참조 `\1` | Java와 Go 결과가 달라진다 (Go는 지원 안 함) | 쓰지 않는다 |
| 숫자 같은 `addr`를 따옴표 없이 `addr: 100` | 검사기·도구에 따라 수로 읽혀 `type: string`에 걸릴 수 있다 | `addr: "100"` (공식 예시처럼) |
| 1.x 필드(`nodeId`, `address`, `host`)를 장치·태그에 직접 씀 | 계약 구조 검사 실패 | `addr`, `params.host`로 옮긴다 |
| 엣지 설정 태그 `type: UInt16` | 계약 검사 `unknown type` | 설정에는 `Int32` 등을 쓴다 (3.6) |

---

## ⑤ 금지 API와 컨테이너 제약

### 5.1 금지 API (driver-tck T9 바이트코드 검사)

`BytecodeScanner`가 클래스 파일 상수 풀의 클래스·메서드 참조를 본다. **드라이버 자신의 jar**(서비스 파일을 가진 jar)에서 나오면 FAIL, **의존 jar**에서 나오면 WARN(SBOM 검수로 넘김)이다.

| 규칙 이름 | 찾는 참조 |
|---|---|
| `process` | `java.lang.ProcessBuilder`, `Runtime.exec` |
| `native` | `System.load`·`loadLibrary`, `Runtime.load`·`loadLibrary` |
| `server-socket` | `ServerSocket`, `SSLServerSocket`, `ServerSocketFactory`, `ServerSocketChannel`, `AsynchronousServerSocketChannel` |
| `exit` | `System.exit`, `Runtime.exit`·`halt` |
| `set-accessible` | `AccessibleObject`·`Field`·`Method`·`Constructor`·`Executable`의 `setAccessible`·`trySetAccessible` |
| `unsafe` | `sun.misc.Unsafe`, `jdk.internal.misc.Unsafe` |

그 밖의 규칙 (TCK가 같이 보는 것):

| 규칙 | 검사 | 수준 |
|---|---|---|
| 쓰기 메서드 흔적: 드라이버 클래스(상위 포함)에 public `write(…)`·`heartbeat(…)`가 있으면 안 된다 | T7 | MUST |
| 호스트 라이브러리(Jackson, slf4j, Spring, 계약 클래스, edge-common)는 보이지 않는다. 필요한 라이브러리는 팩 `lib/`에 넣는다 (`lora`는 Jackson을 넣는다) | T4, 실행 때 `NoClassDefFoundError` | MUST |
| 팩에 SPI 클래스(`iiot-collector-spi-*.jar`)를 넣지 않는다 | T2, `pack.sh` | MUST |
| 네이티브 라이브러리(JNI)를 품은 의존 jar를 넣지 않는다 (예: `modbus`는 j2mod에서 jSerialComm을 뺐다) | 검수 | SHOULD (사양), `native: true`는 거부 |
| 지정 경로(`workDir`) 밖에 파일을 쓰지 않는다 | 검사 없음 — 읽기 전용 루트가 막는다 | MUST |

- 문자열로 클래스 이름을 만들어 리플렉션으로 부르는 우회는 찾지 못한다. 컨테이너 설정이 2차 방어다.
- Java 21에는 jar 단위 권한 제한 수단이 없다. 격리는 컨테이너 경계와 검수에 의존한다.

### 5.2 컨테이너 제약 (공통 번들 `R/bundle/config/driver-service.tmpl.yaml`, R12)

드라이버 서비스는 공통 번들의 템플릿으로만 만든다. 드라이버가 정할 수 있는 것은 `driver.yaml`의 `resources`(와 `egress` 선언)뿐이다.

| 항목 | 값 | 드라이버에 주는 뜻 |
|---|---|---|
| 이미지 | 번들이 다이제스트로 고정한 `iiot/collector-host` (JRE 21) | 드라이버는 jar만 낸다 |
| 루트 파일시스템 | `read_only: true` | 쓰기는 `/tmp`(tmpfs)만. `ctx.workDir()`을 쓴다. 메모리 한도에 포함되고 재시작하면 사라진다 |
| 사용자 | `user: "1001:1001"` (비-root) | 1024 미만 포트 바인드 불가, 장치 파일 접근 없음 |
| 마운트 | 팩 디렉터리 `/opt/iiot/driver`(ro), 커넥터 설정(ro), 로컬 버스 비밀번호 파일(ro) | 그 밖은 없다 |
| 네트워크 | `edge-internal` + `edge-ot-{name}`. 상위망(DMZ·업링크)에는 붙지 않는다. `ports:` 없음 | 설비망으로 나가는 접속만 |
| 자원 | `cpus`·`mem_limit` = `driver.yaml` `resources` (C15 기본 0.5 / 512m, 상한 1.0 / 1g) | JVM 힙은 메모리 한도 안에서 잡힌다 |
| 로컬 버스 | 계정 `c01-{name}`(엣지마다 다른 비밀번호), 자기 장치의 `raw`·`birth`·`conn` 쓰기만 (구독 없음). 컨테이너가 멈출 때 호스트가 장치마다 `conn(false, "collector stopped")`를 내고, 강제 종료면 C05가 15초 안에 대신 낸다 | 드라이버는 버스를 직접 쓰지 않는다. `close()`를 빨리 끝낸다 (종료 훅이 기다린다) |
| 헬스체크 | 호스트의 `/actuator/health` (버스 접속 + 장치 루프 기동) | 장치가 연결되지 않아도 헬스는 통과한다 |
| 로그 | `json-file`, 10MB × 3 | 로그를 너무 많이 내지 않는다 |
| egress | `driver.yaml` `egress`에 나가는 포트를 선언한다 | **(작업 중)** 장치 주소 ∩ `egress`로 묶는 DOCKER-USER 규칙은 C15에 아직 없다. 지금은 선언·검사(형식)만 한다 |

---

## ⑥ `driver.yaml` 참조

```yaml
apiVersion: iiot/v2
kind: EdgeDriver
name: acme
version: 0.1.0
spiVersion: "2"
minHostVer: 3.0.0
maker: ACME 자동화 (벤더)
mode: poll
egress:
  - { proto: tcp, port: 502 }
resources: { cpus: "0.5", memory: 512m }
native: false
review: { id: DRV-2027-0042, reviewers: 1 }
```

검사기는 Java `DriverManifestValidator`(수집 호스트·driver-tck·콘솔)와 Go `internal/driverpack`(C15·`bundlectl`)가 같은 규칙·문구를 쓴다. 스키마 사본: `shared/spec00-contract/schemas/driver-manifest.schema.json`.

| 필드 | 필수 | 규칙 | 비고 |
|---|---|---|---|
| `apiVersion` | 예 | `iiot/v2` | |
| `kind` | 예 | `EdgeDriver` | 명령 링크는 `EdgeCommandLink` (다른 팩 종류) |
| `name` | 예 | `^[a-z][a-z0-9]{1,15}$` | 팩토리 `name()`, 장치 `connector`, 서비스 `collector-{name}`, 저장소 `iiot/edge-driver/{name}`, 버스 계정 `c01-{name}`이 모두 이 값 |
| `version` | 예 | semver (`1.2.3`, `1.2.3-rc.1`) | 게시하면 그 버전 태그는 바꿀 수 없다 (같은 내용이 아니면 `push-driver` 거부) |
| `spiVersion` | 예 | `"2"` (따옴표) | 호스트 3.0.0은 2만 올린다 |
| `minHostVer` | 아니오 | semver. 번들의 `collectorHost.version`(지금 3.0.0) 이하 | 없으면 검사하지 않는다. `3.0.0`을 쓴다 (SHOULD) |
| `maker` | 아니오 | 문자열 | 표시용 |
| `mode` | 예 | `poll` 또는 `subscribe` | `mode()`와 같아야 한다 (T5) |
| `egress` | 아니오 | `[{proto: tcp|udp, port: 1–65535}]` | 나가는 목적지 포트. 강제는 (작업 중) |
| `resources.cpus` | 아니오 | 문자열 수, ≤ 1.0 | 없으면 C15가 `0.5` |
| `resources.memory` | 아니오 | `512m`, `1g`, `768M`, `1024k`, 바이트 수. ≤ 1g | 없으면 C15가 `512m` |
| `native` | 아니오 | `false`만 | `true`면 거부 |
| `review.id` | 예 | 빈 문자열 아님 | 검수 번호 (⑦). 공식 팩은 `DRV-2027-0001` 형식 |
| `review.reviewers` | 예 | 정수 ≥ 1 | 코드 리뷰 인원. 명령 링크는 ≥ 2 |

| 그 밖의 제한 | 내용 |
|---|---|
| 없앤 키 | `capabilities`, `review.level` — driver-tck T1과 `pack.sh`가 거부한다 (수집 호스트·C15 검사기는 모르는 키를 무시한다) |
| 모르는 키 | 검사기가 무시한다. 쓰지 않는다 (SHOULD) |
| 팩 크기 | C15·`verify-driver`가 받는 팩은 128MiB 이하 |
| 팩 구성 | 루트에 `driver.yaml`, `lib/*.jar`(1개 이상, 서비스 파일을 가진 드라이버 jar 포함), `schema/connector.schema.json`(필수), `sbom.cdx.json`(없으면 T2 경고, 검수에 필수) |

---

## ⑦ 포장·서명·게시·검수

### 7.1 포장

| 방법 | 명령 | 결과 |
|---|---|---|
| Gradle (권장) | 모듈 `build.gradle.kts`에 `apply(from = rootProject.file("driver-sdk/driver-pack.gradle.kts"))` 후 `driverPack`, `driverTck` | `build/driver/driver.tar.gz`, `pack/`, `tck-report.txt`. 의존 jar는 `runtimeClasspath`에서, SBOM은 이름·버전·SHA-256 |
| Gradle 없이 | `R/driver-sdk/pack.sh --manifest driver.yaml --lib <jar 디렉터리> --schema connector.schema.json [--sbom f] [--out driver.tar.gz]` | 같은 형식. `apiVersion`·`spiVersion`·`capabilities`·`name`·`native`·SPI jar 포함 여부를 본다 |
| TCK만 따로 | 풀린 팩에 대해 `gradle :driver-sdk:driver-tck:run --args="--driver-dir <풀린 팩> --device device.yaml [--report f] [--host-ver 3.0.0]"` (② 2단계와 같은 `docker run`으로) | FAIL이 있으면 종료 1 |

- `pack.sh`의 SBOM은 jar 이름과 해시뿐이다. 실제 검수용 SBOM(라이선스·취약점 도구 결과)이 있으면 `--sbom`으로 넘긴다 (SHOULD).

### 7.2 제출과 검수 (사양 B05 (7), 아키텍처 §6.5.1)

| 단계 | 주체 | 내용 |
|---|---|---|
| 제작 | 플랫폼·과제 조직·벤더 | SDK로 jar 작성, driver-tck PASS |
| 제출 | 제작 조직 | jar 또는 소스, `driver.yaml`, SBOM, `driver-tck` 결과(`tck-report.txt`) |
| 자동 검사 | 플랫폼 | 적합성 시험(driver-tck 재실행), 금지 API, 취약점, 라이선스 |
| 수동 검수 | 플랫폼 | 1인 코드 리뷰 (`review.reviewers: 1` 이상) |
| 기록 | 플랫폼 | 검수자·일시·다이제스트를 드라이버 저장소에 남기고 `review.id`로 잇는다. **(작업 중)** 기록을 남기는 도구는 저장소에 없다. 지금은 `review.id`가 `iiot-agent driver ls`·콘솔 D11에 보이는 것까지다 |

- 쓰기가 필요한 코드는 수집 드라이버로 검수하지 않는다. 명령 링크 팩(소스 필수, 2인 리뷰, 핸드셰이크 5종)으로 낸다 → [명령 링크 개발 안내서](cmdlink-developer-guide.md).

### 7.3 서명·게시

| 규칙 | 수준 |
|---|---|
| 제작 조직은 서명 키를 갖지 않는다. 검수를 통과한 팩만 플랫폼 조직 CI가 서명한다 | MUST |
| 서명 키는 **드라이버 서명 키** `driver-sign-{연도}`이고 번들 키(cosign)와 따로 둔다. 공개키는 공통 번들 `trust/driver-sign-*.pub`(최대 2개)로 엣지에 간다 | MUST |
| 번들 키로 서명했거나 무서명인 팩은 엣지가 풀지 않고(종료 20), 콘솔 D11에 "서명 없음"으로 보인다 | — |

```bash
# 플랫폼 CI (운영 키 경로는 CI 비밀 저장소)
bundlectl push-driver --file driver.tar.gz --registry <그룹 Harbor> --key driver-sign-2027.key --ring ring-5
bundlectl verify-driver --ref <그룹 Harbor>/iiot/edge-driver/acme:0.1.0 --pub driver-sign-2027.pub --host-ver 3.0.0
```

| `bundlectl` 동작 | 내용 |
|---|---|
| `push-driver` | `driver.yaml` 검사 + 스키마 프로파일 검사 → `iiot/edge-driver/{name}:{version}`으로 올림(artifactType `application/vnd.iiot.edge.driver.v1`) → `sha256-<hex>.sig` 서명 → `--ring`이면 ring 태그를 이 다이제스트로 옮김. `--no-validate`·`--no-sign`은 시험용 |
| `verify-driver` | 서명(드라이버 키), 종류(저장소·artifactType·layer·`driver.yaml`/`cmdlink.yaml`), `driver.yaml`(`--host-ver` 기준 `minHostVer`), 스키마 |
| 공식 팩 | `R/bundle/ci/build-bundle.sh drivers`가 공식 4종을 같은 방법으로 올린다 (`DRIVER_KEY`, `RING`, `REGISTRY` 환경변수) |

### 7.4 링과 반영

| 단계 | 주체 | 내용 |
|---|---|---|
| 링 이동 | 플랫폼 | `ring-5` → `ring-25` → `ring-100`. 같은 팩으로 `push-driver --ring ring-25`를 다시 부르면 version 태그는 그대로 두고 ring 태그만 옮긴다 |
| 미러 | 사이트 | 그룹 Harbor → 사이트 미러 복제 |
| 선택 | 사이트 운영자 | 콘솔 D11에서 카탈로그 확인(`iiot-site edge driver list|show`), 엣지 설정의 `drivers`에 추가하고 장치 `connector`를 지정해 게시 (D4 편집기 또는 `iiot-site edge config put` → `iiot-site edge publish`). `drivers[].version`을 쓰면 그 버전, 비우면 엣지 ring 태그 |
| 반영 | C15 | 다음 동기화(자동 5분 또는 `iiot-agent sync`): 서명 → `driver.yaml`(이름 일치, spiVersion, `minHostVer`, 자원, native) → 거부 목록(`config/driver-denylist.yaml`) → 스키마 → `/opt/iiot/drivers/{name}/{digest}`에 풀기 → `collector-{name}`만 생성·재생성 |
| 헬스 게이트 | C15 | 바뀐 드라이버 서비스만 실패하면 그 드라이버만 직전 다이제스트로 되돌린다 (종료 21, `lastApply.result=partial`). 수동: `iiot-agent driver rollback NAME` |

---

## ⑧ 시뮬레이터에 프로토콜 서버 넣기

새 프로토콜 드라이버를 장비 없이 시험하려면 스펙 01 장비 시뮬레이터에 그 프로토콜의 서버를 넣는다. 자세한 내용은 [시뮬레이터 README §11](../../l1-equipment/spec01-equipment-simulator/README.md)을 본다.

| 항목 | 요약 |
|---|---|
| SPI | `com.myiot.sim.protocol`. `ProtocolServerFactory`(`name()`, `create(ProtocolContext)`, `defaultPort()`), `ProtocolServer`(`start()`, `close()`, `isRunning()`, `clients()`, `endpoint()`) |
| 컨텍스트 | `ProtocolContext`: 가상 PLC 태그 읽기(`plc().read(name)` → 값·품질·시각), 명령 영역 어댑터, 포트·`params`, 장애(`faults()`) |
| 등록 | `META-INF/services/com.myiot.sim.protocol.ProtocolServerFactory`. 소스 안에 넣고 이미지를 다시 빌드하거나, 플러그인 jar를 컨테이너 `/opt/sim/plugins`에 붙인다(`LOADER_PATH`) |
| 설정 | PLC의 `protocol: [opcua, modbus, acme]`, 포트는 `params.acme.port` |
| 장애 | `/api/faults`의 `slow`·`noResponse`는 서버가 `ctx.faults().delayResponse()`·`dropResponse()`로 반영. `disconnect`·품질·시각 장애는 공통부가 처리 |
| 예제 | `protocol/demo/DemoTextServer` (한 줄 텍스트 프로토콜) |
| 시험 | `ProtocolServerSpiTest`를 본떠 단위 시험, 기존 시나리오 7종 재통과 |

- 수집 드라이버 시험에는 태그 읽기만 있으면 된다. 명령 영역 쓰기(핸드셰이크 5종)는 명령 링크 시험의 몫이다.
- 엣지 쌍(`integration/edges.sh up`)의 설비 호스트는 이 시뮬레이터 이미지를 쓴다. 새 프로토콜 서버를 넣은 이미지(`IIOT_SIM_IMAGE`)와 시뮬레이터 설정(`--sim-config`)으로 쌍을 띄우면 실제 설비망 경로로 드라이버를 시험할 수 있다.

---

## ⑨ 문제 해결

### 9.1 driver-tck 실패 유형

보고서 형식: `PASS|WARN|FAIL  {ID} {내용}`, 마지막 줄 `TCK RESULT: PASS|FAIL (fail N, warn M)`. FAIL이 하나라도 있으면 종료 1이고 `test`·`build-bundle.sh build`가 멈춘다.

| ID | 보는 것 | 흔한 메시지 | 고치기 |
|---|---|---|---|
| T1 | `driver.yaml` (⑥) | `apiVersion must be iiot/v2`, `spiVersion 1 not supported (want 2)`, `name invalid`, `mode must be poll|subscribe`, `review.reviewers must be >= 1`, `minHostVer … > collector-host 3.0.0`, `capabilities is removed in iiot/v2` | 필드를 고친다. `spiVersion: "2"`는 따옴표 |
| TS | 스키마·예시 장치 (④) | `schema/connector.schema.json missing`, `keyword '$defs' is not in profile v1`, `example device config missing`, `example device: devices[X].tags[y].addr: does not match …`, `devices[X].tags[y].nodeId: field nodeId is not allowed in iiot/v2; use addr`, `…: unknown field (driver-specific values go in params)` | 스키마를 프로파일 안으로, `src/tck/device.yaml`을 정규형·스키마에 맞게 |
| T2 | `lib/` | `contains SPI classes`, `sbom.cdx.json missing`(경고) | SPI를 `compileOnly`로, SBOM 포함 |
| T3 | 팩토리 | `no jar registers META-INF/services/…`, `no CollectorDriverFactory named 'acme' (found [demo])`, `more than one …`, `spiVersion() = 1` | 서비스 파일 경로·내용, `name()`, `SPI_VERSION` |
| T4 | 격리 | `host class visible to driver: …` | 보통 호스트 쪽 문제. 드라이버 패키지를 `com.myiot.edge.spi`에 두지 않았는지 확인 |
| T5 | `create`·`describe`·`mode` | `create() threw …`, `describe() misses configured tags [...]`, `invalid type …`, `mode() = POLL but driver.yaml says subscribe` | 3.3·3.6 |
| T6 | `connect`·`poll`/`subscribe` | `connect() did not return within 30s`, `connect() must fail with DriverException, threw …`, `sample for undeclared tag`, `invalid quality`, `value … must be Number, Boolean or String`, `health() returned null` | 시간 제한, 예외 형식, 샘플 형식 (3.5). `poll() DriverException`은 경고 |
| T7 | 읽기 전용 | `collector drivers are read-only (B16-5); remove [X.write(1)]` | `write`·`heartbeat` 메서드를 지운다. 쓰기는 명령 링크로 |
| T8 | `close` | `close() threw …`, `threads left after close(): [...]` (non-daemon은 실패), `daemon threads left …`(경고) | 실행기 `shutdownNow()`, 라이브러리 클라이언트 종료, 스레드에 이름을 붙여 찾는다 |
| T9 | 금지 API (5.1) | `forbidden API in iiot-driver-acme.jar: … (process)` | 그 코드를 없앤다. 의존 jar 경고는 검수 때 SBOM과 함께 본다 |

- 공식 팩도 의존 jar 금지 API 참조(Netty 등)와 라이브러리 공용 데몬 스레드로 경고가 1–2개 있다. 경고는 실패가 아니다.

### 9.2 엣지에서 보는 곳

| 보는 것 | 명령·경로 |
|---|---|
| 설치된 드라이버 | `iiot-agent driver ls [--json]` — 이름, 버전, 다이제스트(로컬 설치는 표시), 검수(`review.id`·인원), 컨테이너 상태 |
| 드라이버 하나 | `iiot-agent driver show NAME` — 서명 검증 결과(지금 레지스트리 기준), 물린 장치, 직전 다이제스트, `driver.yaml` 원문 |
| 드라이버 로그 | `iiot-agent logs collector-NAME [-f] [--tail N]`. 줄 머리 `driver.{name}` 다음에 장치 ID. 호스트 오류는 `{deviceId} error: {사유}` |
| 동기화 결과 | `iiot-agent sync` 출력(단계·변경 요약), 종료 코드 20(팩 서명·`driver.yaml`·거부 목록·`minHostVer`·스키마 실패), 21(헬스 게이트, 드라이버만이면 그 드라이버만 롤백), 22(롤백 불가) |
| 에이전트 상태 파일 | `/var/lib/iiot/agent/state.json`: `rejectedDrivers`(풀지 않은 팩과 사유), `failedDrivers`, `drivers`(적용 다이제스트), `lastApply` |
| 엣지 상태 파일 | `/run/iiot/status/edge-status.json` (C05가 5초마다): `collectors[]`의 `service`, `driver`, `driverVer`, `devices[]`(`deviceId`, `connected`, `reason`, `lastCollectTs`, `tags`, `tagsGood`, `ratePerSec`, `errCnt`). `ts`가 15초보다 오래되면 `iiot-agent status`·`ui`가 "상태 정보 지연"으로 표시 |
| 수집 호스트 지표 | 컨테이너 안 `curl -fs localhost:8080/internal/stats`(장치별 상태), `/actuator/prometheus`의 `iiot_collector_errors_total`, `iiot_collector_devices`, `iiot_collector_devices_connected` |
| 개발 PC에서 엣지 쌍 | 위 명령 앞에 `integration/edges.sh exec {엣지 ID} --`. 컨테이너 목록은 `integration/edges.sh ps {엣지 ID}` |

### 9.3 증상별

| 증상 | 원인 | 확인·조치 |
|---|---|---|
| `collector-NAME`이 바로 죽는다 | 기동 검사 실패: `driver.yaml rejected: [...]`, `no CollectorDriverFactory named …`, `driver spiVersion … not supported by collector-host 3.0.0`, `COLLECTOR_DRIVER invalid` | 로그 첫 오류. 헬스 게이트가 직전 버전으로 되돌린다 |
| 컨테이너는 healthy인데 값이 없다 | 그 드라이버 장치가 없다(`no NAME devices in …` 경고), 커넥터 파일이 계약 검사에 걸려 건너뜀(`…: rejected (contract 2.0)`), 태그가 비었다 | 엣지 설정의 `connector`·`tags`, `iiot-agent config show --rendered` |
| `conn=false`가 반복된다 | `connect()`·`poll()` 예외 → 1·2·4…30초 백오프 | `edge-status.json`의 `reason`(= 예외 message), 로그 `error:` 줄. `debug` 수준이면 스택도 찍힌다(섀도 `logLevel`) |
| 값이 안 바뀐다 | 변경분만 나간다. 시각만 바뀐 값은 나가지 않는다 | 의도한 동작. 값·품질 변화를 확인 |
| 일부 태그만 빠진다 | `describe()`에 없음, 샘플 태그 이름 오타 | 호스트 `debug` 로그 `undeclared tag … dropped` |
| 모두 `BAD` | 품질 문자열 오타(그 밖의 값은 BAD), 타입 변환 실패 | 3.5 |
| `NoClassDefFoundError` | 호스트 라이브러리를 쓴다고 가정했다 (격리) | 그 라이브러리를 팩 `lib/`에 넣는다 |
| 게시가 거부된다 (콘솔) | 미러에 팩 없음·서명 없음·ring 태그 없음, 스키마 위반 | `iiot-site edge validate EDGE` (장치·경로별), `iiot-site edge driver show NAME` |
| `driver install` 거부 | 운영 빌드이거나 `--dev` 없음, 팩에 `driver.yaml` 없음(명령 링크 팩이면 `cmdlink install`) | 2단계 5 |

---

## 부록. 관련 파일

| 경로 | 내용 |
|---|---|
| `shared/spec00-contract/iiot-collector-spi/src/main/java/com/myiot/edge/spi/` | SPI 2 원본 |
| `shared/spec00-contract/iiot-contract/src/main/java/com/myiot/contracts/driver/` | `DriverManifest`, `DriverManifestValidator` |
| `shared/spec00-contract/iiot-contract/src/main/java/com/myiot/contracts/connector/ConnectorSchema.java` | 스키마 프로파일 검증기 |
| `shared/spec00-contract/schemas/connector-schema-profile-v1.md`, `driver-manifest.schema.json` | 프로파일 정의, `driver.yaml` 스키마 |
| `R/collector-host/src/main/java/com/myiot/edge/collector/host/` | `HostRuntime`(기동 검사), `DeviceWorker`(수명 주기), `Values`(타입·품질·변경분) |
| `R/edge-common/src/main/java/com/myiot/edge/common/driver/` | `DriverLoader`(격리 로더), `DeviceContext` |
| `R/driver-sdk/` | 예제 `demo`, `driver-tck`, `driver-pack.gradle.kts`, `pack.sh` |
| `R/drivers/{opcua,modbus,lora}/` | 공식 팩 (구독형 OPC UA, 폴링형 Modbus TCP, 구독형 LoRa LNS) |
| `R/bundle/config/driver-service.tmpl.yaml`, `driver-denylist.yaml` | 드라이버 서비스 템플릿, 거부 목록 |
| `l2-edge/host/spec02-deploy-agent/README.md` | `iiot-agent`, `bundlectl` |
| `l35-dmz/spec04-site-stack/README.md` | 콘솔 D11, `iiot-site edge` |
