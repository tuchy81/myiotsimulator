# 엣지 운영 매뉴얼 (C15 iiot-agent)

엣지 PC를 설치·등록하고, 매일 상태를 보고, 동기화·갱신·드라이버·명령 스위치를 다루고, 장애를 진단하는 방법을 정리했다.
화면은 2026-12-31 개발 통합 스택에서 DinD 엣지 쌍 `WELD-EDGE-013`(에이전트 2.0.0 개발 빌드, 공통 번들 3.0.0, 계약 2.0)을 띄워 실제로 실행하고 찍었다.
현재 버전은 에이전트 2.1.0·공통 번들 3.1.0이다. 화면의 버전 표기(2.0.0, 3.0.0)와 아래 "2.1.0에서 바뀐 것" 말고는 화면·출력이 같다.
**관리 화면 `ui`는 2027-01-01에 새로 짰다** (에이전트·호스트·컨테이너·이벤트 구역, 키 막대, 한국어/English). 3.2절의 화면과 `ui --once`, `--help` 출력은 같은 날 에이전트 2.1.0·번들 3.1.0으로 다시 찍었다. 바뀐 것은 아래 표.
엣지 안의 시각은 UTC다. 시뮬레이터 화면은 브라우저가 있는 PC의 현지 시각(KST)으로 나온다.

| 읽는 사람 | 먼저 볼 장 |
|---|---|
| 현장 설치 담당 | 1, 2, 8 |
| 엣지 운영자 (엣지 PC 콘솔에서 일함) | 3, 4, 6, 7, 8 |
| 플랫폼 운영자 (번들·팩·링 관리) | 4, 5, 8, 10 |
| 개발자 | 9, 그리고 [수집 드라이버 개발 안내서](../guides/driver-developer-guide.md)·[명령 링크 개발 안내서](../guides/cmdlink-developer-guide.md) |

근거 문서: `l2-edge/host/spec02-deploy-agent/README.md`(C15), `l2-edge/containers/spec03-edge-runtime/README.md`(C01–C05), `integration/edges.sh`, 아키텍처 `docs/specs-v2.3/iiot-platform-architecture.md` §5.3·§6·§9·§12.7. 사이트 콘솔 쪽 조작은 [사이트 브로커 매뉴얼](site-broker-manual.md)을 본다.

2.1.0·3.1.0에서 바뀐 것 (2026-12-31 점검 반영)

| 바뀐 것 | 내용 | 볼 곳 |
|---|---|---|
| 로컬 버스 계정 | 번들에 고정 계정이 없다. 에이전트가 엣지마다 `c03`·`c04`·`c05`·`c01-{드라이버}` 비밀번호를 만들어 `/var/lib/iiot/agent/localbus/`에 보관한다. 공용 계정 `c01`은 없다 | 1장 경로 표 |
| 올리는 순서 | 에이전트 2.1.0을 먼저, 번들 3.1.0을 나중에. 2.0.0 에이전트는 3.1.0 번들을 종료 20(`minAgentVer`)으로 거부한다 | 8.3 |
| 로컬 명령 스위치 | 설치물(deb, 골든 이미지)이 `disabled`로 만든다. 이미 있는 파일은 건드리지 않는다 | 6.2 |
| `unenroll --purge` | 풀어 둔 드라이버·명령 링크 팩, 명령 이력, 로컬 버스 계정 보관소까지 지우고 스위치를 `disabled`로 되돌린다 | 2.5 |
| 실패 개수 | 재시도로 성공한 드라이버·명령 링크의 실패 기록은 적용 성공 때 지워진다 | 3.1 |
| 수집 컨테이너가 죽었을 때 | 장치가 `끊김`으로 바뀐다 (종료 때 수집 호스트가, 강제 종료면 15초 뒤 `health`가 대신 알림) | 8.3 |
| 명령 결과 | 앞 명령의 PLC 응답이 정리되지 않으면 쓰지 않고 `E_PLC_TIMEOUT`(PLC 미실행) | 6.3 |

관리 화면 `ui`에서 바뀐 것 (2027-01-01)

| 예전 | 지금 | 볼 곳 |
|---|---|---|
| 홈: 수집·업링크/저널·서비스·인증서·동기화 영역, Tab으로 영역 전환 | 홈: 에이전트·호스트·컨테이너·이벤트 구역. Tab 없음. ↑↓는 컨테이너 표 | 3.2 |
| 장치 상세 (수집 영역에서 Enter) | 수집 컨테이너 상세 안의 설비 줄. 홈 컨테이너 표의 `설비` 칸 | 3.2 컨테이너 상세 |
| 호스트 지표는 `status --json`·지표 파일로만 | 홈 `호스트` 구역 (CPU, 메모리, 디스크, 저널 파티션, 시각 차이, Docker) | 3.2 |
| `s` 누르면 바로 동기화 물음 | `s`는 동기화 화면. 그 안의 `s`가 지금 동기화 | 3.2 동기화 화면 |
| `r` 인증서 갱신 | `n` 인증서 화면 → `r` 지금 갱신 | 3.2 인증서 화면 |
| `x` 서비스 재시작 | `r` 컨테이너 재시작 | 3.2 키 |
| 롤백·명령 스위치는 CLI만 | `b` 롤백, `c` 명령 화면 → `t` 스위치 전환 | 3.2 |
| 에이전트 로그는 서비스 영역 밖에서 `l` | `a` 에이전트 로그, `l`은 늘 선택한 컨테이너 | 3.2 키 |
| 동기화 상세에 명령 링크 없음 | 현재 조합·실패·거부에 명령 링크 포함 | 3.2 동기화 화면 |
| 없음 | 이벤트 구역, 데몬 상태 줄, 저널·업링크 화면(`u`), English(`L`, `--lang en`) | 3.2 |

> 이 매뉴얼에 나오는 명령 예는 모두 `sudo`(root)로 실행한다고 본다. 개발 엣지 쌍에서는 앞에 `docker exec iiot-edge-host-weld-edge-013` 또는 `integration/edges.sh exec WELD-EDGE-013 --`를 붙인다.

---

## 1. 엣지 구성 한눈에

```
[상위망: 사이트 DMZ]
  사이트 브로커 C06 (mqtts 8883)      <-- uplink 가 보내는 Sparkplug B (F1, mTLS)
  등록 프록시 C20 (EST, https 8443)    <-- enroll / renew
  레지스트리 미러 (Harbor)             <-- 공통 번들, 엣지 설정, 드라이버 팩, 명령 링크 팩
          ^
          |
[엣지 PC: Linux, Docker, TPM]
  C15 iiot-agent (systemd. 호스트에 설치하는 유일한 소프트웨어)
    - enroll, sync, renew, rollback, 헬스 감시, 지표 파일, 관리 화면 ui
    - Docker 소켓으로 Compose 프로젝트 iiot-edge 를 관리
  컨테이너 (공통 번들 3.1.0 + 엣지 설정)
    localbus             C02 Mosquitto. 서비스 사이 로컬 버스 local/v1/...
    uplink               C03 저널 -> Sparkplug B -> 사이트 브로커
    health               C05 _sys 지표, 상태 파일 edge-status.json (5초)
    cmd                  C04 명령 G4 검증 + 명령 링크 팩 -> PLC 명령 영역 (쓰기)
    collector-{드라이버} C01 수집 드라이버 팩 하나씩 -> PLC (읽기 전용)
          |
          v
[설비망 OT: PLC, 상용 SW, LNS]
```

| 구분 | 내용 |
|---|---|
| 호스트 | Linux LTS, Docker Engine 24 이상 + Compose v2.20 이상, TPM 2.0, chrony, nftables. 포트를 밖으로 열지 않는다 (모든 서비스가 클라이언트) |
| C15 `iiot-agent` | `enroll` 한 번으로 인증서를 받고(EST), 서명된 공통 배포 번들과 엣지 설정을 받아 검증·적용한 뒤 5분마다 맞춰 둔다. 헬스 감시(20초, 2회 연속 unhealthy면 재시작), 인증서 자동 갱신(잔여 30일 이하) |
| 공통 배포 번들 | 모든 사이트에 같은 `compose.yaml`(localbus·uplink·health·cmd)과 드라이버·명령 링크 템플릿. 링 태그(`ring-25` 등)로 배포된다 |
| 엣지 설정 | 엣지마다 하나(`apiVersion: iiot/v2`). 사이트 콘솔이 서명해 미러에 게시한다. 프로파일, 수집 드라이버, 명령 링크, 장치·태그, 명령 화이트리스트, 저널 설정 |
| 수집 드라이버 팩 | `collector-{이름}` 컨테이너 하나가 팩 하나를 올린다 (공식 `opcua`·`modbus`·`lora`·`demo`). 읽기만 한다 |
| 명령 링크 팩 | PLC에 쓰는 유일한 경로. `cmd`(C04) 컨테이너 안에 마운트된다 (공식 `opcua`·`modbus`·`demo`). `cmd` 프로파일이 켜진 엣지만 받는다 |

컨테이너별 하는 일 (스펙 03 README 표 요약)

| 서비스 | 프로파일 | 하는 일 | 문제가 생기면 |
|---|---|---|---|
| `localbus` | `core` | 로컬 버스(1883), 서비스·드라이버별 계정과 ACL, 큐 10,000 | 모든 수집·업링크가 멈춘다 |
| `uplink` | `core` | 로컬 버스 → 저널(`/var/lib/iiot/buffer`) → Sparkplug B. 상태 `LIVE`·`HOLD`·`REPLAY`·`CONGESTED` | 저널에 쌓이고(HOLD) 복귀 후 재전송(REPLAY) |
| `health` | `core` | 60초마다 `_sys` 지표, 5초마다 상태 파일 `/run/iiot/status/edge-status.json` | `ui`·`status`가 "상태 정보 지연" |
| `cmd` | `cmd` | 명령 G4 검증 1–7, 명령 링크로 PLC 핸드셰이크, `HB_EDGE` 1초마다, 이력 24시간 | 명령이 PLC에 가지 않는다. PLC는 HB_EDGE 정지 5초 뒤 원격 명령을 거부 |
| `collector-{이름}` | (드라이버 목록) | 드라이버 팩 하나로 장치 수집. birth → conn → raw(변경분) | 그 드라이버의 장치만 끊긴다 |

엣지 PC의 주요 경로

| 경로 | 내용 |
|---|---|
| `/etc/iiot/agent.yaml` | 엣지 ID, 레지스트리, RA, 간격 (enroll 때 기록) |
| `/etc/iiot/certs/` | `edge.crt`, `edge.key`(개발 빌드), 운영은 TPM |
| `/etc/iiot/trust/` | `cosign.pub`, `ca-roots.pem`(골든 이미지가 넣음), `cmd-sign-*.pub`(번들이 넣음) |
| `/etc/iiot/local/cmd-switch` | 로컬 명령 스위치 (`enabled`/`disabled`). 설치 직후는 `disabled` |
| `/opt/iiot/releases/{digest}/`, `/opt/iiot/current` | 번들 릴리스와 현재 링크. `current/render/`에 렌더링 결과 |
| `/opt/iiot/drivers/{이름}/{hex}/`, `/opt/iiot/cmdlinks/{이름}/{hex}/` | 풀어 둔 드라이버·명령 링크 팩 |
| `/var/lib/iiot/agent/state.json` | 적용 조합, 실패·거부 기록, 동기화·갱신 이력 |
| `/var/lib/iiot/agent/localbus/` | 로컬 버스 계정 보관소 (`c03`, `c04`, `c05`, `c01-{드라이버}`, 0600). 엣지마다 다른 값이고 번들에는 없다. 손으로 고치지 않는다 |
| `/var/lib/iiot/buffer/` | 업링크 저널 (전용 파티션 권장) |
| `/run/iiot/host-metrics.json` | C15가 20초마다 쓰는 지표 (C05가 읽음) |
| `/run/iiot/status/edge-status.json` | C05가 5초마다 쓰는 상태 (C15 `ui`·`status`가 읽음) |
| `/run/iiot/agent.lock` | 변경 작업 잠금 |
| `/var/log/iiot-agent.log`, `/var/log/iiot-agent-audit.log` | 에이전트 로그, 변경 명령 감사 기록 |

명령 전체 목록은 `iiot-agent --help`로 본다 (아래는 실제 출력. 이 빌드는 `--help`에 종료 코드 2를 돌려준다).

![iiot-agent --help](img/edge/cli-help.png)

---

## 2. 설치와 등록

### 2.1 골든 이미지 (플랫폼 운영자)

운영 엣지 PC는 골든 이미지로 만든다. 레시피는 `l2-edge/host/spec02-deploy-agent/packaging/golden-image/`에 있다 (스크립트만 있고 **실제로 빌드해 본 적은 없다**).

- 표준 Linux LTS + LUKS2 디스크 암호화(키는 TPM 봉인), Docker Engine·Compose(버전 고정), `iiot-agent` deb, chrony, Fluent Bit, tpm2-tools.
- 파티션 예(256GB): `/` 30GB, `/var/lib/docker` 40GB, `/var/lib/iiot/buffer` 100GB(저널 전용), `/opt/iiot` 10GB, `/etc/iiot` 1GB.
- 신뢰 앵커 `/etc/iiot/trust/cosign.pub`, `ca-roots.pem`을 이미지에 넣는다. 번들은 이 두 파일을 바꾸지 못한다.
- `iiot-agent.service`를 켜 둔다. 등록 전에는 대기만 한다.
- 방화벽(`nftables.conf`)은 INPUT 기본 거부. `preflight`의 `inbound` 항목이 이것을 본다.

> 주의: 운영 빌드(deb, `-tags prod`)에는 아직 TPM 키 공급자가 없어 등록이 멈춘다(종료 12). 지금 등록할 수 있는 것은 개발 빌드(`--dev`, PEM 파일 키)뿐이다. `--dev`로 등록한 엣지(`agent.yaml`의 `dev: true`)는 `--dev` 없이 실행되지 않는다.

### 2.2 사이트 콘솔이 내주는 것 (플랫폼·사이트 운영자)

1. 사이트 콘솔 D4에서 엣지를 등록하고 엣지 설정을 작성·검증·게시한다 ([사이트 브로커 매뉴얼](site-broker-manual.md)).
2. **`등록 코드`** 를 누르면 8자 임시 번호(예: `K7QF-2M9P`)와 엣지에서 넣을 사이트 주소가 **한 번만** 나온다. 현장에는 이 둘만 전하면 된다 (2.4 절). 코드는 24시간 뒤 만료되고, 인증서가 발급되면 닫힌다.
3. 코드를 쓸 수 없을 때(사이트 스택이 예전 버전, 파일로 넘겨야 할 때)는 `등록 꾸러미`를 쓴다. 누르면 JSON 한 덩어리가 **한 번만** 나온다. 1회용이고 24시간 뒤 만료된다. 담긴 값(`EnrollPack`):

| 필드 | 뜻 |
|---|---|
| `v` | 꾸러미 형식 버전 |
| `edgeNodeId`, `groupId` | 엣지 ID, 사이트(그룹) ID |
| `registry`, `ra` | 레지스트리 미러 `host:port`, 등록 프록시 URL |
| `raCaSha256` | RA CA 인증서 DER의 SHA-256. 엣지가 `/etc/iiot/trust/ca-roots.pem`과 대조한다 (불일치 30, 토큰을 쓰기 전에 멈춤) |
| `hosts` | (있으면) `/etc/hosts` 관리 구역에 넣을 이름·주소 |
| `token`, `expiresAt` | 1회용 등록 토큰과 만료 시각 |

- 꾸러미에는 토큰이 들어 있다. 메신저·메일 본문에 남기지 않는다. 엣지는 꾸러미를 표준 입력이나 파일로만 받고, 파일이면 인증서를 받은 직후 지운다. 토큰은 디스크·로그·감사 기록에 남지 않는다.
- 사람이 들고 이동하는 비밀은 이 토큰뿐이다. 개인키는 엣지에서 만들고 밖으로 나가지 않는다.

### 2.3 사전 점검 `preflight` (현장 설치 담당)

등록 전에 꾸러미를 넣고 점검한다. 꾸러미가 있으면 DNS·RA·`raCaSha256`까지 본다.

```bash
sudo iiot-agent preflight --pack /media/usb/WELD-EDGE-013.pack.json   # 또는 --pack - (표준 입력)
sudo iiot-agent preflight --json                                      # 기계가 읽을 형식
```

![iiot-agent preflight (등록된 개발 엣지에서 실행)](img/edge/cli-preflight.png)

| 항목 | 보는 것 | 실패·경고 기준 |
|---|---|---|
| `tpm` | TPM 2.0 | 운영은 FAIL, `--dev`는 SKIP |
| `docker`, `compose` | Docker 24 이상, Compose v2.20 이상 | 낮으면 FAIL |
| `buffer` | 저널 파티션 여유 | 20GiB 권장, 1GiB 미만 FAIL (`--dev`는 WARN) |
| `trust` | `cosign.pub`, `ca-roots.pem`, (꾸러미) `raCaSha256` | 없거나 불일치 FAIL |
| `dns` | 레지스트리·RA 이름 해석 | 꾸러미 `hosts`에 있으면 통과 |
| `ra` | RA `cacerts`를 신뢰 앵커로 검증 | |
| `clock` | RA 응답 `Date` 대비 시각 오차 | 60초 넘으면 FAIL, 2초 넘으면 WARN |
| `registry` | `/v2/`가 200 또는 401 | |
| `nic` | IPv4 NIC 2개 이상 (상위망·설비망) | `--dev`는 WARN |
| `inbound` | nftables input policy drop, 아니면 외부 주소 LISTEN 포트 | `--dev`는 WARN |

FAIL이 하나라도 있으면 종료 코드 30이다. 표에서 FAIL 줄을 고치고 다시 실행한다.

### 2.4 등록 `enroll`

**등록 코드로 (기본)**: 사이트 주소와 코드만 넣는다. 나머지(엣지 ID, 레지스트리·RA 주소, RA CA 지문, `hosts`, 1회용 토큰)는 에이전트가 사이트에서 받아 온다.

```bash
sudo iiot-agent enroll --site 10.30.1.10     # 주소는 콘솔의 등록 코드 창에 나온 값 (IP 또는 이름, 포트 기본 8443)
등록 코드: K7QF-2M9P                          # 물으면 입력. 소문자·줄표 없이 쳐도 된다
```

![등록 코드로 등록 — 틀린 코드(종료 10) 뒤 맞는 코드로 등록·첫 동기화까지](img/edge/cli-enroll-code.png)

위 화면은 개발 엣지 쌍에서 찍었다: 첫 실행은 틀린 코드라 아무것도 바꾸지 않고 10으로 끝나고, 두 번째 실행은 인증서 발급 → 번들·팩 받기 → 적용 → 사전 점검 표 → `status`까지 한 번에 간다 (사전 점검 표는 표준 출력이라 진행 기록 뒤에 찍힌다).

- `--site`를 빼면 주소도 묻는다. `/etc/iiot/site`(주소 한 줄)를 골든 이미지에 넣어 두면 주소는 묻지 않고 코드만 묻는다.
- 스크립트에서는 `--code K7QF-2M9P`로 줄 수도 있다 (감사 기록에는 `***`로 남는다). 사람이 할 때는 묻는 쪽을 쓴다.
- 하는 일: 사이트의 등록 프록시(C20)에 TLS로 붙어 서버 인증서가 이 PC의 신뢰 앵커(`ca-roots.pem`)로 이어지는지 확인 → 코드를 내고 등록 꾸러미를 받음(메모리에서만 씀) → 꾸러미의 RA 이름이 그 서버 인증서와 맞는지 확인 → 아래 꾸러미 등록과 같은 순서.
- 사전 점검에서 멈추면(30) FAIL 줄을 고치고 **같은 코드로 다시** 실행한다. 코드는 등록이 끝날 때까지 5번까지 쓸 수 있다.

| 종료 코드 (코드 단계) | 뜻 | 할 일 |
|---|---|---|
| 10 | 코드가 틀림·만료·이미 쓰임·무효화됨, 또는 그 엣지가 비활성 | 콘솔에서 `등록 코드`를 다시 발급 |
| 12 | 사이트에 닿지 않음, 서버 인증서가 신뢰 앵커로 검증되지 않음(주소 오류·시계 오류), 이미 유효한 인증서가 있음(409) | 주소·상위망·시계 확인. 409면 콘솔 `재발급` 뒤 코드를 다시 발급 |
| 24 | 틀린 코드를 10분 안에 10번 넣어 잠김 | 안내된 시간 뒤 다시 |

**등록 꾸러미로**: 꾸러미 JSON을 파일이나 표준 입력으로 넣는다.

```bash
sudo iiot-agent enroll --pack - < WELD-EDGE-013.pack.json    # 표준 입력
sudo iiot-agent enroll --pack /media/usb/WELD-EDGE-013.pack.json   # 파일 (성공하면 지운다)
```

순서: 꾸러미 형식·만료 확인(10) → `raCaSha256` 대조(30) → `/etc/hosts` 관리 구역(`# BEGIN iiot-agent` … `# END iiot-agent`) → `preflight`(30) → 키 생성·CSR → C20에서 인증서(EST) → 엣지 설정·번들 받기·서명·정책 검사 → 렌더링 → `docker compose up` → 헬스 게이트(기본 120초).
엣지 ID·레지스트리·RA·토큰은 꾸러미에서, `--dev`·`--plain-http`·간격·`--health-gate`는 명령 인자에서 온다. 이미 등록된 PC면 꾸러미를 쓰지 않고 상태만 보인다.

![enroll --help (간격·헬스 게이트 옵션)](img/edge/cli-help-enroll.png)

| 종료 코드 | 뜻 | 할 일 |
|---|---|---|
| 0 | 등록·첫 적용 완료 | `status`로 RUNNING 확인, 콘솔 D3에서 온라인 확인 |
| 10 | 토큰 없음·만료·재사용, 꾸러미 만료 | 콘솔에서 새 꾸러미 |
| 11 | 엣지 ID 불일치 (꾸러미와 RA 등록 내용) | 콘솔의 엣지 ID 확인 |
| 12 | PKI 불가: RA 503, 기존 인증서 충돌(409인데 로컬 인증서 없음), 운영 빌드의 TPM 공급자 없음 | 409면 콘솔 `재발급`(옛 인증서 폐기) 뒤 새 꾸러미 |
| 20 | 번들 오류 (서명·정책·`minAgentVer`·레지스트리·드라이버 팩) | 8장 |
| 21 | 헬스 게이트 실패 (첫 적용이면 ENROLLED로 남음) | `logs`로 원인, 고친 뒤 `sync` |
| 30 | 사전 점검 실패 (`raCaSha256` 불일치 포함) | `preflight` 결과의 FAIL 줄 |

꾸러미 없는 예전 방식도 남아 있다: `enroll --edge ID --registry H --ra URL` (토큰은 표준 입력).

### 2.5 재등록·해제 (변경 명령, 화면 생략)

| 명령 | 언제 | 동작 | 종료 코드 |
|---|---|---|---|
| `reenroll --pack -\|FILE` 또는 `reenroll --site 주소` (등록 코드를 묻는다) | 디스크 교체·인증서 분실·키 유출 의심 (콘솔에서 `재발급`한 꾸러미, 또는 `재발급` 뒤 새로 받은 `등록 코드`로) | 같은 ID로 새 키·새 인증서. 저널·릴리스 유지 | 10 / 11 / 12 |
| `unenroll [--purge] [--yes]` | 엣지 PC 철거 | 컨테이너 중지, 인증서·키·상태 삭제 → 상태 `UNENROLLED`. `--purge`는 저널·릴리스에 더해 풀어 둔 드라이버·명령 링크 팩(`/opt/iiot/drivers`, `/opt/iiot/cmdlinks`), 명령 이력(`/var/lib/iiot/cmd`), 로컬 버스 계정 보관소, `iiot-edge` 프로젝트의 Docker 볼륨까지 지우고 명령 스위치를 `disabled`로 되돌린다 (신뢰 앵커와 감사 기록은 남긴다). 엣지 ID를 그대로 쳐야 진행 (`--yes`는 스크립트용) | 33 확인 문구 불일치 |
| `endpoint set [--registry H] [--ra URL]` | 사이트 주소 변경 | 새 주소를 검증한 뒤 `agent.yaml`을 바꾼다 | 31 검증 실패 (`agent.yaml` 그대로) |

![unenroll --help](img/edge/cli-help-unenroll.png)

---

## 3. 일상 점검

### 3.1 `status` — 한 번에 보기

```bash
sudo iiot-agent status            # 0 = RUNNING 이고 모든 컨테이너 healthy, 1 = 그 밖
sudo iiot-agent status --json     # 감시 스크립트용 (edgeStatus 에 상태 파일 내용 포함)
sudo iiot-agent status --watch    # 계속 갱신
```

![iiot-agent status](img/edge/cli-status.png)

| 줄 | 읽는 법 |
|---|---|
| `state` | 아래 상태 표 |
| `deployRev` / `configRev` / `ring` | 적용 중인 공통 번들·엣지 설정 다이제스트, 링 |
| `certificate` | 잔여일, 만료 시각, 자동 갱신 실패 횟수 |
| `container …` | Compose 서비스마다 상태·헬스·재시작 횟수 |
| `drivers`, `cmdlinks` | 적용된 팩 다이제스트 |
| `syncResult`, `nextSync` | 마지막 동기화 결과(auto/manual), 다음 자동 동기화 |
| `failed` | 실패한 조합·드라이버·명령 링크 수와 거부한 번들 수 (아래 주의) |
| `cmdSwitch` | 로컬 명령 스위치 |
| `journal` | 저널 상태, 밀린 행, 잔여 시간(`remainH`), 브로커 연결 |
| `device …` | 장치별 드라이버, 연결, 태그 GOOD/전체, 초당 건수, 오류 수 |
| `lastLocalOp` | 마지막 변경 명령 (시각·계정·명령·결과) |

상태 (`state`)

| 상태 | 뜻 | 할 일 |
|---|---|---|
| `UNENROLLED` | 등록 전이거나 `unenroll` 뒤. 인증서가 없고 데몬은 대기만 한다 | `enroll --site 주소` + 등록 코드 (2장) |
| `ENROLLED` | 인증서는 받았으나 첫 적용 전이거나 첫 적용이 실패 | `sync`, 실패면 `logs` |
| `SYNCING` | 동기화·적용 중 | 기다린다 (잠금 23) |
| `RUNNING` | 정상 | — |
| `DEGRADED` | unhealthy·정지 컨테이너가 있거나, 인증서 잔여 7일 이하이거나, 로컬 버스 재적재에 실패 | `container` 줄, `cert show`, `logs` |
| `ROLLED_BACK` | 적용이 헬스 게이트에서 실패해 직전 조합으로 되돌림 | `logs`로 원인 → 고친 뒤 `sync --retry-failed` 또는 새 버전 게시 |
| `CONFIG_INVALID` | 받은 엣지 설정이 검사(구조·공통·팩 스키마)에 걸려 적용하지 않음. **기존 조합으로 계속 돈다** | `sync` 출력의 장치·경로별 사유 → 콘솔 D4에서 고쳐 다시 게시 (8.3) |

> 화면의 `failed 실패 1`은 찍을 때(에이전트 2.0.0) `state.json`의 `failedDrivers`에 `demo` 드라이버의 옛 실패 기록이 남아 있던 것이다. 이 결함은 고쳤다: 2.0.0 후속 수정부터 그 다이제스트의 적용이 성공하면 실패 기록을 지우므로, 재시도로 성공한 뒤에는 개수가 0으로 돌아간다. 실패 개수가 남아 있으면 실제로 실패한 조합·팩이 있다는 뜻이다. `ui` 동기화 화면(`s`)의 `실패 드라이버`·`실패 명령 링크` 줄로 어느 것인지 확인한다.

> `remainH=9999.0`(ui 저널 화면의 `버퍼 잔여 9999h 이상`)은 상한값이다. C03은 "남은 디스크(파티션 95%까지) ÷ 최근 저널 쓰기 속도 × 1.5"로 시간을 어림하고 9999에서 자른다. 쓰기가 0이거나 디스크가 넓으면(개발 PC는 여유 800GiB 이상) 늘 9999.0이 된다. "9999시간 이상"으로 읽는다. 보존 기간(`retainHours` 72)은 이 값에 들어가지 않는다.

### 3.2 관리 화면 `ui`

```bash
sudo iiot-agent ui              # 전체 화면, 2초마다 다시 그림. 80×24 에서 잘리지 않는다
sudo iiot-agent ui --lang en    # 영어 화면으로 시작 (환경변수 IIOT_UI_LANG=en 도 같다. 화면에서는 L)
iiot-agent ui --once            # 홈 화면을 색 없이 한 번 출력 (터미널이 아니어도 같다), 종료 0
```

예전 문서의 "대시보드"가 이 화면이다. `sudo`로 실행해야 변경 조작(동기화, 롤백, 인증서 갱신, 재시작, 명령 스위치)이 메뉴에 보이고 동작한다. 일반 계정이면 키 막대 끝에 `(조회 전용)`이 붙고 조회만 된다.

![ui 홈 (100×30). 시작할 때 첫 컨테이너가 선택돼 있다](img/edge/ui-home.png)

홈은 위에서부터 머리줄, **에이전트**, **호스트**, **컨테이너**, **이벤트**, 키 막대다. 영역을 옮겨 다니는 Tab은 없다. ↑↓는 컨테이너 표에서만 움직이고, 나머지는 키 하나로 바로 연다.

| 구역 | 줄 | 보여 주는 것 | 출처 |
|---|---|---|---|
| 머리줄 | | 화면 이름, 엣지 ID @ 사이트(인증서 OU), 에이전트 버전(`dev`는 개발 빌드), 시각 | `agent.yaml`, 인증서 |
| 에이전트 | 상태 | `RUNNING`·`DEGRADED`(사유)·`ROLLED_BACK`·`CONFIG_INVALID`(거부한 설정과 사유)·`UNENROLLED`. 실패·거부로 기록된 조합이 있으면 `실패·거부 N` | `state.json` |
| | 데몬 | `iiot-agent run`이 떠 있는지. `[systemd]`는 서비스 유닛, `[process]`는 그냥 띄운 프로세스(개발 엣지). `중지`면 자동 동기화·헬스 감시·인증서 갱신이 돌지 않는다 | `/proc` |
| | 릴리스 | 번들 버전(폭 96칸 이상일 때)과 다이제스트, 설정 다이제스트, 링 | `state.json` |
| | 인증서 | 남은 날 수와 만료일. 30일 이하 노랑, 7일 이하 빨강. 갱신 실패 횟수 | 인증서 파일 |
| | 동기화 | 마지막 동기화가 끝난 뒤 지난 시간과 결과, 다음 자동 실행까지, 주기 | `state.json`, `agent.yaml` |
| | 마지막 적용 | 결과(`ok`·`rolled_back`·`failed`), 시각, 릴리스 다이제스트. 실패면 사유 | `state.json` |
| | 저널 | 저널 상태(`LIVE`·`HOLD`·`REPLAY`·`CONGESTED`), 브로커 연결, 미전송 행 수(버퍼 크기), 버림 누계. 혼잡 모드가 S1 이상이면 `모드`. 자세한 것은 `u` | `edge-status.json` |
| | 레지스트리 | 레지스트리 미러와 RA 주소 | `agent.yaml` |
| 호스트 | | CPU·메모리·디스크(`/`)·저널 파티션 사용률(80% 이상 노랑, 90–95% 이상 빨강), 시각 차이, Docker 버전, 지표가 쓰인 뒤 지난 시간 | `host-metrics.json` (데몬이 20초마다) |
| 컨테이너 N | | 서비스, 상태, 헬스, 재시작 누계, 수집 서비스가 맡은 설비(끊긴 설비는 `PLC-03(끊김)`) | Docker, `edge-status.json`, 엣지 설정 |
| 이벤트 | | 화면을 띄운 뒤 일어난 일 (아래) | 화면이 2초마다 비교 |

상태는 색과 함께 항상 글자(`healthy`, `연결`/`끊김`, `HOLD`)로도 쓴다. 터미널이 아니면 `--once`와 같이 글자로 한 번 나온다. `--once`는 컨테이너가 많으면 줄을 늘려 모두 보여 준다. 이벤트가 없을 때는 그 자리에 마지막 로컬 조작(감사 기록의 마지막 줄 요약)이 나온다.

![ui --once (80열, 색 없음)](img/edge/cli-ui-once.png)

80×24처럼 낮은 화면에서는 컨테이너 표가 줄어든다(↑↓로 넘겨 본다). 이벤트 칸은 2줄 이상 남긴다. 키 막대는 폭에 맞춰 두 줄로 접힌다.

#### 이벤트

화면이 떠 있는 동안만 기억한다(최근 200건). 화면을 닫으면 사라지므로 기록이 필요하면 에이전트 로그(`a`)와 감사 기록을 본다.

| 적히는 것 | 예 |
|---|---|
| 화면 시작 | `관리 화면 시작 (사용자 root). 변경 조작은 감사 기록에 남는다` |
| 이 화면에서 한 조작의 시작·결과와 그동안의 에이전트 로그 | `지금 동기화`, `적용 시작: deployRev=… configRev=…`, `상태: RUNNING`, `동기화 완료`, `진단 파일: /tmp/iiot-diag-….tar.gz` |
| 데몬이나 다른 터미널이 바꾼 것 (2초마다 비교) | `상태: RUNNING → DEGRADED`, `컨테이너 cmd: running/healthy → running/unhealthy`, `컨테이너 uplink 재시작 (누계 2)`, `동기화 (auto): 실패 — …`, `적용 ok: 릴리스 … 설정 …`, `인증서 교체: 일련번호 …` |
| 수집·전송 변화 | `저널: LIVE → HOLD (미전송 120)`, `사이트 브로커 끊김 (데이터는 저널에 쌓인다)`, `설비 PLC-03 끊김 (사유)`, `상태 정보 지연: …` |
| 명령 | `로컬 명령 스위치: 켜짐`, `명령 c0ffee00 REJECTED E_LOCAL_DISABLED` |

색은 초록(정상 복귀·완료), 노랑(주의), 빨강(실패·끊김), 청록(조작 시작)이다. 변경 없이 끝난 자동 동기화(5분마다)는 적지 않는다.

#### 키

| 키 | 동작 | 권한 |
|---|---|---|
| ↑ ↓ | 컨테이너 선택 | |
| Enter | 선택한 컨테이너의 상세 | |
| `s` | 동기화 화면. 그 안에서 `s` 지금 동기화, `b` 롤백 | 조회는 누구나, 실행은 root |
| `b` | 직전 릴리스로 롤백 (y/N) | root |
| `n` | 인증서 화면. 그 안에서 `r` 지금 갱신 (y/N, 엣지당 1시간 3회) | 조회는 누구나, 갱신은 root |
| `r` | 선택한 컨테이너 재시작 (컨테이너 이름을 입력. `cmd`는 경고 한 번 더) | root |
| `l` | 선택한 컨테이너의 로그. 2초마다 다시 읽는다 | |
| `u` | 저널·업링크 상세 | |
| `c` | 명령 화면. 그 안에서 `t` 로컬 명령 스위치 켜기/끄기 (y/N) | 조회는 누구나, 전환은 root |
| `a` | 에이전트(데몬) 로그 | |
| `d` | 진단 파일 만들기 (`/tmp/iiot-diag-YYYYMMDD-HHMMSS.tar.gz`). 경로가 이벤트에 남는다 | |
| `L` | 한국어 ↔ English | |
| `?` | 도움말 | |
| Esc / `q` | 뒤로 / 끝내기 (Ctrl-C도 끝내기) | |

root가 아니면 `b`·`r`과 화면 안의 실행 키는 막대에 보이지 않고, 눌러도 "변경 조작은 root 권한이 필요하다"만 나온다. 변경 조작은 모두 `/var/log/iiot-agent-audit.log`에 `ui sync`·`ui rollback`·`ui renew`·`ui restart 서비스`·`ui cmd-switch on|off`로 남는다.

![도움말 화면 (?)](img/edge/ui-help.png)

#### 컨테이너 상세 (Enter)

이미지 다이제스트, 시작 시각, 헬스 이력(ui가 떠 있는 동안), CPU·메모리 추이(`docker stats`), 서비스별 지표, 최근 로그. `l`은 로그 전체 화면, `r`은 재시작.

![컨테이너 상세 — uplink (저널 상태, 미전송, 미확인, 마지막 전송)](img/edge/ui-service.png)

수집 컨테이너(`collector-{드라이버}`)에는 드라이버 팩(버전, 다이제스트, 검수)과 설비마다 연결, 마지막 수집, 태그 GOOD/전체, 건/초, 오류 수, 최근 오류 사유, 엔드포인트, 수집 주기, 태그 목록, 연결 이력(ui 실행 중 바뀐 것)이 나온다. 예전 화면의 장치 상세가 여기로 들어왔다.

![컨테이너 상세 — collector-opcua (설비 PLC-03)](img/edge/ui-service-collector.png)

`cmd`에는 받은·검증·거부 명령 수와 최근 명령이, `health`에는 마지막 `_sys` 발행과 섀도 버전이 나온다. `localbus`의 접속 수·큐·폐기 수는 상태 파일에 값이 없다.

![컨테이너 로그 (l)](img/edge/ui-service-logs.png)

재시작은 컨테이너 이름을 그대로 입력해야 실행된다. 이름이 다르거나 Esc면 하지 않는다.

![r 재시작 — 이름을 묻는다 (Esc 로 취소했다)](img/edge/ui-restart-prompt.png)

#### 동기화 화면 (`s`)

현재 조합(릴리스·설정·드라이버·**명령 링크** 다이제스트), 직전 릴리스(롤백 대상), 대기 중인 조합, 실패·거부로 기록된 릴리스·드라이버·명령 링크, 다음 자동 실행, 최근 10회 결과.

![동기화 화면 (현재 조합, 직전 릴리스, 최근 10회)](img/edge/ui-sync.png)

`s`를 누르면 확인을 묻는다. `y`면 단계 목록(설정 수신 → 서명 → 번들 → 드라이버 → 명령 링크 → 정책 → 렌더링 → 이미지 받기 → 기동 → 헬스 게이트)과 함께 진행하고, 그 밖의 키나 Esc면 취소한다. 끝나면 변경 요약과 결과가 나오고 Esc로 돌아간다. CLI `sync`와 같은 동작이다(4.1).

![s 지금 동기화 — 확인을 묻는다 (Esc 로 취소했다)](img/edge/ui-sync-prompt.png)

`b`(홈에서도 된다)는 직전 릴리스 다이제스트를 보여 주며 묻는다. `y`면 CLI `rollback`과 같이 직전 조합으로 다시 올리고 상태가 `ROLLED_BACK`이 된다(4.2). 직전 릴리스가 없으면 묻지 않고 "되돌릴 직전 릴리스가 없다"고 알린다.

![b 롤백 — 확인을 묻는다 (Esc 로 취소했다)](img/edge/ui-rollback-prompt.png)

#### 인증서 화면 (`n`)

`cert show`와 같은 내용에 갱신 이력, 다음 자동 확인 시각. root면 `r`로 지금 갱신한다(4.3과 같다. uplink가 재시작된다).

![인증서 화면](img/edge/ui-cert.png)

#### 저널·업링크 화면 (`u`)

저널 상태, 전송 모드(S0–S3), 사이트 브로커 연결과 주소, 호스트 STATE, 미전송 행 수와 가장 오래된 행의 나이, 미확인 수, 버퍼 크기·잔여 시간, 초당 전송, 마지막 전송, 버림 누계, 전송 완료 시점, 저널 파티션 사용률과 경로. 아래에 상태 읽는 법이 붙는다.

![저널·업링크 화면 (u)](img/edge/ui-journal.png)

#### 명령 화면 (`c`)

로컬 명령 스위치(켜짐/꺼짐과 그 뜻), `cmd` 컨테이너 상태, 받은·검증·거부 명령 수(C04 기동 이후), 최근 명령(ID 앞 8자, 단계, 사유 코드), 적용된 명령 링크(이름, 버전, 다이제스트, 물린 설비).

![명령 화면 (c)](img/edge/ui-cmd.png)

root면 `t`로 스위치를 바꾼다(y/N). `local cmd-switch on|off`와 같은 규칙이다: **원격(SSH) 세션에서는 거부된다**(종료 32에 해당하는 사유가 이벤트에 빨갛게 남는다). 엣지 PC 콘솔에서만 바꿀 수 있다(6.2).

#### 에이전트 로그 (`a`)

데몬 로그의 마지막 부분을 2초마다 다시 읽는다. `iiot-agent logs`와 같은 곳이다(systemd면 저널, 개발 엣지는 `/var/log/iiot-agent.log`).

![에이전트 로그 (a). 찍기 직전에 에이전트를 새 빌드로 바꿔서 종료·시작 줄이 보인다](img/edge/ui-agent-log.png)

#### English (`L`)

`L`을 누를 때마다 한국어와 영어가 바뀐다. 구역 이름, 이름표, 상태 낱말, 키 막대, 물음, 이벤트가 바뀐다. 에이전트가 만든 글(오류 사유, 로그 줄, 인증서 내용)은 한국어 그대로다. `--lang en`이나 `IIOT_UI_LANG=en`으로 처음부터 영어로 띄울 수 있고 `--once`에도 적용된다.

![영어 홈 화면 (L)](img/edge/ui-home-en.png)

### 3.3 상태 파일과 "상태 정보 지연"

- C15는 컨테이너 내부망에 붙지 않는다. 수집·업링크 값은 C05(`health`)가 5초마다 쓰는 `/run/iiot/status/edge-status.json`에서 읽는다.
- 이 파일의 `ts`가 **15초보다 오래됐거나 파일이 없으면** `ui`·`status`는 수집·업링크 값 대신 "**상태 정보 지연**"을 표시한다 (`status --json`의 `edgeStatusStale: true`). 오래된 값을 정상처럼 보여 주지 않기 위해서다. `ui`에서는 홈의 `저널` 줄, 저널·업링크 화면, 명령 화면, 수집·uplink·cmd·health 컨테이너 상세의 지표 자리에 나오고, 컨테이너 표의 `설비` 칸은 엣지 설정에 적힌 설비 이름만 보여 준다(연결 여부 없음). 컨테이너 표(Docker), 호스트 구역, 인증서·동기화는 계속 갱신된다. 이벤트에 `상태 정보 지연: …`이 한 줄 남고, 돌아오면 `상태 정보 복구`가 남는다.
- 보이면: `health` 컨테이너가 healthy인지(컨테이너 표), `iiot-agent logs health --tail 50`. `health`가 멈췄으면 ui에서 `health`를 고르고 `r`로 재시작한다.
- `localbus` 상세의 접속 수·큐·폐기 수는 상태 파일에 값이 없어 "정보 없음"이다.
- uplink 상세의 `초당 전송 0.0`·`마지막 전송 -`는 지금 늘 이렇게 나온다. C03이 `sentPerSec`·`lastSentTs`를 내보내지 않아 C05가 기본값을 쓴다 (문제 해결 표의 "알려진 표시 문제").

### 3.4 매일 볼 것 (체크리스트)

| 확인 | 정상 | 이상하면 |
|---|---|---|
| `status` 종료 코드 | 0 | 1이면 `container` 줄에서 unhealthy·정지 서비스를 찾는다 |
| 데몬 (ui 홈) | `실행 중` | `중지`면 `systemctl status iiot-agent`, 에이전트 로그(`a`) |
| 장치 | 모두 `connected`, 태그 GOOD = 전체 (ui 컨테이너 표의 `설비`에 `(끊김)` 없음) | 수집 컨테이너 상세의 최근 사유, `logs collector-{드라이버}` |
| 저널 | `LIVE`, 미전송(밀린 행) 0 근처, 버림 0 | `HOLD`면 브로커 연결·인증서, `REPLAY`는 복귀 중(정상). ui `u` |
| 호스트 (ui 홈) | 디스크·저널 파티션 80% 미만, 시각 차이 1초 이내, 지표 1분 이내 | 디스크 정리, NTP(chrony), 데몬 |
| 인증서 | 잔여 30일 초과 | 30일 이하인데 줄지 않으면 `renew failures`·로그 |
| 동기화 | 마지막 성공, 다음 자동 실행 5분 이내 | 8장 종료 코드 표 |
| 명령 스위치 | 현장 정책대로 (기본 꺼짐) | 6장 |

---

## 4. 동기화·갱신

### 4.1 `sync` — 지금 맞추기

데몬은 마지막 동기화(수동 포함)가 끝난 시각 + 5분마다 자동으로 동기화한다. 콘솔에서 설정을 게시한 뒤 바로 반영하려면 엣지에서 `sync`(또는 ui `s` → `s`)를 실행한다. 사이트 콘솔에서 원격으로 실행하는 경로는 없다.

```bash
sudo iiot-agent sync                    # 0 / 20 / 21 / 23
sudo iiot-agent sync --check            # 바뀔 것만 본다: 0 변경 없음, 1 변경 있음, 20
sudo iiot-agent sync --retry-failed     # 실패·거부로 기록된 조합도 다시 시도
sudo iiot-agent sync --json             # 변경 요약을 JSON 으로
```

단계는 10개다: 설정 수신 → 서명 → 번들 → 드라이버 → 명령 링크 → 정책(R1–R13, 팩 스키마) → 렌더링 → 이미지 받기 → 기동 → 헬스 게이트. 변경이 없으면 6단계에서 끝나고 "변경 없음"과 상태를 출력한다.

![iiot-agent sync (변경 없음)](img/edge/cli-sync.png)

변경이 있으면 요약에 번들·설정 다이제스트, 프로파일, 드라이버 추가·제거·갱신, 바뀐 장치, 다시 만들 서비스가 나온다. 재시작 범위는 바뀐 만큼이다: 설정만 바뀌면 바뀐 장치의 `collector-{드라이버}`, 명령이 걸린 장치면 `cmd`, `uplink` 설정이 바뀌면 `uplink`. 드라이버를 추가해도 다른 컨테이너는 재시작하지 않는다(로컬 버스는 SIGHUP으로 계정을 다시 읽는다). 번들이 바뀌면 `/opt/iiot`를 마운트한 컨테이너 전부.

`--check`는 상태·링크·컨테이너를 바꾸지 않는다 (검증을 통과한 아티팩트는 디스크에 풀어 둔다). 게시 직후 "무엇이 바뀔지"를 보거나 감시 스크립트에서 쓴다.

![iiot-agent sync --check](img/edge/cli-sync-check.png)

![sync --help](img/edge/cli-help-sync.png)

#### 실패한 조합과 `--retry-failed`

- 적용 단위는 (공통 번들, 엣지 설정, 드라이버들, 명령 링크들) 조합이다. 헬스 게이트에서 실패한 조합·드라이버·명령 링크는 `state.json`(`failed`, `failedDrivers`, `failedCmdLinks`)에 적고 **같은 다이제스트를 다시 시도하지 않는다.** 서명·정책에 걸린 번들은 `rejected`에 사유와 함께 적는다.
- 이때 `sync`는 20으로 끝나고 요약에 `… failed the health gate before; not retried` 같은 문구가 나온다 (ui 동기화 화면의 최근 10회에도 같은 요약이 남는다).
- 원인을 고쳤으면(설비 연결, 자원 등) `sync --retry-failed`로 같은 조합을 다시 시도한다. 고칠 것이 팩이면 새 버전을 게시하는 편이 낫다 (새 다이제스트는 기록과 상관없이 시도한다).
- 엣지 설정이 무효(CONFIG_INVALID)면 그 다이제스트도 다시 받지 않는다. 콘솔에서 고쳐 다시 게시하거나 `--retry-failed`.

### 4.2 `rollback`

```bash
sudo iiot-agent rollback     # 0 / 22 롤백 불가(직전 릴리스 없음) / 23
```

직전 조합으로 다시 렌더링하고 올린다. 상태는 `ROLLED_BACK`. ui에서는 `b`(y/N 확인)가 같은 일을 한다. 직전 릴리스가 무엇인지는 ui 동기화 화면의 `직전 릴리스` 줄에서 본다. 드라이버·명령 링크 하나만 되돌리려면 5장의 `driver rollback`·`cmdlink rollback`.

### 4.3 `renew` — 인증서 지금 갱신

```bash
sudo iiot-agent renew            # 잔여일과 무관하게 지금 (0 / 12 / 23 / 24)
sudo iiot-agent renew --if-due   # 잔여 30일 이하일 때만 (데몬이 쓰는 방식)
sudo iiot-agent renew --rekey    # 새 키로 (실패하면 이전 키로 되돌림)
```

![renew --help](img/edge/cli-help-renew.png)

- 같은 키로 `simplereenroll`(현재 인증서로 mTLS) → 파일 교체 → `uplink` 재시작. 재시작 동안 데이터는 로컬 버스·저널에 남는다.
- **C20은 엣지당 1시간 3회까지만** 갱신한다. 넘으면 종료 24이고 기존 인증서를 그대로 둔다. 1시간 뒤 다시 한다.
- 데몬은 24시간마다 확인해 잔여 30일 이하면 자동 갱신한다. 실패하면 `certRenewFailures`가 늘고, RA 503이면 5분 뒤 다시 한다.
- 갱신 이력은 `state.json`의 `renewHistory`, ui 인증서 화면(`n`)의 "갱신 이력". ui에서는 인증서 화면의 `r`이 지금 갱신이다. (이 매뉴얼을 만들 때는 갱신 횟수 제한 때문에 `renew`를 실행하지 않았다. 그래서 화면의 갱신 이력이 비어 있다.)

### 4.4 잠금과 종료 코드 23·24

- 동기화·적용·롤백·갱신·`endpoint set`·`reenroll`·`unenroll`·`driver rollback`은 `/run/iiot/agent.lock` 하나를 데몬과 같이 쓴다.
- CLI는 30초까지 기다리고, 못 잡으면 **종료 23** ("다른 작업 진행 중")으로 끝난다. 자동 동기화가 도는 중이면 잠시 뒤 다시 실행한다. 데몬은 끝까지 기다리고, 기다리는 사이 수동 동기화가 끝났으면 자동 동기화를 건너뛴다.
- **24**는 갱신 횟수 제한(EST 429)이다. 기존 인증서는 유효하므로 급하지 않다.
- 변경 명령은 모두 `/var/log/iiot-agent-audit.log`에 JSON 한 줄(`ts, user, op, args, result`)로 남는다. `user`는 `SUDO_USER`가 있으면 그 계정이다. 마지막 변경은 `status`의 `lastLocalOp`와 사이트의 `_sys/last_local_op`로도 보인다.

```
{"ts":"2026-12-31T07:48:22Z","user":"root","op":"sync","args":["sync"],"result":"ok"}
```

---

## 5. 드라이버와 명령 링크 운영 (플랫폼 운영자)

팩은 엣지 설정의 `drivers`·`commandLinks`에 이름을 적으면 엣지가 `iiot/edge-driver/{이름}`·`iiot/edge-cmdlink/{이름}`의 `version` 태그(없으면 엣지의 `ring` 태그)를 받아 온다. 서명은 번들의 `trust/driver-sign-*.pub`로만 검증한다(번들 키로 서명한 팩은 거부). 팩을 만드는 쪽은 [수집 드라이버 개발 안내서](../guides/driver-developer-guide.md)·[명령 링크 개발 안내서](../guides/cmdlink-developer-guide.md)를 본다.

### 5.1 조회

```bash
sudo iiot-agent driver ls [--json]      # 이름, 버전, 다이제스트, 검수, 컨테이너 상태
sudo iiot-agent driver show NAME        # 서명 검증 결과, 물린 장치, driver.yaml 원문
sudo iiot-agent cmdlink ls [--json]     # + cmd 상태, 장치
sudo iiot-agent cmdlink show NAME
```

![driver ls](img/edge/cli-driver-ls.png)

![driver show opcua](img/edge/cli-driver-show.png)

![cmdlink ls](img/edge/cli-cmdlink-ls.png)

![cmdlink show opcua](img/edge/cli-cmdlink-show.png)

- 검수: 수집 드라이버는 `review.reviewers ≥ 1`, 명령 링크는 **2인 이상**이어야 받는다.
- 자원 상한: 드라이버 cpus 1.0·memory 1g, `native: false`.

### 5.2 되돌리기 `driver rollback` / `cmdlink rollback`

```bash
sudo iiot-agent driver rollback opcua      # 그 드라이버만 직전 다이제스트로 (22 = 직전 버전 없음)
sudo iiot-agent cmdlink rollback opcua     # 그 명령 링크만 직전 다이제스트로 (22)
```

드라이버·링크별로 현재와 직전 다이제스트만 남는다. 거부 목록에 오른 직전 다이제스트로 되돌리는 것을 막지는 않으니 `driver show`로 확인하고 쓴다.

### 5.3 개발 빌드의 로컬 설치 `install --dev`

```bash
sudo iiot-agent driver install --file /tmp/acme.tar.gz --dev       # 무서명 수집 드라이버 팩
sudo iiot-agent cmdlink install --file /tmp/mylink.tar.gz --dev    # 무서명 명령 링크 팩
```

개발 빌드에서 `--dev`일 때만 동작한다 (운영 빌드에는 없다). 로컬 설치한 팩이 레지스트리 팩보다 우선하고, `driver show`에 "서명 없음 (개발 빌드 로컬 설치)"로 나온다. 엣지 설정에 그 이름이 있어야 쓰인다.

### 5.4 팩이 거부되거나 헬스 게이트에서 실패하면

| 상황 | 엣지가 하는 일 | 코드 | 확인 |
|---|---|---|---|
| 팩 서명 없음·번들 키 서명·종류 어긋남(드라이버 저장소에 명령 링크 팩 등)·매니페스트 오류·스키마 없음·거부 목록·`minHostVer`/`minCmdVer` 초과 | 디스크에 풀지 않고 `rejectedDrivers`/`rejectedCmdLinks`에 사유. 지금 쓰는 다이제스트 유지 (대신할 것이 없으면 조합 전체를 적용하지 않고 기존 수집 유지) | 20 | `sync` 출력, `state.json` |
| 엣지 설정이 팩 스키마 위반 (예: `params.security` 값이 틀림) | 적용하지 않고 CONFIG_INVALID, 기존 조합 유지. 장치·경로별 사유 | 20 | `sync` 출력의 사유, 콘솔 D4 검증 |
| 드라이버 갱신 뒤 헬스 게이트에서 **바뀐 드라이버 서비스만** 실패 | 그 드라이버만 직전 다이제스트로 되돌리고(새 드라이버면 뺌) `failedDrivers`에 기록. 다른 컨테이너 무중단, `lastApply.result=partial` | 21 | `logs collector-{이름}` |
| 명령 링크 갱신 뒤 **`cmd`만** 실패 | 이번에 바뀐 링크를 직전 다이제스트로 되돌리고 `failedCmdLinks`. 수집 무중단 | 21 | `logs cmd` |
| 번들·설정 변경 뒤 헬스 게이트 실패 | 직전 릴리스로 롤백, `ROLLED_BACK` (첫 적용이면 ENROLLED) | 21 | `logs`, `status` |
| 로컬 버스 재적재 실패 (SIGHUP도, 대체 재시작도 안 됨) | 헬스 게이트 실패와 같이 실패 기록을 남기고 직전 조합으로 롤백. 되돌릴 조합이 없으면 `DEGRADED` | 21 | `logs localbus`, 에이전트 로그 |

헬스 게이트 시간은 `agent.yaml`의 `healthGateSeconds`(enroll `--health-gate`, 기본 120초, 개발 엣지 쌍은 240초)다.

---

## 6. 명령 스위치와 명령 흐름

### 6.1 명령이 PLC까지 가는 길

요청 시스템 → (C10 명령 서비스, 1차에는 없음) → Kafka `iiot.cmd.request.{site}` → 브리지 C07 → 사이트 브로커 `iiot/v1/{G}/{E}/cmd/req` → 엣지 C03 → `local/v1/cmd/req` → **C04 G4 검증** → 명령 링크 팩 → PLC 명령 영역 핸드셰이크 → ACK가 거꾸로 올라간다. 명령·ACK는 저널을 거치지 않고, 늦게 온 명령은 TTL로 버린다.

C04 단계: `RECEIVED` → G4 검증 → 핸드셰이크(ACK·NAK 대기 2초 → DONE 대기 10초) → `EXECUTED`(PLC가 DONE을 올린 뒤) → 대상 태그 재읽기 → `VERIFIED` 또는 `E_READBACK`. 앞 명령의 ACK·NAK·DONE이 ACK 대기 시간(`ackTimeoutMs`, 기본 2초) 안에 내려가지 않으면 새 명령을 PLC에 쓰지 않고 `E_PLC_TIMEOUT`으로 끝낸다 (이 경우 PLC는 실행하지 않았다). 장치마다 한 번에 한 명령만 실행하고, 기다리다 TTL이 지나면 `EXPIRED`.

| G4 # | 검사 | 실패 사유 코드 |
|---|---|---|
| 1 | JWS 서명과 `kid`가 `/etc/iiot/trust/cmd-sign-*.pub`와 맞는가 | `E_SIG` |
| 2 | 대상 site·엣지·장치가 자기 것인가 | `E_TARGET` |
| 3 | `expiresAt`이 지나지 않았는가 (엣지 시계) | `E_EXPIRED` |
| 4 | 처리한 적 없는 `commandId`인가 (24시간) | `E_DUP` |
| 5 | **로컬 명령 스위치가 켜져 있는가** | `E_LOCAL_DISABLED` |
| 6 | 명령 코드와 값이 엣지 설정 화이트리스트 범위 안인가 | `E_WHITELIST` |
| 7 | `precondition`의 현재값 조건이 맞는가 | `E_PRECONDITION` |
| PLC | NAK (PLC가 거부, `plcReason`에 PLC 사유) / 2초 무응답 / 재읽기 불일치 | `E_PLC_REJECT` / `E_PLC_TIMEOUT` / `E_READBACK` |

G4에서 걸린 명령은 PLC에 쓰지 않는다.

### 6.2 로컬 명령 스위치 `local cmd-switch`

현장에서 원격 명령을 받을지를 엣지 PC 앞에서 정하는 스위치다. 꺼져 있으면 모든 명령이 `REJECTED E_LOCAL_DISABLED`다. C04는 명령마다 파일(`/etc/iiot/local/cmd-switch`)을 읽으므로 바로 반영된다.

```bash
sudo iiot-agent local cmd-switch show    # enabled | disabled
sudo iiot-agent local cmd-switch on      # 32 = 원격 세션에서는 거부 (SSH 환경변수, 부모 프로세스의 sshd, logind 원격 세션)
sudo iiot-agent local cmd-switch off
```

![local cmd-switch show](img/edge/cli-cmd-switch-show.png)

- `SSH_CONNECTION`·`SSH_CLIENT`·`SSH_TTY` 중 하나라도 있으면 종료 32로 거부한다. 엣지 PC의 로컬 콘솔에서 실행한다 (실제 로그인 방식이 아니라 환경변수로만 판별한다).
- 원격 세션 판별은 세 가지를 본다: SSH 환경변수, 부모 프로세스 사슬의 `sshd`(`sudo`가 환경변수를 지워도 잡힌다), systemd-logind 세션의 `REMOTE=1`. 단위 시험으로만 확인했고 실제 SSH 세션에서 돌려 본 기록은 없다.
- 바꾸면 감사 기록에 남고, 상태는 `status`의 `cmdSwitch`, ui 명령 화면(`c`)의 "로컬 명령 스위치", 사이트의 `_sys/cmd_local_enabled`로 보인다. ui 명령 화면의 `t`로도 바꿀 수 있다(root, y/N, 원격 세션은 같은 규칙으로 거부).
- 설치 직후에는 꺼져 있다 (deb·골든 이미지가 `disabled`로 만든다. 다시 설치해도 이미 있는 파일은 그대로 둔다). 켜는 것은 현장 승인 뒤 엣지 PC 앞에서만 한다.
- 개발 엣지 쌍은 꺼진 채로 띄운다 (`edges.sh up --cmd-enabled`면 켜고 시작). `integration/edges.sh cmd-switch EDGE on|off`는 파일을 직접 쓰므로 감사 기록에 남지 않는다.

### 6.3 결과 읽기 — 실제 예

개발 환경에서 `iiot-kafka testkit cmd-pub --dev`로 `PLC-03`의 `weld/current_sp`(명령 코드 1201)에 값을 네 번 보냈다.

| 시각 (UTC) | 조건 | 결과 |
|---|---|---|
| 08:19:30 | 스위치 꺼짐 | `REJECTED E_LOCAL_DISABLED` (PLC에 쓰지 않음) |
| 08:20:00 | 스위치 켬, 시뮬레이터에 `cmdReject`(사유 3) 장애 주입 | `REJECTED E_PLC_REJECT`, PLC NAK 사유 3 |
| 08:20:19 | 장애 해제, 값 240.0 | `VERIFIED` (재읽기 240.0) |
| 08:21:56 | 스위치 다시 끔 | `REJECTED E_LOCAL_DISABLED` |

엣지에서는 `cmd` 로그에 한 줄씩 남는다. **PLC 사유 번호는 로그에만 있다**: `rejected by PLC, reason 3`. ui·`status --json`의 최근 명령에는 단계와 사유 코드(`E_PLC_REJECT`)까지만 나온다. 위로 올라가는 `cmd/ack`에는 `plcReason` 필드로 실린다.

![cmd 로그 — 거부·PLC 거부·검증 (마지막 줄은 다른 시험에서 온 명령)](img/edge/cli-logs-cmd.png)

설비 쪽(개발 환경은 설비 호스트의 시뮬레이터 화면 `http://localhost:8191`, "명령 로그")에서는 PLC가 받은 요청과 판정이 보인다. `E_LOCAL_DISABLED`로 막힌 명령은 PLC까지 오지 않으므로 여기에 없다.

![시뮬레이터 명령 로그 — 거부(사유 3)와 수락 (시각은 KST)](img/edge/sim-commands.png)

#### PLC 사유 번호 (NAK reason)

사유 번호는 PLC가 정한다(계약은 `CMD_REASON` UInt16 자리만 정함). 스펙 01 시뮬레이터 기준은 다음과 같고, 실제 설비는 설비 담당의 사유표를 본다.

| 사유 | 시뮬레이터 판정 | 현장에서 볼 것 |
|---|---|---|
| 3 | 인터록: 설비가 운전 상태가 아님 (PLC-03 `Run.State != 1`) | 설비 상태·모드. 설비가 준비되면 **새 명령**으로 다시 (같은 `commandId`·`CMD_SEQ`는 직전 결과를 돌려받는다) |
| 4 | 값이 설비 범위 밖 (1201은 80–320) | 화이트리스트와 설비 범위가 맞는지 |
| 5 | 명령으로 쓸 수 없는 명령 코드 | 엣지 설정 화이트리스트의 `commandCode` |
| 9 | `HB_EDGE`가 5초 넘게 바뀌지 않음 | `cmd` 컨테이너·명령 링크 연결 (`logs cmd`의 `command link … connected`) |

다른 사유 코드: `E_PLC_TIMEOUT`은 2초 안에 ACK·NAK가 없음(PLC 무응답·통신), `E_READBACK`은 실행 뒤 다시 읽은 값이 허용오차 밖, `E_WHITELIST`는 엣지 설정 화이트리스트 밖, `E_SIG`는 서명 키 불일치(번들의 `cmd-sign-*.pub`가 요청 쪽 키와 다름), `E_EXPIRED`는 엣지 시계 기준 만료(시각 오차 확인).

---

## 7. 인증서 `cert show`

```bash
sudo iiot-agent cert show [--json]
```

![cert show](img/edge/cli-cert-show.png)

| 항목 | 읽는 법 |
|---|---|
| Subject | `CN={엣지 ID},OU={사이트}`. 브로커는 CN을 사용자명으로 쓴다 |
| SAN | `URI:urn:iiot:{사이트}:{엣지}` |
| 발급자 | 사이트 CA (개발 환경은 `myiot dev CA`) |
| 일련번호, 지문 SHA256 | 콘솔 D7의 인증서 목록과 대조할 때 |
| 유효기간 | 잔여일. 30일 이하면 데몬이 자동 갱신, 7일 이하면 상태 `DEGRADED` |
| 키 위치 | `file:/etc/iiot/certs/edge.key`(개발 빌드). 운영은 TPM |
| 다음 자동 확인 | 데몬의 다음 인증서 확인 시각 (기본 24시간 간격) |

- 폐기는 사이트 콘솔 D7에서 한다. 폐기 뒤 다시 붙이려면 콘솔 `재발급` → 새 꾸러미 → `reenroll --pack`.
- 갱신은 4.3, 갱신이 계속 실패하면 8장.

---

## 8. 문제 해결

### 8.1 먼저 할 것

1. `sudo iiot-agent status; echo $?` — 상태와 종료 코드.
2. `sudo iiot-agent ui` — 에이전트 구역과 컨테이너 표에서 빨간 것, 이벤트 칸에 남은 변화. 컨테이너 상세(Enter)의 최근 로그, 에이전트 로그(`a`).
3. `sudo iiot-agent logs [서비스] [-f] [--tail N]` — 서비스를 빼면 에이전트 로그(`/var/log/iiot-agent.log`), 서비스를 주면 그 컨테이너 로그.
4. `sudo iiot-agent config show [--rendered]` — 적용 중인 엣지 설정과 `.env`. `--rendered`는 커넥터 파일, `uplink.yaml`, `compose.drivers.yaml`, `compose.cmd.yaml`, 로컬 버스 ACL까지 (계정 비밀번호는 표시하지 않는다).
5. 지원 요청 전에 `sudo iiot-agent diag --out /tmp/diag.tar.gz` (ui에서는 `d`).

![config show (엣지 설정과 render/.env)](img/edge/cli-config-show.png)

진단 묶음에는 상태·설정·번들 정의·지표·Compose 상태와 로그·에이전트 로그가 들어 있고, **꾸러미·토큰·키는 넣지 않는다.**

![diag 와 묶음 내용](img/edge/cli-diag.png)

### 8.2 종료 코드

| 코드 | 명령 | 뜻 | 할 일 |
|---|---|---|---|
| 0 | 모두 | 성공 (`sync --check`는 변경 없음) | |
| 1 | `status` / `sync --check` | RUNNING이 아니거나 unhealthy / 바뀔 것이 있다 | `container` 줄, 변경 요약 |
| 2 | `--help` 등 | 사용법 출력 (이 빌드는 `--help`도 2) | |
| 10 | enroll, reenroll | 등록 코드 오류 (틀림·만료·사용됨·무효), 토큰 오류 (없음·만료·재사용) | 콘솔에서 새 등록 코드 (또는 새 꾸러미) |
| 11 | enroll, reenroll | 엣지 ID 불일치 | 콘솔 등록 내용 |
| 12 | enroll, reenroll, renew | PKI 불가 (RA 503, 409 충돌, TPM 공급자 없음). 등록 코드 단계: 사이트에 닿지 않음, 서버 인증서가 신뢰 앵커로 검증되지 않음 | RA 상태, 콘솔 `재발급`, 사이트 주소·시계 |
| 20 | sync, enroll | 번들 오류: 레지스트리 불통, 서명·정책(R1–R13)·`minAgentVer`·`contractVer ≠ 2.0`, 엣지 설정 무효(`iiot/v1`·옛 필드·알 수 없는 필드·팩 스키마 위반), 전에 실패한 다이제스트(재시도 안 함), pull 실패, 팩 거부 | 출력의 사유. 8.3 |
| 21 | sync, enroll | 헬스 게이트 실패 → 롤백 (드라이버·링크만이면 그것만) | `logs` |
| 22 | rollback, driver/cmdlink rollback | 직전 버전 없음 또는 롤백 실패 | |
| 23 | 변경 명령 | 다른 작업 진행 중 (잠금 30초) | 잠시 뒤 다시 |
| 24 | renew / enroll, reenroll | 갱신 횟수 제한 (1시간 3회) / 틀린 등록 코드 10분 10회 | 1시간 뒤 / 안내된 시간 뒤 |
| 30 | preflight, enroll | 사전 점검 실패 (`raCaSha256` 불일치 포함) | FAIL 줄 |
| 31 | endpoint set | 새 주소 검증 실패 (`agent.yaml` 그대로) | 주소·DNS·인증서 |
| 32 | local cmd-switch | 원격(SSH) 세션 | 로컬 콘솔에서 |
| 33 | unenroll | 확인 문구 불일치 (아무것도 지우지 않음) | 엣지 ID를 정확히 |

### 8.3 자주 보는 증상

| 증상 | 원인 | 확인·조치 |
|---|---|---|
| `sync` 20, `edge config invalid: …` | 게시된 엣지 설정이 무효: `iiot/v1`·옛 필드(`nodeId` 등)·알 수 없는 필드, 또는 **팩 스키마 위반**(장치·경로별 사유). 기존 설정·드라이버로 계속 돈다 | 콘솔 D4에서 고쳐 다시 게시 (`iiot-site edge validate`). v1 설정은 콘솔의 `2.0으로 변환` 또는 `bundlectl migrate-config` |
| `sync` 20, `… failed the health gate before; not retried` | 전에 헬스 게이트에서 실패한 조합·드라이버·링크 | 원인을 고친 뒤 `sync --retry-failed`, 또는 새 버전 게시 |
| `sync` 20, `unreachable` | 레지스트리 미러에 닿지 않음. 컨테이너는 그대로 돈다 | DNS(`/etc/hosts` 관리 구역), 방화벽, `preflight` |
| `sync` 20, `R2 … ports is forbidden` 등 | 번들 정책 위반 (플랫폼 쪽 문제) | 번들 CI. 엣지에서 할 것 없음 |
| `sync`/`renew` 23 | 자동 동기화·갱신이 잠금을 쥐고 있음 | 30초 넘게 걸리는 적용(이미지 받기·헬스 게이트) 중이면 끝난 뒤 다시 |
| `sync` 21, 드라이버만 되돌아감 | 새 드라이버 팩이 기동 검사에 실패 (`driver.yaml rejected`, `no CollectorDriverFactory named …` 등) | `logs collector-{이름} --tail 50`, 팩 개발자에게 |
| 에이전트 로그 `경고: 로컬 버스 SIGHUP 재적재를 확인하지 못했다 (…). localbus 를 재시작한다` | 드라이버 계정을 바꾼 뒤 localbus가 SIGHUP으로 새 계정을 10초 안에 읽지 못함 → 대신 localbus를 재시작했다 (짧게 수집 끊김) | 한 번이면 무시. 반복되면 localbus 이미지·`render/localbus` 디렉터리 마운트 확인 (플랫폼) |
| `sync` 20, `minAgentVer` | 번들 3.1.0을 에이전트 2.0.0이 받았다. 기존 번들로 계속 돈다 | 에이전트를 2.1.0으로 올린 뒤 `sync` ([전환 절차서](../guides/migration-1x-to-2.0.md) 부록) |
| 수집 컨테이너가 멈췄는데 장치가 `연결`로 보임 | 2.1.0·3.1.0 전의 동작 (끊김 알림이 없었다) | 3.1.0에서는 종료 때 `collector stopped`, 강제 종료면 15초 안에 `collector unreachable`로 `끊김`이 된다 |
| 명령 `E_PLC_TIMEOUT`, `cmd` 로그에 정리 시간 초과 | 앞 명령의 ACK·NAK·DONE이 PLC에서 내려가지 않았다. 새 명령은 쓰지 않았다 | PLC 명령 영역 상태(시뮬레이터 `명령` 화면), HB_EDGE, 6.3 |
| 장치 `끊김`, 오류 수 증가 | 설비 통신. 드라이버는 1–30초 백오프로 다시 붙는다 | ui 수집 컨테이너 상세의 최근 사유, `logs collector-{이름}`, 설비망 케이블·주소 |
| ui 홈 `데몬 중지` | `iiot-agent run`이 없다. 컨테이너는 계속 돌지만 자동 동기화·헬스 감시·인증서 갱신·지표 파일이 멈춘다 | `systemctl status iiot-agent`, `journalctl -u iiot-agent`. 개발 엣지는 엣지 호스트 컨테이너 로그 |
| ui 홈 `호스트 지표 없음` 또는 `지표`가 몇 분 전 | 데몬이 `host-metrics.json`을 못 쓰고 있다 | 위와 같다 |
| 저널 `HOLD`, 밀린 행 증가 | 브로커 끊김 또는 STATE offline (브리지 정지 등). 저널에 쌓인다 | 브로커 연결·인증서. 복귀하면 `REPLAY`로 밀린 것을 보낸다 |
| "상태 정보 지연" | `health`가 상태 파일을 15초 넘게 못 씀 | `health` 컨테이너 상태, ui에서 `health`를 고르고 `r`로 재시작 |
| 컨테이너 재시작 횟수 증가 | 헬스 감시가 2회 연속 unhealthy를 보고 재시작 (프로세스 멈춤부터 재시작 완료까지 실측 74초) | 그 서비스 로그 |
| 명령이 모두 `E_LOCAL_DISABLED` | 로컬 스위치 꺼짐 | 6.2 (현장 승인 뒤 켬) |
| `E_PLC_REJECT` | PLC 인터록 | 6.3 사유표 |
| `renew` 24 | 1시간 3회 제한 | 1시간 뒤. 기존 인증서는 유효 |

### 8.4 알려진 표시 문제 (2026-12-31)

| 보이는 것 | 실제 | 비고 |
|---|---|---|
| 저널 `잔여 9999.0h` / `remainH=9999.0` | 상한값. 쓰기 속도가 0이거나 남은 디스크가 커서 9999시간을 넘음 | 3.1 |
| (고침) `failed 실패 1` / `실패·거부 1`이 사라지지 않던 것 | 적용이 성공하면 그 다이제스트의 실패 기록을 지운다. 이 매뉴얼의 일부 화면에는 고치기 전의 `실패 1`이 찍혀 있다 | 아키텍처 §15 X28 ⑤ |
| uplink 상세 `초당 전송 0.0`, `마지막 전송 -` | C03 `/internal/stats`에 `sentPerSec`·`lastSentTs`가 없어 C05가 기본값(0, null)을 쓴다 | 송신 여부는 밀린 행·미확인 수와 사이트 쪽으로 판단 |
| `cert show`·`sync` 출력의 한글 열이 어긋남 | 열 맞춤이 글자 수 기준이라 한글(2칸) 줄이 밀린다 | 값은 정확하다 |
| `iiot-agent --help` 종료 코드 2 | 도움말을 사용법 오류와 같이 처리 | |
| (고침) `ui` 동기화 상세에 명령 링크가 없던 것 | 2027-01-01 화면 개편에서 동기화 화면과 명령 화면에 명령 링크가 나온다 | 3.2 |
| `ui` 인증서 화면의 한글 이름표 열이 어긋남 | `cert show`와 같은 글을 그대로 쓴다 (위 줄과 같은 원인) | 값은 정확하다 |

위 표에서 "(고침)"이 아닌 것은 아키텍처 §15 X28 ①–④로 남아 있다.

---

## 9. 개발 환경: DinD 엣지 쌍 `integration/edges.sh`

개발·시험 전용이다 (바깥 컨테이너가 `privileged`). 엣지 PC(DinD + 개발 빌드 `iiot-agent`)와 설비 호스트(DinD + 시뮬레이터)를 한 쌍으로 띄우고, 쌍마다 전용 설비망 `10.211.{n}.0/24`(설비 `.10`, 엣지 `.20`)를 둔다. 상위망은 `iiot-edge-dmz`(10.210.6.0/24)다. 선행 조건: 개발 PKI(`docker compose -f shared/dev-pki/compose.yaml run --rm pki-init`)와 `integration/up.sh`.

![edges.sh help](img/edge/cli-edges-help.png)

| 명령 | 동작 |
|---|---|
| `up EDGE [--ring R] [--org 이름] [--config FILE] [--sim-config PATH] [--no-sim] [--cmd-enabled] [--mem SIZE] [--force-enroll]` | 쌍 생성 → (번들·공식 팩이 링에 없으면 번들 CI로 게시) → 콘솔에 엣지 등록·설정 게시 → 꾸러미로 `enroll --dev --plain-http --health-gate 240 --pack -` (꾸러미 API가 없는 콘솔이면 토큰 방식). 이미 등록돼 있으면 enroll을 건너뛴다 |
| `up-many 부서코드 시작 끝` | 예: `up-many WELD 13 15` → `WELD-EDGE-013`–`015`를 차례로 |
| `ls` | 쌍 목록, 컨테이너 상태, PLC 주소, 시뮬레이터 화면 포트(8190 + n) |
| `sh EDGE` | 엣지 PC 안으로 (`iiot-agent` 명령을 직접) |
| `ui EDGE` | 관리 화면 `iiot-agent ui` (없는 빌드는 2초 갱신 상태 화면) |
| `status` / `sync` / `renew EDGE` | `iiot-agent status` / `sync` / `renew` |
| `ps EDGE` | 엣지 안쪽 컨테이너 목록 |
| `exec EDGE -- 명령…` | 엣지 PC 안에서 명령 |
| `cmd-switch EDGE on\|off` | 로컬 명령 스위치 파일을 직접 씀 (감사 기록 없음) |
| `stop EDGE` / `start EDGE` | 쌍 정지·시작 (볼륨 유지, 전원 차단 시험) |
| `down EDGE [-v]` | 쌍 삭제. `-v`는 볼륨·설비망·콘솔 등록까지 |
| `stop-direct` | `up.sh`가 직접 띄운 `WELD-EDGE-012` 런타임을 내린다 (같은 ID 충돌 방지) |

![edges.sh ls](img/edge/cli-edges-ls.png)

- 이름: 엣지 `iiot-edge-host-{엣지 소문자}`, 설비 `iiot-equip-host-{엣지 소문자}`, 설비망 `edge-ot-{엣지 소문자}`. 등록 정보·저널은 엣지별 볼륨(`…-etc`, `…-opt`, `…-var`, `…-docker`)에 있어 컨테이너를 지웠다 다시 만들어도 남는다. 볼륨까지 지우면 다시 등록할 때 C20이 409를 낸다(콘솔에서 정리).
- PLC 주소는 이름이 아니라 IP로 적는다 (안쪽 Docker는 바깥 이름을 못 푼다). `up`이 엣지 설정 본(`integration/edge-config.yaml`)의 `edgeNodeId`·`ring`·PLC 주소를 바꿔 게시한다.
- 자원(한도 기준 계산): 쌍당 엣지 2g + 설비 768m. 16GB PC에서 3–4쌍.
- 시뮬레이터 화면(`http://localhost:8191`, 쌍 1)에서 장애 주입(disconnect, cmdReject, cmdTimeout 등)과 명령 로그를 본다.

![설비 호스트 시뮬레이터 — 설비 목록](img/edge/sim-plcs.png)

자주 쓰는 순서

```bash
integration/edges.sh up WELD-EDGE-013               # 쌍 1, 시뮬레이터 화면 8191
integration/edges.sh ls
integration/edges.sh ui WELD-EDGE-013               # 관리 화면 (q 로 끝내기)
integration/edges.sh exec WELD-EDGE-013 -- iiot-agent driver ls
integration/edges.sh sync WELD-EDGE-013             # 콘솔에서 설정을 게시한 뒤
integration/edges.sh stop WELD-EDGE-013 && integration/edges.sh start WELD-EDGE-013   # 전원 차단 흉내
integration/edges.sh down WELD-EDGE-013             # 볼륨은 남김 (-v 면 전부)
```

드라이버·명령 링크를 고쳐 가며 엣지 쌍에서 확인하는 절차는 [수집 드라이버 개발 안내서](../guides/driver-developer-guide.md) ②-4·5와 [명령 링크 개발 안내서](../guides/cmdlink-developer-guide.md)에 있다.

---

## 10. 부록: 명령·종료 코드 참조

```
iiot-agent [--root DIR] [--dev] <명령>
등록
  enroll [--site 주소] [--code 코드]                                등록 코드로 (비우면 묻는다)
                                                                    0 10 11 12 20 21 24 30
  preflight [--pack -|FILE] [--registry H --ra URL] [--json]        30
  enroll --pack -|FILE [--plain-http] [--sync-interval 5m] [--health-interval 20s]
         [--cert-check-interval 24h] [--health-gate 120|240s] [--keep-releases 3] [--no-sync]
                                                                    0 10 11 12 20 21 30
  enroll --edge ID --registry H --ra URL [--token T]                예전 방식 (토큰은 표준 입력)
  reenroll --pack -|FILE | --site 주소 [--code 코드]                10 11 12
  unenroll [--purge] [--yes]                                        33
조회
  status [--json] [--watch]                                         0 / 1
  ui [--once] [--lang ko|en]                                        0
  cert show [--json]
  config show [--rendered]
  logs [서비스] [-f] [--tail N]
  driver ls [--json] | driver show NAME
  cmdlink ls [--json] | cmdlink show NAME
  diag --out FILE
변경 (모두 /var/log/iiot-agent-audit.log)
  sync [--check] [--retry-failed] [--json]                          0 20 21 23  (--check: 0 1 20)
  rollback                                                          0 22 23
  renew [--if-due] [--rekey]                                        0 12 23 24
  endpoint set [--registry H] [--ra URL]                            31
  local cmd-switch on|off|show                                      32
  driver rollback NAME | cmdlink rollback NAME                      22
  driver install --file PACK.tgz --dev | cmdlink install --file PACK.tgz --dev   (개발 빌드 전용)
데몬
  run (systemd), version
```

| 기본값 | 값 | 바꾸는 곳 |
|---|---|---|
| 자동 동기화 | 5분 (마지막 동기화 종료 + 5분) | `enroll --sync-interval` → `agent.yaml` `intervals.sync` |
| 헬스 감시 | 20초, 2회 연속 unhealthy면 재시작 | `--health-interval` (횟수는 코드 상수) |
| 인증서 확인 | 24시간, 잔여 30일 이하면 갱신 | `--cert-check-interval` |
| 헬스 게이트 | 120초 (개발 엣지 쌍 240초) | `--health-gate` |
| 보관 릴리스 | 3개 | `--keep-releases` |
| 잠금 대기 (CLI) | 30초 → 23 | |
| 인증서 갱신 제한 | 엣지당 1시간 3회 → 24 | C20 |
| 상태 파일 지연 판정 | 15초 | |
| 저널 보존 | 72시간 (엣지 설정 `journal.retainHours`) | 콘솔 |

| 파일 | 쓰는 쪽 | 읽는 쪽 |
|---|---|---|
| `/var/lib/iiot/agent/state.json` | C15 | `status`, `ui` |
| `/run/iiot/host-metrics.json` (20초) | C15 | C05 → `_sys/*` |
| `/run/iiot/status/edge-status.json` (5초) | C05 | `status`, `ui` |
| `/opt/iiot/current/render/` | C15 | 컨테이너 (커넥터 파일, `.env`, `uplink.yaml`, 로컬 버스 계정·ACL) |
| `/etc/iiot/local/cmd-switch` | `local cmd-switch` | C04 (명령마다) |
| `/var/log/iiot-agent-audit.log` | 변경 명령 | 사람, `lastLocalOp` |

화면 다시 찍기: 엣지 쌍이 떠 있는 상태에서 `python3 docs/manuals/capture/capture-edge.py`(CLI·ui, pyte 필요)와 `node docs/manuals/capture/capture-edge.js`(시뮬레이터 화면), PDF는 `node docs/manuals/tools/md2pdf.js docs/manuals/edge-manual.md docs/manuals/pdf/edge-manual.pdf`.
