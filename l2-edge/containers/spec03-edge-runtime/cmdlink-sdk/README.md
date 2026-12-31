# 명령 링크 SDK (B16-4)

C04(`cmd-agent` 3.0.0)가 올리는 **명령 링크** 팩을 만들고 시험하는 도구다. 링크는 PLC 명령 전용 영역(아키텍처 §10.1, +0–+12)의 필드 읽기·쓰기와 태그 재읽기만 한다.
G4 검증·핸드셰이크 순서·시간 초과·재읽기 판정·HB_EDGE 주기·장치별 직렬 실행은 C04가 한다.

안내서: [`docs/guides/cmdlink-developer-guide.md`](../../../../docs/guides/cmdlink-developer-guide.md)

## 디렉터리

| 경로 | 내용 |
|---|---|
| `cmdlink-pack.gradle.kts` | 포장 스크립트. 링크 모듈에서 `apply(from = rootProject.file("cmdlink-sdk/cmdlink-pack.gradle.kts"))`. 작업 `cmdlinkStage`, `cmdlinkPack`, `cmdlinkTck`(`test`에 묶임) |
| `cmdlink-host/` | C04와 TCK가 같이 쓰는 코드: `CommandLinkLoader`(격리 클래스 로더, 부모 = SPI + JDK), `LinkHandshake`(프로토콜 중립 핸드셰이크), `Readback`(재읽기 판정) |
| `cmdlink-tck/` | 적합성 시험 L1–L8 (`CmdlinkTck`), 핸드셰이크 5종(`HandshakeScenarios`), 가짜 PLC(`FakePlc`)와 하네스(`params`·`modbus`·`opcua`), 금지 API 검사(`BytecodeScanner`) |
| `pack.sh` | Gradle 없이 포장 |
| `../cmdlinks/demo` | 예제 링크 (메모리 안 가짜 명령 영역). 새 링크는 이것을 복사해서 시작 |
| `../cmdlinks/opcua`, `../cmdlinks/modbus` | 공식 링크 팩 2.0.0 |

## 팩 모듈 구성

```
src/cmdlink/cmdlink.yaml                  kind: EdgeCommandLink, spiVersion "1", minCmdVer 3.0.0, review {id, reviewers: 2}
src/cmdlink/schema/connector.schema.json  필수 (D-4). {endpoint, base, params, deviceParams}를 검사 (커넥터 스키마 프로파일 v1)
src/tck/command.yaml                      cmdlink-tck 예시 장치 (devices[] 원소, command 포함)
src/main/resources/META-INF/services/com.myiot.edge.cmdlink.CommandLinkFactory
```

- SPI(`com.myiot:iiot-cmdlink-spi:1.0.0`)는 `compileOnly`. 링크 코드는 `com.myiot.edge.cmdlink` 패키지 바로 아래에 두지 않는다.
- 스키마의 `params`는 C04 예약 키 `ackTimeoutMs`·`doneTimeoutMs`·`readbackTolerance`를 허용해야 한다. `deviceParams`는 `additionalProperties: false`로 막지 않는다.

## 명령 요약

호스트에 Gradle이 없다. 저장소 루트에서, 잠금을 잡고 컨테이너로 돌린다.

```bash
# 빌드 + 단위 시험 + cmdlink-tck (보고서가 출력된다)
flock /tmp/iiot-docker.lock docker build --progress=plain \
  -f l2-edge/containers/spec03-edge-runtime/docker/edge-java.Dockerfile --target test --build-arg MODULE=cmdlinks:demo .

# 공식 팩 3종 꺼내기 → <디렉터리>/{opcua,modbus,demo}/cmdlink.tar.gz, pack/, tck-report.txt
flock /tmp/iiot-docker.lock docker build \
  -f l2-edge/containers/spec03-edge-runtime/docker/edge-java.Dockerfile --target cmdlink-packs -o type=local,dest=<디렉터리> .

# Gradle이 있는 곳(컨테이너 등)에서, spec03-edge-runtime 디렉터리 기준 (결과: cmdlinks/{name}/build/cmdlink/)
gradle :cmdlinks:demo:cmdlinkPack   # cmdlink.tar.gz, pack/
gradle :cmdlinks:demo:cmdlinkTck    # tck-report.txt

# Gradle 없이 포장
cmdlink-sdk/pack.sh --manifest cmdlink.yaml --lib <jar 디렉터리> --schema connector.schema.json [--sbom f] [--out cmdlink.tar.gz]
```

| 하네스 (`extra["cmdlinkHarness"]`) | 핸드셰이크 5종(수락·거부·무응답·재읽기 불일치·SEQ 재전송)을 어디에 돌리나 |
|---|---|
| `params` | 링크가 스스로 PLC를 흉내 (`demo`) |
| `modbus`, `opcua` | TCK 안의 가짜 PLC 서버 |
| `none` (기본) | 건너뜀(경고). 검수 전에 시뮬레이터로 돌린다 |

게시(플랫폼 조직 CI, 드라이버 서명 키 D-7):

```bash
bundlectl push-cmdlink --file cmdlink.tar.gz --registry <host> --key driver-sign.key [--ring ring-5]
bundlectl verify-cmdlink --ref <host>/iiot/edge-cmdlink/<name>:<version> --pub driver-sign.pub --cmd-ver 3.0.0
```

개발 엣지 설치: `iiot-agent cmdlink install --file cmdlink.tar.gz --dev` (개발 빌드 전용, 무서명).
