# 수집 드라이버 SDK (B05, B16)

수집 호스트(`collector-host` 3.0.0)가 올리는 **수집 드라이버 팩**을 만드는 도구. 드라이버는 읽기 전용이다 (수집 SPI `"2"`).
로컬 버스 토픽·JSON, 주기·백오프, 변경분 판정, 타입 변환은 호스트가 한다. 드라이버는 프로토콜만 다룬다. PLC 쓰기는 명령 링크 팩(`../cmdlink-sdk`)의 몫이다.

안내서: [`docs/guides/driver-developer-guide.md`](../../../../docs/guides/driver-developer-guide.md) (구조, 빠른 시작, SPI 참조, 스키마 작성법, 금지 API, `driver.yaml`, 게시·검수, 문제 해결).

| 경로 | 내용 |
|---|---|
| `example-driver/` | 예제 폴링형 드라이버 `demo` 2.0.0 (장비 없이 `addr` = `sine`·`counter`·`toggle`). 새 드라이버는 이것을 복사해서 시작 |
| `driver-tck/` | 적합성 시험 `com.myiot.edge.tck.DriverTck` (T1–T9, TS). 수집 호스트와 같은 격리 로더(edge-common `DriverLoader`)로 팩을 올린다 |
| `driver-pack.gradle.kts` | 포장 스크립트. 드라이버 모듈에서 `apply(from = rootProject.file("driver-sdk/driver-pack.gradle.kts"))`. 작업 `driverStage`, `driverPack`, `driverTck`(`test`에 묶임) |
| `pack.sh` | Gradle 없이 포장 (결과 형식은 같다) |
| `../drivers/{opcua,modbus,lora}` | 공식 팩 (실제 예) |
| SPI | `shared/spec00-contract/iiot-collector-spi` (`com.myiot.edge.spi`). 모듈에서는 `compileOnly("com.myiot:iiot-collector-spi:1.0.0")` — 팩에 넣지 않는다 |

## 드라이버 모듈 구성

```
src/main/java/…                                       드라이버 코드 (패키지를 com.myiot.edge.spi 아래에 두지 않는다)
src/main/resources/META-INF/services/com.myiot.edge.spi.CollectorDriverFactory   팩토리 클래스 이름 한 줄
src/driver/driver.yaml                                apiVersion iiot/v2, kind EdgeDriver, spiVersion "2", minHostVer 3.0.0, review {id, reviewers: 1}
src/driver/schema/connector.schema.json               필수 (D-4). 장치 1대(command 제외)를 검사 (커넥터 스키마 프로파일 v1)
src/tck/device.yaml                                   driver-tck 예시 장치 (계약 2.0 devices[] 원소, 스키마 통과 필수)
```

결과: `build/driver/driver.tar.gz`, 풀린 팩 `build/driver/pack/`(`driver.yaml`, `lib/`, `schema/`, `sbom.cdx.json`), `build/driver/tck-report.txt`.

## 명령

모듈은 `../settings.gradle.kts`의 `include` 목록에 있어야 한다. 호스트에 Gradle이 없으므로 컨테이너에서 돌린다 (저장소 루트에서).

```bash
# 포장 + 적합성 시험 (예: demo. 새 드라이버는 :drivers:{name}:…)
docker run --rm -u "$(id -u):$(id -g)" -v iiot-gradle-home:/home/gradle/.gradle -v "$PWD":/src \
  -w /src/l2-edge/containers/spec03-edge-runtime gradle:8.10.2-jdk21 \
  gradle --no-daemon -q :driver-sdk:example-driver:driverPack :driver-sdk:example-driver:driverTck

# 단위 시험 + TCK (이미지 빌드, 결과는 로그)
flock /tmp/iiot-docker.lock docker build -f l2-edge/containers/spec03-edge-runtime/docker/edge-java.Dockerfile --target test \
  --build-arg MODULE=driver-sdk:driver-tck,driver-sdk:example-driver .

# Gradle 없이 포장
l2-edge/containers/spec03-edge-runtime/driver-sdk/pack.sh --manifest driver.yaml --lib <jar 디렉터리> \
  --schema connector.schema.json [--sbom sbom.cdx.json] [--out driver.tar.gz]

# 풀린 팩만 따로 시험 (위 docker run 안에서)
gradle :driver-sdk:driver-tck:run --args="--driver-dir <풀린 팩> --device device.yaml [--report out.txt] [--host-ver 3.0.0]"
```

| driver-tck | 보는 것 |
|---|---|
| T1 | `driver.yaml` (`DriverManifestValidator`), 없앤 키 `capabilities`·`review.level` |
| TS | 스키마 필수·프로파일 v1, 예시 장치가 계약 2.0 검사와 스키마를 통과 |
| T2 | `lib/*.jar`, SPI 미포함, SBOM(없으면 경고) |
| T3 | 팩토리 1개, `name` = `driver.yaml` name, `spiVersion` "2" |
| T4 | 격리 (호스트 라이브러리가 보이지 않음) |
| T5 | `create`·`describe`(설정 태그 전부)·`mode`(= `driver.yaml`) |
| T6 | `connect()` 성공 또는 30초 안 `DriverException`, 성공하면 `poll`/`subscribe` 샘플 형식 |
| T7 | 읽기 전용 (`write`·`heartbeat` 메서드 없음) |
| T8 | `close()` 두 번, 남은 non-daemon 스레드 없음 |
| T9 | 금지 API 바이트코드 검사 (드라이버 jar는 실패, 의존 jar는 경고) |

FAIL이 하나라도 있으면 종료 1. 공식 팩 4종의 팩·TCK 결과는 `bundle/ci/build-bundle.sh build`가 `out/drivers/{name}/`에 만든다.

## 게시

서명·게시는 검수 뒤 플랫폼 조직 CI만 한다 (드라이버 서명 키, 번들 키와 다름):
`bundlectl push-driver --file driver.tar.gz --registry … --key driver-sign-{연도}.key [--ring ring-5]`, `bundlectl verify-driver --ref …/iiot/edge-driver/{name}:{version} --pub driver-sign-{연도}.pub --host-ver 3.0.0`.
개발 빌드 엣지에는 무서명 로컬 설치가 있다: `iiot-agent driver install --file driver.tar.gz --dev`.
