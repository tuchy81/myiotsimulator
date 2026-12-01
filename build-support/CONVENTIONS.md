# 개발 공통 규약 (1차 개발, Docker Compose 환경)

모든 파트(스펙 01–05, 허브 stub)가 따르는 규칙이다. 기준 문서는 `docs/specs-v1.0/`이고, 어긋나면 스펙 00 → 파트 스펙 → 이 문서 순으로 따른다.
이 문서는 스펙이 "운영" 기준으로 적은 것을 Compose 개발 환경에서 무엇으로 대신하는지도 정한다.

## 1. 폴더 구조 (배포 위치 → 스펙 → 모듈)

```
shared/spec00-contract/         스펙 00. 공통 계약 라이브러리 (Gradle 빌드, com.myiot:iiot-contract:1.0.0), schemas/
shared/dev-pki/                 개발용 CA·인증서·서명 키 생성 (out/ 은 git 제외)
l1-equipment/spec01-equipment-simulator/
l2-edge/host/spec02-deploy-agent/           (Go)
l2-edge/containers/spec03-edge-runtime/
l35-dmz/spec04-site-stack/
l4-it/spec05-kafka-area/
l4-it/hub-stubs/                UNS·AAS·수집 stub (2차 범위의 자리 표시)
integration/                    전체를 한 번에 띄우는 compose (통합 담당이 작성)
build-support/docker/           공용 Dockerfile (java, vue)
legacy/                         v0.2 MVP 코드 (참고·재활용 원본. 빌드하지 않는다)
```

- 파트는 자기 디렉터리 안에서만 파일을 만들고 고친다. 다른 파트와 `shared/`, `build-support/`, `integration/`은 읽기만 한다.
- 계약 라이브러리에 빠진 것이 있으면 자기 모듈 안에 두고 최종 보고에 "계약에 올릴 후보"로 적는다. 직접 고치지 않는다.
- `legacy/`의 코드는 복사해서 고쳐 쓴다 (원본은 그대로 둔다).
- git commit, push는 하지 않는다.

## 2. 빌드

### Java (21, Spring Boot 3.3.5)

- 파트마다 독립된 Gradle 빌드다. 파트 루트의 `settings.gradle.kts`가 `includeBuild(".../shared/spec00-contract")`로 계약 라이브러리를 끌어온다. 새 모듈은 자기 `settings.gradle.kts`의 `include(...)`에 추가한다.
- 의존성 표기: `implementation("com.myiot:iiot-contract:1.0.0")`. 패키지는 `com.myiot.contracts.*`.
- 호스트에 Gradle이 없다. 빌드와 테스트는 컨테이너에서 한다 (컨텍스트는 저장소 루트):

```bash
docker build -f build-support/docker/java.Dockerfile --target test \
  --build-arg SPEC_DIR=l35-dmz/spec04-site-stack --build-arg MODULE=bridge .
```

- compose의 `build:`는 `context: <저장소 루트>`, `dockerfile: build-support/docker/java.Dockerfile`, `target: runtime`, `args: { SPEC_DIR, MODULE }`. 하위 경로 모듈은 `console:api`처럼 쓴다.
- 특별한 이미지가 필요하면 파트 안에 자체 Dockerfile을 둔다 (컨텍스트는 저장소 루트로 통일).

### 화면 (Vue 3)

- Vue 3 + TypeScript + Vite + vue-router + pinia + Element Plus, 패키지 관리는 npm. 화면 문구는 한국어.
- API는 상대 경로 `/api/...`로 부른다. 공용 `build-support/docker/vue.Dockerfile`(nginx, `/api/` → `API_UPSTREAM`)로 이미지화한다.
- 스펙 01 시뮬레이터처럼 "이미지 1개"가 요구되면 Vue 빌드 결과를 Spring Boot static에 넣는 자체 Dockerfile을 쓴다.

### Go (스펙 02)

- 호스트 Go는 1.22다. 빌드는 `golang` 컨테이너 이미지에서 한다.

### 무거운 Docker 작업은 잠금으로 직렬화 (MUST)

개발 PC 메모리가 8GB이고 여러 파트가 동시에 개발된다. `docker build`, `docker compose up`으로 스택을 올리는 시험은 반드시 아래 잠금을 잡고 한다. 스택 시험은 **올리기 → 확인 → `down -v`**까지 한 번의 잠금 안에서 끝낸다.

```bash
flock /tmp/iiot-docker.lock docker build ...
flock /tmp/iiot-docker.lock bash ./some-smoke-test.sh     # up → 확인 → down 까지
```

잠금을 오래 쥐지 않는다 (한 번에 10분 이내를 목표). 코드 작성은 잠금 밖에서 한다.

## 3. 이미지·컨테이너 이름

- 이미지: `iiot/<이름>:dev` (예: `iiot/bridge:dev`, `iiot/uplink-agent:dev`, `iiot/equipment-simulator:dev`).
- 파트 단독 compose의 프로젝트 이름: `iiot-sim`, `iiot-agent-kit`, `iiot-edge`(런타임), `iiot-site`, `iiot-kafka`, `iiot-hub-stubs`.
- 파트 단독 compose는 `<파트>/deploy/` (스펙 03은 스펙이 정한 `bundle/compose.yaml` + `dev/compose.dev.yaml`) 아래 두고, 그 파트의 스텁만으로 뜨게 한다.

## 4. 호스트 포트 (서로 겹치지 않게 고정)

| 파트 | 포트 |
|---|---|
| 스펙 01 시뮬레이터 | 8090 (API·화면), 4840–4859 (OPC UA), 1502–1521 → 컨테이너 502–521 (Modbus) |
| 스펙 02 시험 키트 | 5001 (개발용 레지스트리), 8444 (모의 EST) |
| 스펙 03 개발 모드 | 18883 (사이트 스텁 브로커), 8181–8185 (서비스 디버깅) |
| 스펙 04 | 8883·8884·8885 (EMQX), 18083 (EMQX 대시보드), 8443 (C20), 5000 (레지스트리 = Harbor 미러 대역), 3001 (사이트 콘솔 화면) |
| 스펙 05 | 9093 (Kafka TLS), 19092 (개발용 PLAINTEXT), 3002 (Kafka 콘솔 화면) |
| 허브 stub | 3003 |

컨테이너 내부 포트: 자체 개발 서비스의 HTTP는 8080(관리 API는 스펙이 정한 8081·8082), 헬스는 `/actuator/health`, 지표는 `/actuator/prometheus`.

## 5. 네트워크 이름과 DNS 이름 (통합 compose 기준)

| 이름 | DNS | 비고 |
|---|---|---|
| 시뮬레이터 | `plc-sim` | 네트워크 `edge-ot` |
| 사이트 브로커 | `mqtt.p03.local` | 8883 edge, 8884 bridge, 8885 ext |
| C20 | `est.p03.local:8443` | |
| 레지스트리 (Harbor 미러 대신 `registry:2`) | `harbor.p03.local:5000` | 개발은 평문 HTTP |
| Kafka | `kafka-d01.hhi.local:9093` | TLS + mTLS |

예시 값: 사이트 `HHI-D01-P03`, 엣지 `WELD-EDGE-012`, 장치 `PLC-03`.

## 6. 개발 환경에서 대신하는 것

| 스펙의 운영 기준 | 개발 환경 |
|---|---|
| Keycloak OIDC | 설정 파일 사용자 (admin/admin, operator/operator, viewer/viewer)와 역할 `viewer`·`operator`·`admin`. 세션 로그인. 변경 동작의 감사 기록은 그대로 구현 (MUST). 참고 구현: `legacy/hub-service/.../auth`, `l35-dmz/spec04-site-stack/console/api`의 `SecurityConfig`·`AuthController` |
| TPM, PKCS#11 | PEM 파일 키 (PKCS#8). 스펙 02는 `--dev` 플래그에서만 허용 |
| 사내 PKI | `shared/dev-pki/out/ca.{crt,key}`로 발급하는 C20 개발 모드 |
| Harbor | `registry:2` (평문 HTTP 허용) |
| EMQX Enterprise | `emqx/emqx:5.8.3` (오픈소스). Enterprise 전용 기능은 설정 주석으로 남긴다 |
| Kubernetes(Helm, Strimzi), 브리지 이중화, 골든 이미지 실제 빌드 | 만들지 않는다. 설정 파일(`site.yaml`, `kafka-area.yaml`)은 Compose 설치에서 실제로 읽는다 |
| Sparkplug TCK, 성능 시험 | 실행하지 않는다. 부하 생성 도구는 만들되 소규모로만 확인 |

## 7. 개발 PKI (`shared/dev-pki/out`, 읽기 전용 마운트)

`docker compose -f shared/dev-pki/compose.yaml run --rm pki-init`로 만든다 (멱등). 키는 PKCS#8 PEM.

```
ca.crt ca.key
broker/server.{crt,key}          SAN DNS mqtt.p03.local, site-broker, localhost
est/server.{crt,key}             SAN DNS est.p03.local, est-proxy, localhost
bridge/client.{crt,key}          CN=bridge-HHI-D01-P03, OU=HHI-D01-P03 (사이트 브로커와 Kafka 양쪽)
site-console/client.{crt,key}    CN=site-console-HHI-D01-P03, OU=HHI-D01-P03
ext-adapter/client.{crt,key}     CN=ext-adapter-HHI-D01-P03, OU=HHI-D01-P03
edges/WELD-EDGE-012/client.{crt,key}   CN=WELD-EDGE-012, OU=HHI-D01-P03, SAN URI urn:iiot:HHI-D01-P03:WELD-EDGE-012
kafka/server.{crt,key}           SAN DNS kafka-d01.hhi.local, kafka, kafka-1..3, localhost
kafka-clients/{iiot-kafka-admin,kafka-console,kafka-console-maint,c09-ingest,c10-command,dev-test}/client.{crt,key}   CN=이름
cmd-sign/cmd-sign-2026q4.{key,pub}     명령 서명 Ed25519 (kid = 파일 이름)
cosign/cosign.{key,pub}                번들 서명 ECDSA P-256 (암호 없는 PKCS#8 / SPKI PEM)
trust/{cmd-sign-2026q4.pub,cosign.pub,ca-roots.pem}   엣지 /etc/iiot/trust 에 놓을 것
```

각 디렉터리에 `ca.crt` 사본이 있다. Kafka 주체 이름은 인증서 CN이다 (`User:bridge-HHI-D01-P03`).

## 8. 번들 아티팩트와 서명 형식 (스펙 00 §8의 구체화)

스펙 02(받기·검증), 스펙 03(공통 번들 만들기), 스펙 04(엣지 설정 게시)가 같은 형식을 쓴다. 레지스트리는 OCI Distribution API다.

### 아티팩트

| | 공통 배포 번들 | 엣지 설정 번들 |
|---|---|---|
| 저장소:태그 | `iiot/edge-bundle:{ring}` | `iiot/edge-config/{edge_node_id 소문자}:current` (OCI 저장소 이름은 소문자만 된다. 예: `iiot/edge-config/weld-edge-012`. `BundleSpec.configRepo()` 사용) |
| manifest | `application/vnd.oci.image.manifest.v1+json`, `artifactType`은 스펙 00 값 | 같음 |
| config | 빈 디스크립터 `application/vnd.oci.empty.v1+json`, 내용 `{}` | 같음 |
| layer (1개) | `application/vnd.iiot.edge.bundle.layer.v1.tar+gzip` — `bundle.yaml`, `compose.yaml`, `config/`, `trust/`를 담은 tar.gz. annotation `org.opencontainers.image.title=bundle.tar.gz` | `application/vnd.iiot.edge.config.layer.v1+yaml` — `edge-config.yaml` 원문. title `edge-config.yaml` |

`bundle.yaml`

```yaml
apiVersion: iiot/v1
kind: EdgeBundle
version: 1.0.0
contractVer: "1.0"
minAgentVer: 1.0.0
services: [localbus, uplink, health, cmd, collector-opcua, collector-modbus, collector-lora]
```

### 서명 (cosign 공개키 방식과 호환되는 정적 키 서명)

- 서명 대상은 아티팩트 manifest 다이제스트다. 같은 저장소의 태그 `sha256-<다이제스트 hex>.sig`에 서명 manifest를 올린다.
- 서명 manifest: `application/vnd.oci.image.manifest.v1+json`, config는 `application/vnd.oci.image.config.v1+json`(최소 JSON), layer 1개는 `application/vnd.dev.cosign.simplesigning.v1+json`.
- layer 내용(simple signing payload):
  `{"critical":{"identity":{"docker-reference":"<registry>/<repo>"},"image":{"docker-manifest-digest":"sha256:<hex>"},"type":"cosign container image signature"},"optional":null}`
- layer annotation `dev.cosignproject.cosign/signature` = base64( ECDSA P-256 / SHA-256, ASN.1 DER 서명 over payload 바이트 ).
- 검증: 서명 태그를 받아 payload의 `docker-manifest-digest`가 대상 다이제스트와 같은지, 서명이 `cosign.pub`로 검증되는지 확인한다. 서명 layer가 여럿이면 하나만 통과해도 된다 (키 교체).
- 서명 검증에 실패한 번들은 풀지 않는다 (MUST).

### 도구 `bundlectl` (스펙 02 시험 키트가 제공, 이미지 `iiot/bundlectl:dev`)

```
bundlectl push-bundle --dir <번들 디렉터리> --ref <registry>/iiot/edge-bundle:<ring> --key cosign.key [--plain-http] [--no-sign]
bundlectl push-config --file edge-config.yaml --ref <registry>/iiot/edge-config/<edge>:current --key cosign.key [--plain-http] [--no-sign]
bundlectl verify --ref <ref> --pub cosign.pub [--plain-http]
bundlectl policy --compose compose.yaml          # R1–R11, 위반이면 종료 코드 1
```

스펙 03의 번들 CI 스크립트는 이 도구를 호출한다. 스펙 04 콘솔은 같은 형식을 Java로 직접 올린다.

## 9. Compose 작성 규칙

- 자체 개발 서비스에는 `healthcheck`(`curl -fs http://localhost:<port>/actuator/health`), `restart: unless-stopped`, `mem_limit`을 둔다. JVM 서비스는 256–512MB 안에서 돌게 한다.
- 비밀값은 개발용 기본값을 compose에 직접 적어도 된다 (`dev-` 접두어).
- 다른 파트의 서비스에 의존하는 곳은 환경변수로 주소를 받는다 (기본값은 5장의 DNS 이름).
- 각 파트 루트에 `README.md`를 둔다: 구성, 단독 실행 방법, 시험 방법, 수용 기준 표(구현·확인 여부), 하지 않은 것.

## 10. 코드 스타일

- 주석과 로그 설명은 기존 코드처럼 한국어로 짧게, 근거 스펙 절을 적는다 (예: `(스펙 03 §7.2)`).
- 토픽·키·헤더 문자열은 계약 라이브러리로만 만든다 (`Topics`, `KafkaTopics`, `KafkaHeaderNames`, `SysMetrics`, `CommandArea`, `BundleSpec`, `EdgeConfig`, `BundlePolicy`, `ConnectionPackage`, `CommandJws`).
- 단위 테스트는 핵심 규칙(상태 기계, 검증, 라우팅, 정책 검사)에 둔다.
