# 스펙 02. 엣지 배포 모듈 (C15) v1.0

> **이력 문서 (현재 기준 아님).** 스펙 02 v1.0 (C15 1.0.0 기준). 내용은 현재 문서에 흡수됐고 어긋나면 현재 문서가 맞다. 현재 기준은 [아키텍처 v2.5](../specs-v2.3/iiot-platform-architecture.md)와 [구현 사양서 v2.4](../specs-v2.3/iiot-implementation-spec.md)(계약 2.0)이다.

| 항목 | 내용 |
|---|---|
| 버전 | 1.0 |
| 일자 | 2026-11-30 |
| 파트 | P2 |
| 상위 문서 | `iiot-architecture-v1.0.md`, `iiot-spec-00-interface-contract-v1.0.md` (IF-5, IF-6, IF-7) |
| 맞물리는 파트 | P3 엣지 런타임 (번들을 설치), P4 DMZ (C20, Harbor 미러) |

## 1. 목적과 범위

- 엣지 PC에서 사람이 설치하는 유일한 소프트웨어다. 등록 명령을 한 번 실행하면 나머지 컨테이너를 번들에 따라 설치하고 계속 맞춰 둔다.
- 엣지 런타임과 따로 개발하고 따로 배포한다. C15는 번들 안의 서비스가 무엇인지 모른 채 규약(IF-6, IF-7)만 따른다.

| 포함 | 제외 |
|---|---|
| 최초 등록, 인증서 발급·갱신 (EST) | 수집, 변환, 명령 처리 (P3) |
| 번들 2종 받기, 서명 검증, 적용, 롤백 | 번들 만들기와 서명 (P3 CI, 사이트 콘솔) |
| 설정 파일 렌더링 (`.env`, 프로파일, 커넥터 설정) | 섀도 처리 (C05) |
| 컨테이너 헬스 감시와 재시작 | 로그 전송 (Fluent Bit) |
| 호스트·컨테이너 지표 파일 기록 | |
| 골든 이미지 레시피 | |

## 2. 형태와 기술 기준

| 항목 | 선택 | 이유 |
|---|---|---|
| 실행 형태 | 호스트 systemd 서비스 `iiot-agent` | Docker를 제어하므로 컨테이너 밖에 둔다 |
| 언어 | Go (단일 정적 바이너리) | 호스트에 JVM을 두지 않는다. OCI·서명 도구의 라이브러리가 Go다 (아키텍처 O28) |
| 배포물 | OS 패키지 (deb 또는 rpm) + 골든 이미지 | 자기 자신은 번들로 갱신하지 않는다 |
| OCI 받기 | ORAS 라이브러리 | |
| 서명 검증 | cosign 라이브러리, 공개키 방식 | 공개키는 골든 이미지에 포함 |
| 컨테이너 제어 | `docker compose` 명령 실행 | Compose v2 플러그인 |
| TPM | TPM 2.0 (`/dev/tpmrm0`), PKCS#11 인터페이스 | C03도 같은 키를 PKCS#11로 쓴다 |
| 권한 | root. Docker 소켓 접근은 C15와 관리자 계정만 | |

## 3. 파일 배치

| 경로 | 내용 |
|---|---|
| `/usr/bin/iiot-agent` | 바이너리 |
| `/etc/iiot/agent.yaml` | 에이전트 설정 (등록 때 생성) |
| `/etc/iiot/trust/cosign.pub`, `ca-roots.pem` | 신뢰 앵커 (골든 이미지) |
| `/etc/iiot/certs/` | 엣지 인증서, CA 체인, TPM 키 참조 |
| `/opt/iiot/releases/{digest}/` | 받은 공통 번들 (최근 3개) |
| `/opt/iiot/edge-config/{digest}/` | 받은 엣지 설정 번들 (최근 3개) |
| `/opt/iiot/current` | 적용 중인 릴리스를 가리키는 링크 |
| `/opt/iiot/current/render/` | 렌더링된 `.env`, `connectors/*.yaml` |
| `/var/lib/iiot/agent/state.json` | 상태, 마지막 적용 결과, 재시도 횟수 |
| `/run/iiot/host-metrics.json` | 지표 파일 (30초마다) |

`agent.yaml`

```yaml
edgeNodeId: WELD-EDGE-012
registry: harbor.p03.local
ra: https://est.p03.local:8443
intervals: { sync: 5m, health: 30s, certCheck: 24h }
healthGateSeconds: 120
keepReleases: 3
```

## 4. 명령

| 명령 | 내용 | 종료 코드 |
|---|---|---|
| `iiot-agent enroll --edge <id> --token <t> --registry <host> --ra <url>` | 최초 등록. 키 생성, 인증서 발급, 첫 동기화까지 | 0 성공, 10 토큰 오류, 11 ID 불일치, 12 PKI 불가, 20 번들 오류 |
| `iiot-agent status [--json]` | 상태, 적용 리비전, 인증서 잔여, 컨테이너 헬스 | 0 정상, 1 저하 |
| `iiot-agent sync` | 즉시 동기화 | 0, 20, 21 |
| `iiot-agent rollback` | 직전 릴리스로 복귀 | 0, 22 |
| `iiot-agent renew` | 인증서 즉시 갱신 | 0, 12 |
| `iiot-agent diag --out <file>` | 진단 묶음 (상태, 최근 로그, compose 상태) | 0 |

- `enroll`은 다시 실행해도 안전해야 한다. 이미 등록된 엣지에서는 상태만 보여준다 (MUST).
- 토큰은 명령 인자 대신 표준 입력으로도 받을 수 있어야 한다. 셸 기록에 남기지 않기 위해서다 (SHOULD).

## 5. 상태

```mermaid
%%{init: {"theme": "neutral"}}%%
stateDiagram-v2
  [*] --> UNENROLLED
  UNENROLLED --> ENROLLED: 인증서 발급
  ENROLLED --> SYNCING: 번들 받기
  SYNCING --> RUNNING: 헬스 게이트 통과
  SYNCING --> ROLLED_BACK: 120초 내 미통과
  ROLLED_BACK --> SYNCING: 새 번들 감지
  RUNNING --> SYNCING: 다이제스트 변경
  RUNNING --> DEGRADED: unhealthy 지속, 인증서 7일 이하
  DEGRADED --> RUNNING: 회복
  SYNCING --> CONFIG_INVALID: 설정 검증 실패
  CONFIG_INVALID --> SYNCING: 새 설정 감지
```

| 상태 | 뜻 |
|---|---|
| UNENROLLED | 인증서 없음. `enroll` 대기 |
| ENROLLED | 인증서 있음, 번들 미적용 |
| SYNCING | 받기·검증·적용 중 |
| RUNNING | 적용 완료, 모든 컨테이너 healthy |
| DEGRADED | 실행 중이나 문제 있음 |
| ROLLED_BACK | 새 릴리스 실패로 직전 릴리스 실행 중 |
| CONFIG_INVALID | 엣지 설정 번들이 스키마나 ID 검사에 실패. 현재 설정 유지 |

## 6. 동작

### 6.1 등록 (최초 1회)

1. `/dev/tpmrm0` 확인. 없으면 중단한다 (운영 모드).
2. TPM에서 ECDSA P-256 키를 만든다. 키는 반출하지 않는다 (MUST).
3. `GET /cacerts`로 CA 체인을 받아 골든 이미지의 루트로 검증한다.
4. CSR(Subject `CN={edge}`, SAN URI 요청)을 `simpleenroll`로 보낸다. 인증은 1회용 토큰이다.
5. 받은 인증서의 CN과 SAN이 요청한 ID와 같은지 확인하고 저장한다.
6. `agent.yaml`을 쓰고 첫 동기화(6.2)를 실행한다.

### 6.2 동기화 (5분마다)

1. `iiot/edge-config/{edge}:current`의 다이제스트를 확인한다. 바뀌었으면 받아서 서명 검증, 스키마 검증, `edgeNodeId` = 인증서 CN 확인.
2. 설정의 `ring`으로 `iiot/edge-bundle:{ring}` 다이제스트를 확인한다. 바뀌었으면 받아서 서명 검증, 정책 검사(스펙 00의 R1–R11), `minAgentVer` 확인.
3. 둘 중 하나라도 바뀌었으면 6.3 적용. 둘 다 그대로면 `docker compose up -d --wait --remove-orphans`만 다시 실행해 어긋남을 바로잡는다.
4. 레지스트리에 닿지 않으면 현재 릴리스로 3의 뒷부분만 수행한다.

### 6.3 적용과 롤백

1. `/opt/iiot/releases/{digest}/`에 번들을 푼다.
2. `render/`를 만든다 (6.4).
3. `docker compose pull`
4. `docker compose up -d --wait --wait-timeout 120 --remove-orphans`
5. 성공: `current` 링크 교체, `deployRev`·`configRev` 기록, 오래된 릴리스 정리.
6. 실패: 직전 릴리스로 4를 다시 실행하고 상태를 ROLLED_BACK으로 한다. 같은 다이제스트는 다시 시도하지 않는다.

- `cmd` 프로파일의 이미지가 바뀌는 번들은 `ring-cmd` 태그로만 온다. C15는 링을 가리지 않고 같은 절차로 적용한다.
- 적용 중 전원이 꺼져도 다음 기동에서 1부터 다시 할 수 있어야 한다 (MUST).

### 6.4 렌더링

| 출력 | 입력 | 규칙 |
|---|---|---|
| `render/.env` | `agent.yaml`, 엣지 설정 번들 | 스펙 00의 9장 키만 쓴다. 엣지 ID는 넣지 않는다 |
| `COMPOSE_PROFILES` | 설정의 `profiles` | 쉼표로 이어 `.env`에 넣는다 |
| `render/connectors/{deviceId}.yaml` | 설정의 `devices[]` | 장치마다 파일 1개 |
| `/etc/iiot/trust/cmd-sign-*.pub` | 번들의 `trust/` | 복사. 번들에 없는 키는 지운다 |

### 6.5 헬스 감시 (30초마다)

- 컨테이너 상태를 읽어 unhealthy가 3회 연속이면 그 컨테이너를 재시작한다.
- 호스트와 컨테이너 지표를 `/run/iiot/host-metrics.json`에 쓴다 (스펙 00의 9장 형식). 임시 파일에 쓴 뒤 이름을 바꿔, 읽는 쪽이 반쯤 쓰인 파일을 보지 않게 한다 (MUST).

### 6.6 인증서 갱신 (하루 1회 확인)

- 잔여 30일 이하이면 같은 TPM 키로 CSR을 만들어 `simplereenroll`로 보낸다. 인증은 현재 인증서다.
- 성공하면 인증서 파일을 바꾸고 `uplink` 컨테이너를 재시작한다. 로컬 버스 큐가 그동안의 메시지를 지킨다.
- 실패하면 다음 날 다시 시도하고 `certRenewFailures`를 올린다.

## 7. 보안

| 항목 | 규칙 | 수준 |
|---|---|---|
| 서명 | 서명 검증에 실패한 번들은 풀지도 않는다 | MUST |
| 정책 | 포트 게시, privileged, 호스트 네트워크, 소켓 마운트가 든 번들은 거부한다 | MUST |
| 신원 | 엣지 설정의 `edgeNodeId`가 인증서 CN과 다르면 거부한다 | MUST |
| 레지스트리 | `agent.yaml`의 레지스트리만 쓴다. 번들이 다른 레지스트리를 가리키면 거부한다 | MUST |
| 키 | 개인키는 TPM에만 둔다. 파일로 내보내는 기능을 두지 않는다 (운영 모드) | MUST |
| 자기 갱신 | 번들로 자기 자신을 바꾸지 않는다 | MUST |
| 토큰 | 등록 토큰은 디스크에 저장하지 않는다 | MUST |
| 로그 | 토큰, 키 참조, 인증서 본문을 로그에 쓰지 않는다 | MUST |

## 8. 골든 이미지 레시피

| 항목 | 기준 |
|---|---|
| OS | 사내 표준 Linux LTS, 디스크 암호화 |
| 파티션 | 아키텍처 6.4의 배치. `/var/lib/iiot/buffer`는 전용 파티션 |
| 패키지 | Docker Engine + Compose v2(버전 고정), `iiot-agent`, chrony, Fluent Bit, TPM 도구 |
| Docker 데몬 | `live-restore`, `no-new-privileges`, `userland-proxy: false`, 로그 50MB × 5 |
| 방화벽 | nftables INPUT 기본 거부. 컨테이너 egress는 DOCKER-USER 체인에서 제한 |
| 신뢰 앵커 | cosign 공개키, PKI 루트 인증서 |
| 서비스 | `iiot-agent.service` 활성화. 등록 전에는 대기만 한다 |

- 이미지 만들기는 스크립트로 재현할 수 있어야 한다 (MUST).

## 9. 독립 개발과 시험

런타임과 DMZ 없이 아래 시험 키트로 개발한다.

| 구성 | 내용 |
|---|---|
| 개발용 레지스트리 | OCI 레지스트리 컨테이너 1개 |
| 개발용 EST | P4의 C20을 개발 모드(내장 개발 CA)로 실행. 없으면 같은 계약의 모의 서버 |
| `hello` 번들 | 헬스체크가 있는 작은 컨테이너 2개와 프로파일 2개를 담은 서명된 번들 |
| `bad` 번들 모음 | 서명 없음, 포트 게시, 헬스 미통과, 다른 레지스트리 |
| 소프트웨어 TPM | 개발 PC용. `--dev` 플래그로만 쓴다 |

- `--dev` 플래그는 소프트웨어 TPM과 사설 CA를 허용한다. 운영용 빌드에서는 빼거나 실행을 거부한다 (MUST).

## 10. 수용 기준

| # | 시험 | 기준 |
|---|---|---|
| S2-01 | 새 PC에서 `enroll` 1회 | 인증서 발급, `hello` 번들 실행, 상태 RUNNING. 5분 이내 |
| S2-02 | 만료·재사용 토큰 | 종료 코드 10, 인증서 없음 |
| S2-03 | 등록값과 다른 ID로 등록 | 종료 코드 11 |
| S2-04 | 서명 없는 번들 | 적용하지 않음, 현재 릴리스 유지 |
| S2-05 | 포트 게시가 든 번들 | 정책 검사에서 거부 |
| S2-06 | 헬스를 통과하지 못하는 번들 (아키텍처 F10) | 120초 뒤 직전 릴리스 실행, 상태 ROLLED_BACK |
| S2-07 | 컨테이너 정지(hang) 주입 (F11) | 90초 이내 재시작 |
| S2-08 | 레지스트리 중단 (F08) | 현재 릴리스 유지, 복구 후 5분 이내 동기화 |
| S2-09 | 컨테이너를 손으로 삭제 | 5분 이내 복구 |
| S2-10 | 엣지 설정의 프로파일 변경 | 해당 서비스만 추가·제거 |
| S2-11 | 다른 엣지의 설정 번들을 넣음 | CONFIG_INVALID, 현재 설정 유지 |
| S2-12 | 잔여 30일로 맞춘 인증서 | 자동 갱신, 업링크 재시작, 데이터 유실 없음 |
| S2-13 | 적용 도중 전원 차단 | 재기동 후 일관된 상태로 회복 |
| S2-14 | 지표 파일 | 30초마다 갱신, 스키마 일치 |

## 11. 개발 순서

| 순서 | 내용 |
|---|---|
| 1 | 번들 받기·서명 검증·적용·롤백 (`hello` 번들, S2-04–09) |
| 2 | 엣지 설정 번들과 렌더링 (S2-10, 11) |
| 3 | 등록과 인증서 갱신 (S2-01–03, 12) |
| 4 | 헬스 감시, 지표 파일, 진단 (S2-07, 14) |
| 5 | 골든 이미지 레시피, 전원 차단 시험 (S2-13) |

## 부록. 변경 이력

| 버전 | 일자 | 내용 |
|---|---|---|
| 1.0 | 2026-11-30 | 최초 작성. v0.2-C의 C15에 등록, 인증서 갱신, 엣지 설정 번들, 프로파일을 더함 |
