# 스펙 02. 엣지 배포 에이전트 (C15 `iiot-agent`)

엣지 PC에 사람이 설치하는 유일한 소프트웨어다. `enroll` 한 번으로 인증서를 받고(EST), 서명된 번들 2종을 받아 검증·적용하고, 이후 5분마다 맞춰 둔다.
기준 문서: `docs/specs-v2.3/iiot-implementation-spec.md`(구현 사양서 v2.4) §4·§2.6–§2.8, `docs/specs-v2.3/iiot-platform-architecture.md`(아키텍처 v2.5) §5.3·§6.9·§11.5, `build-support/CONVENTIONS.md` §8. 이력: `docs/specs-v1.0/iiot-spec-02-edge-deploy-agent-v1.0.md`, 스펙 00 v1.0 §7–9.
**에이전트 2.0.0 = 계약 2.0 (B16, `docs/specs-v2.2/B16-collector-generalization.md`, `INTERFACES-v2.3.md`)**: 공통 번들 3.0.0(`contractVer: "2.0"`)만 받고,
엣지 설정은 `iiot/v2` 만 받는다(옛 필드·알 수 없는 필드·`conn-*` 거부, 변환은 `bundlectl migrate-config`). 수집 드라이버는 읽기 전용,
PLC 쓰기는 명령 링크 팩(C04 가 올림). 1.x 번들(정적 collector, `conn-*` 프로파일) 경로는 지웠다 (D-1a: N-1 지원 없음).
**에이전트 2.1.0 (점검 `docs/specs-v2.3/AUDIT-2026-12-31.md`)**: 로컬 버스 계정(`c03`·`c04`·`c05`, `c01-{name}`)을 엣지마다 무작위로 만들어 렌더링한다 (공통 번들 3.1.0 은
`minAgentVer: 2.1.0` 이고 계정 파일이 번들에 없다. 3.0.0 번들도 그대로 돈다). `.env` 에 `IIOT_JOURNAL_COMMIT_MS` 추가, 설치물의 로컬 명령 스위치 기본값 `disabled`,
로컬 버스 재적재 실패 때 롤백·실패 기록, `unenroll --purge` 삭제 범위 확대, `cmd-switch` 원격 세션 판별 보강. 바뀐 곳은 3장·4장과 7장의 "점검 2026-12-31" 표.

## 1. 구성

```
go.mod                       Go 모듈 (의존성: gopkg.in/yaml.v3, smallstep/pkcs7, golang.org/x/term — ui 의 raw 모드·크기 조회만)
Dockerfile                   빌드 컨텍스트 = 저장소 루트. target: test, bundlectl, mock-est, edge-host, deb-export
cmd/iiot-agent/              에이전트 CLI·데몬. dev_allowed.go / dev_prod.go (빌드 태그 prod 는 --dev 거부)
cmd/bundlectl/               번들 도구 (CONVENTIONS §8)
internal/
  agent/                     enroll(등록 코드), preflight, sync·apply·rollback(--check, --retry-failed), renew(--if-due, --rekey),
                             팩 공통(packs.go), 수집 드라이버(drivers.go), 명령 링크(cmdlinks.go), 로컬 버스 SIGHUP(localbus.go), 잠금·감사(audit.go), endpoint·cmd-switch·unenroll·reenroll(onboard.go),
                             health·metrics, status·diag, cert·config·logs(inspect.go), run 루프
  driverpack/                driver.yaml v2 검사 (Java DriverManifestValidator 와 같은 규칙·문구), 팩 스키마 필수(D-4), 거부 목록
  cmdlinkpack/               cmdlink.yaml 검사 (Java CommandLinkManifestValidator 와 같은 규칙·문구, review.reviewers ≥ 2)
  connschema/                커넥터 스키마 프로파일 v1 검증기 (Java ConnectorSchema 와 같은 규칙, 공용 벡터 통과)
  testvectors/               계약 공용 시험 벡터 디렉터리 찾기 (shared/spec00-contract/schemas/test-vectors, IIOT_TEST_VECTORS)
  tui/                       관리 화면 `iiot-agent ui` (ANSI 직접 그림, 프레임워크 없음. 한국어/English)
  state/                     state.json, 상태 기계 (스펙 02 §5)
  oci/                       OCI Distribution API 클라이언트, 아티팩트·서명 형식, 번들 tar.gz (ocitest/ = 시험용 메모리 레지스트리)
  policy/                    compose.yaml 정책 R1–R13 (Java BundlePolicy 와 같은 규칙·문구), compose 파일 합치기, cmd 덧씌움 합치기
  edgeconfig/                edge-config.yaml v2 파싱·구조 검사·공통 검사·팩 스키마 검사 (Java EdgeConfigValidator 와 같은 규칙·문구),
                             v1 → v2 변환 (Java EdgeConfigMigrator 와 같은 규칙, migrate.go)
  render/                    render/.env, render/connectors/{deviceId}.yaml, render/uplink.yaml, render/compose.drivers.yaml, render/compose.cmd.yaml,
                             render/localbus/{acl.drivers,credentials/{c03,c04,c05,c01-*}}, 신뢰 키 복사·정리
  est/                       EST 클라이언트 (cacerts, simpleenroll, simplereenroll)
  estmock/                   모의 EST 서버 (시험 키트와 단위 시험이 같이 쓴다)
  keys/                      키 공급자: 운영 TPM(미구현 자리), 개발 PEM 파일
  dockerx/                   `docker` / `docker compose` 명령 실행
  config/, paths/, version/  agent.yaml, 경로(§3), 버전 비교(minAgentVer)
packaging/
  iiot-agent.service         systemd 유닛
  build-deb.sh, deb/         deb 패키지 (운영 빌드)
  golden-image/              골든 이미지 레시피 (스크립트만. 실행하지 않음)
testkit/
  compose.yaml               프로젝트 iiot-agent-kit: registry(5001), mock-est(8444), edge-host(DinD)
  kit.sh                     키트 도우미 (build, up, push, push-config, token, edge, down). KIT_TAG 로 이미지 태그를 바꾼다 (기본 dev)
  mock-est/                  모의 EST 서버 main
  edge-host/entrypoint.sh    엣지 호스트 흉내 컨테이너 시작 스크립트
  bundles/hello/             hello 번들 원본 (3.0.0 형식, uplink + vendor-hello. bad 번들은 kit.sh 가 이것을 바꿔 만든다)
  bundles/hello2/            공통 번들 3.1.0 형식 (정적 collector 없음, driver-service·cmd-links 템플릿, localbus·cmd 흉내, 거부 목록,
                             로컬 버스 계정 파일 없음: uplink·cmd 가 render/localbus/credentials/{c03,c04} 를 붙인다)
  configs/                   엣지 설정 v2 (정상, core 만, 다른 엣지, 드라이버 opcua, opcua+xgt, 스키마 위반, 명령 링크) + v1/ (변환 예)
  tests/acceptance.sh        수용 시험 S2-01 … S2-14, B14(S2-18·21–23·25–34), B05(S3-19·20·22), B16(S0-22, S3-19 SIGHUP, S3-33·34·38·39),
                             점검 2026-12-31 (A-01, A-02 = S3-41, B-01, B-04, B-05)
```

## 2. 빌드와 단위 시험

호스트 Go 는 1.22 라 컨테이너(`golang:1.23-alpine`)에서 빌드한다. 무거운 docker 작업은 잠금을 잡는다.

```bash
cd <저장소 루트>
DF=l2-edge/host/spec02-deploy-agent/Dockerfile
flock /tmp/iiot-docker.lock docker build -f $DF --target test .                              # gofmt, vet, 단위 시험
flock /tmp/iiot-docker.lock docker build -f $DF --target bundlectl -t iiot/bundlectl:dev .   # 번들 도구
flock /tmp/iiot-docker.lock docker build -f $DF --target edge-host -t iiot/edge-host:dev .   # 엣지 호스트 흉내
flock /tmp/iiot-docker.lock l2-edge/host/spec02-deploy-agent/packaging/build-deb.sh          # 운영 빌드 deb → packaging/pkg/iiot-agent_2.1.0_amd64.deb
```

버전은 한 곳에서만 정한다: `internal/version/version.go` 의 `var Version = "2.1.0"`. Dockerfile(`--build-arg VERSION` 을 주지 않을 때)과
`build-deb.sh`(인자를 주지 않을 때)는 이 줄을 읽는다. `build-deb.sh 2.1.1` 처럼 인자를 주면 그 값이 바이너리와 패키지 버전이 된다.
번들의 `minAgentVer` 보다 낮은 버전으로 만들면 엣지가 모든 번들을 거부(20)하므로 보통은 인자를 주지 않는다 (예전 README 의 `1.0.0` 예시가 그랬다. 점검 B-01).

단위 시험이 보는 것: 계약 공용 벡터(S0-20 `internal/edgeconfig` 변환, S0-21 `internal/connschema` — 저장소 안에서 `go test` 하면
`shared/spec00-contract/schemas/test-vectors` 를 위로 올라가며 찾고, Dockerfile `test` 단계는 `/shared/…` 로 복사해 둔다), 정책 R1–R13, 서명 형식·검증(없는 서명, 다른 키, 다른 다이제스트의 서명, 키 교체), 번들 tar 안전성,
엣지 설정 검증, 렌더링(.env 키, 커넥터 파일, 신뢰 키 정리), 상태 전이, EST 클라이언트(httptest + 모의 서버: 401/403/409/503, mTLS 갱신),
그리고 가짜 docker·메모리 레지스트리·모의 EST 위에서 에이전트 전체 흐름(S2-01–06, 08–14 에 해당하는 시나리오).

## 3. 명령

```
iiot-agent [--root DIR] [--dev] <명령>
등록
  enroll [--site 주소] [--code 코드]   등록 코드로 등록 (유일한 등록 방법). 비우면 묻는다 (주소는 /etc/iiot/site 가 있으면 생략)
         [--plain-http] [--sync-interval 5m] [--health-interval 20s] [--cert-check-interval 24h]
         [--health-gate 120|240s] [--keep-releases 3] [--no-sync]
                                      0 / 10 코드 오류 / 11 ID 불일치 / 12 사이트 불가·인증서·409 / 20 번들 / 21 첫 적용 실패 / 24 오답 횟수 제한 / 30 사전 점검
  reenroll [--site 주소] [--code 코드]   콘솔 재발급으로 받은 새 코드로, 같은 ID 의 새 키·새 인증서 (저널·릴리스 유지)   10 / 11 / 12 / 24
  preflight [--json]            단독 진단용 (enroll 이 같은 점검을 스스로 한다). 30 = FAIL 항목 있음
  unenroll [--purge] [--yes]    컨테이너 중지, 인증서·키·상태 삭제   33 확인 문구 불일치
                                --purge: 저널·릴리스·엣지 설정·드라이버 팩·명령 링크 팩·C04 상태·로컬 버스 계정까지 지우고 명령 스위치를 disabled 로
조회
  status [--json] [--watch]     0 = RUNNING 이고 모든 컨테이너 healthy, 1 = 그 밖
  ui [--once] [--lang ko|en]    관리 화면 (터미널이 아니거나 --once 면 글자로 한 번 출력, 0)
  cert show [--json] | config show [--rendered] | logs [서비스] [-f] [--tail N]
  driver ls [--json] | driver show NAME
  cmdlink ls [--json] | cmdlink show NAME
  diag --out <file>
변경 (모두 /var/log/iiot-agent-audit.log 에 남는다)
  sync [--check] [--retry-failed] [--json]   0 / 20 / 21 / 23   (--check: 0 변경 없음, 1 변경 있음, 20. --json: 진행 표시 없이 변경 요약을 JSON 으로)
  rollback                      0 / 22 / 23
  renew [--if-due] [--rekey]    0 / 12 / 23 / 24
  endpoint set [--registry H] [--ra URL]   31 = 새 주소 검증 실패 (agent.yaml 그대로)
  local cmd-switch on|off|show  기본 disabled. 32 = 원격 세션 (SSH_* 환경변수, 부모 프로세스의 sshd, logind 원격 세션 중 하나)
  driver rollback NAME          22 = 직전 버전 없음
  driver install --file PACK.tgz --dev     무서명 로컬 설치 (개발 빌드 전용)
  cmdlink rollback NAME         22 = 직전 버전 없음
  cmdlink install --file PACK.tgz --dev    무서명 명령 링크 로컬 설치 (개발 빌드 전용)
  run                           데몬 (systemd)
  version
```

- 등록 방법은 등록 코드 하나다. `enroll --pack`·`reenroll --pack`·`preflight --pack`(등록 꾸러미 파일), `enroll --edge … --registry … --ra … [--token]`(토큰 직접 입력),
  `preflight --registry/--ra` 는 2027-01-02 에 없앴다 (주면 사용법 오류 2). 코드·토큰은 디스크·로그·감사 기록에 남기지 않는다.
- 등록 코드 (`enroll --site 주소`, `internal/agent/code.go`): 사이트 콘솔이 낸 8자 코드를 C20 의 `POST /.well-known/iiot/enroll-pack`
  (`{"code":"…"}`)에 내고 등록 정보(`EnrollPack` JSON)를 받아 아래 순서로 간다. 등록 정보는 메모리에서만 쓰고 사람 손을 거치지 않는다. 이때는 `hosts` 가 아직 없어
  IP 로 붙는 일이 많으므로 서버 이름 대신 ① TLS 연결에서 서버 인증서가 `ca-roots.pem` 으로 이어지는 serverAuth 인증서인지 보고(아니면 코드를
  보내지 않는다) ② 받은 등록 정보의 RA 이름이 그 인증서와 맞는지 본다. 실제 발급은 RA 이름으로 다시 붙어 평소대로 검증한다.
  401·403 → 10, 409·불통·인증서 → 12, 429 → 24. 감사 기록은 `--code` 값을 `***` 로 바꾼다. 모의 EST(`estmock.AddCode`)가 같은 경로를 낸다.
- 등록 정보를 받은 뒤의 순서: 형식·만료(10) → `raCaSha256` 를 `/etc/iiot/trust/ca-roots.pem` 의 CA 인증서 DER SHA-256 과 비교(불일치 30, **토큰을 쓰기 전**)
  → `hosts` 를 `/etc/hosts` 관리 구역(`# BEGIN iiot-agent` … `# END iiot-agent`)에 → 사전 점검(FAIL 이면 30) → 키 생성·CSR → 인증서(EST) → 첫 동기화·적용.
  엣지·레지스트리·RA·토큰은 등록 정보에서, `--dev`·`--plain-http`·간격·`--health-gate` 는 명령 인자에서 온다. 이미 등록된 PC 면 코드를 묻지 않고 상태만 보인다.
- `--health-gate` 는 `240` 과 `240s`(기간) 를 모두 받는다.
- 사전 점검은 `enroll` 이 인증서를 받기 직전에 스스로 한다. 등록 전에 `preflight` 를 따로 실행할 필요는 없다. 단독 `preflight [--json]` 은 진단용이고,
  등록 전에는 사이트 주소를 모르므로 `dns`·`ra`·`clock`·`registry` 가 SKIP, 등록 뒤에는 `agent.yaml` 의 주소로 본다.
- 사전 점검 항목: `tpm`, `docker`(24 이상), `compose`(v2.20 이상), `buffer`(여유 20GiB 권장, 1GiB 미만은 실패), `trust`(cosign.pub, ca-roots.pem,
  등록할 때는 등록 정보의 raCaSha256), `dns`(등록 정보의 hosts 에 있으면 통과), `ra`(cacerts 를 신뢰 앵커로 검증), `clock`(RA 응답 Date 대비, 60초 넘으면 실패, 2초 넘으면 WARN),
  `registry`(`/v2/` 200·401), `nic`(IPv4 NIC 2개 이상), `inbound`(nftables input policy drop, 아니면 외부 주소 LISTEN 포트).
  **`--dev` 에서는** `tpm` 은 SKIP, `nic`·`inbound`·`buffer`(1GiB 이상) 는 FAIL 대신 WARN 이다 (DinD 엣지 호스트에서 등록이 막히지 않게).
- 잠금: 동기화·적용·롤백·갱신·endpoint·reenroll·unenroll·driver rollback 은 `/run/iiot/agent.lock`(flock) 을 데몬과 같이 쓴다.
  CLI 는 30초까지 기다리고 못 잡으면 23 "다른 작업 진행 중". 데몬은 끝까지 기다린다. 헬스 감시는 잠금을 못 잡으면 지표만 쓴다.
- 자동 주기: 데몬의 다음 자동 동기화 = 마지막 동기화(수동 포함) 종료 시각 + `intervals.sync`. 데몬은 5초마다 `state.json` 의 `lastSyncEndTs` 를 보고
  수동 동기화를 알아챈다. 잠금을 기다리는 사이 수동 동기화가 끝났으면 자동 동기화를 건너뛴다.
- `sync` 는 단계(설정 수신 → 서명 → 번들 → 드라이버 → 정책 → 렌더링 → 이미지 받기 → 기동 → 헬스 게이트)와 변경 요약(번들·설정 다이제스트, 프로파일,
  드라이버 추가·제거·갱신, 바뀐 장치, 다시 만들 서비스)을 출력한다. `--check` 는 상태·링크·컨테이너를 바꾸지 않는다
  (검증을 통과한 아티팩트는 releases·drivers 에 풀어 둔다).
- `renew` 는 잔여일과 무관하게 지금 갱신한다(I-16·X13 정리: 예전 코드도 `renew` 는 즉시였고 데몬만 30일 조건이었다).
  `--if-due` 는 잔여 30일 이하일 때만(데몬이 쓰는 방식), `--rekey` 는 새 키로(실패하면 이전 키로 되돌림). 성공하면 `uplink` 재시작.
  EST 429(엣지당 1시간 3회) 는 24 이고 기존 인증서를 그대로 둔다. 갱신 이력은 `state.json` 의 `renewHistory`.
- 감사 기록 `/var/log/iiot-agent-audit.log`: JSON 한 줄 `{ts, user, op, args, result}`. `user` 는 `SUDO_USER` 가 있으면 그 계정.
  마지막 변경 명령 요약 `"<ts> <user> <op> <ok|exit N>"` 을 `/run/iiot/host-metrics.json` 의 `lastLocalOp` 로 쓴다 (C05 → `_sys/last_local_op`).
  지표 파일에는 `deployerVer`(에이전트 버전), `imageVer`(`/etc/iiot/image-release`, 있을 때) 도 쓴다.
- `enroll` 은 인증서를 받은 뒤 첫 동기화까지 한다 (`--no-sync` 로 끔). 그래서 `sync` 의 종료 코드 20·21 이 `enroll` 에서도 나온다.
  21 이면 등록은 끝났고(인증서 있음, ENROLLED) 첫 번들이 헬스 게이트를 넘지 못한 것이다. 원인을 고친 뒤 `sync` 를 다시 한다.
- `local cmd-switch on|off` 는 원격 세션이면 32 이고 스위치를 바꾸지 않는다. 다음 셋 가운데 하나라도 해당하면 원격이다 (점검 2026-12-31):
  ① `SSH_CONNECTION`·`SSH_CLIENT`·`SSH_TTY` 환경변수 ② 부모 프로세스 사슬(`/proc/{pid}/stat`)에 `sshd*`·`dropbear`·`telnetd`·`mosh-server` 가 있다
  (`sudo` 의 `env_reset` 이 SSH_* 를 지워도 걸린다) ③ systemd-logind 세션이 원격이다 (`/run/systemd/sessions/{id}` 의 `REMOTE=1`.
  세션 ID 는 `/proc/self/sessionid` 와 cgroup 의 `session-{id}.scope` — tmux·screen·nohup 으로 부모 사슬이 끊겨도 걸린다).
  한계는 8장. 파일이 없으면 `disabled` 로 읽는다. 설치물(deb `postinst`, 골든 이미지 레시피, edge-host 컨테이너)은 `disabled` 로 만들고 이미 있는 파일은 건드리지 않는다 (점검 A-01).
- `unenroll` 은 엣지 ID 를 그대로 쳐야 한다(`--yes` 는 스크립트용). `--purge` 가 지우는 것 (점검 B-04): `/opt/iiot/releases`, `/opt/iiot/edge-config`,
  `/opt/iiot/drivers`, `/opt/iiot/cmdlinks`(PLC 쓰기 코드), `/var/lib/iiot/cmd` 와 프로젝트 `iiot-edge` 의 이름 붙은 볼륨(`cmd-data`, `localbus-data` 등),
  `/var/lib/iiot/agent/localbus`(로컬 버스 계정 보관소), `/var/lib/iiot/buffer/*`(저널). 그리고 `/etc/iiot/local/cmd-switch` 를 `disabled` 로 되돌린다.
  신뢰 앵커(`/etc/iiot/trust`)와 감사 기록은 남긴다. `--purge` 없이는 팩·보관소·저널·스위치를 그대로 둔다.
- `--root DIR` (또는 `IIOT_ROOT`): `/etc/iiot`, `/opt/iiot`, `/var/lib/iiot`, `/run/iiot`, `/var/log`, `/etc/hosts` 앞에 붙는 접두 디렉터리 (시험용).
- `--dev` (또는 `IIOT_DEV=1`): PEM 파일 키(`/etc/iiot/certs/edge.key`), 사설 CA, 평문 HTTP 레지스트리(`--plain-http`), `driver install` 을 허용한다.
  `-tags prod` 로 빌드한 바이너리(deb 에 든 것)는 `--dev` 를 거부한다. `--dev` 로 등록한 `agent.yaml`(`dev: true`)은 `--dev` 없이 실행되지 않는다.

종료 코드 해석 (스펙이 숫자만 정한 곳)

| 코드 | 뜻 |
|---|---|
| 1 | `status`: RUNNING 이 아니거나 unhealthy. `sync --check`: 바뀔 것이 있다 |
| 20 | 번들 오류: 레지스트리에 닿지 않음, 서명·정책(R1–R13)·`minAgentVer`·`contractVer ≠ 2.0` 거부, 엣지 설정 무효(CONFIG_INVALID: `iiot/v1`·옛 필드·알 수 없는 필드·공통 검사·**팩 스키마 위반**), 전에 실패한 다이제스트(재시도 안 함), pull 실패, 드라이버·명령 링크 팩 서명·종류(저장소·미디어 타입·kind)·매니페스트·스키마 없음·거부 목록·`minHostVer`/`minCmdVer` 실패 |
| 21 | 적용 실패: 헬스 게이트 미통과 → 직전 릴리스로 롤백 (첫 적용이면 ENROLLED 로 남음). 드라이버·명령 링크만 실패했으면 그것만 직전 다이제스트로 (`lastApply.result=partial`). 로컬 버스 재적재 실패(SIGHUP 확인도 대체 재시작도 안 됨)도 같다 (점검 B-02). `enroll` 의 첫 동기화에서도 나온다 |
| 22 | 롤백 불가: 직전 릴리스(드라이버·명령 링크) 없음 또는 롤백 실패 |
| 23 | 다른 작업 진행 중 (잠금 30초) |
| 24 | 인증서 갱신 횟수 제한 (EST 429) |
| 30 | 사전 점검 실패 (raCaSha256 불일치 포함) |
| 31 | `endpoint set` 새 주소 검증 실패 |
| 32 | 원격 세션에서 로컬 명령 스위치 조작 |
| 33 | 확인 문구 불일치 |

### 상태 (`status` 의 `state`, `state.json`)

| 상태 | 뜻 | 들어가는 때 | 나가는 때 |
|---|---|---|---|
| `UNENROLLED` | 등록 전이거나 `unenroll` 뒤. `agent.yaml`·인증서·`state.json` 이 없다. 데몬은 대기만 한다 | 설치 직후, `unenroll` | `enroll` → `ENROLLED` |
| `ENROLLED` | 인증서는 있고 적용된 릴리스가 없다 | `enroll` 직후, 첫 적용 실패(21) | 동기화 → `SYNCING` |
| `SYNCING` | 새 조합을 받거나 적용하는 중 (`pending` 기록). 이 상태로 끝나지 않는다: 끊기면 다음 실행이 이전 상태로 되돌리고 다시 한다 | 새 설정·번들·팩 발견 | `RUNNING`, `ROLLED_BACK`, `CONFIG_INVALID`, `ENROLLED`, `DEGRADED` |
| `RUNNING` | 적용 조합이 돌고 있다 | 적용 성공 | `SYNCING`, `DEGRADED` |
| `DEGRADED` | 돌고는 있으나 unhealthy·정지 컨테이너가 있거나, 인증서 잔여 7일 이하이거나, 현재 릴리스 재적용·로컬 버스 재적재·롤백이 실패했다 (`degradedReasons`) | 헬스 감시, 재적용 실패 | 회복하면 `RUNNING`, 새 조합이면 `SYNCING` |
| `ROLLED_BACK` | 새 조합이 헬스 게이트(또는 로컬 버스 재적재)를 넘지 못해 직전 조합으로 돌아갔다. 실패한 조합은 `failed` 에 있고 다시 시도하지 않는다 (`sync --retry-failed` 로만) | 적용 실패(21), `rollback` | 다른 다이제스트가 오면 `SYNCING` |
| `CONFIG_INVALID` | 새 엣지 설정이 서명·구조·공통 검사·엣지 ID·팩 스키마 가운데 하나를 통과하지 못했다. **직전 설정으로 계속 돈다** (컨테이너는 그대로). 사유는 `status` 의 `invalidConfigReason`, 종료 코드 20. 같은 설정 다이제스트는 다시 받지 않는다 | 설정 거부 (스펙 00 §8.2) | 올바른 설정이 게시되면 `SYNCING` → `RUNNING` |

`status` 종료 코드는 `RUNNING` 이고 모든 컨테이너가 healthy 일 때만 0 이다. `CONFIG_INVALID`·`UNENROLLED` 를 포함한 그 밖의 상태는 1.

### 관리 화면 `iiot-agent ui` (B14 (8))

2027-01-01에 화면을 새로 짰다. 홈은 머리줄, 에이전트, 호스트, 컨테이너, 이벤트, 키 막대이고 2초마다 다시 그린다. 80×24 에서 잘리지 않는다(시험으로 확인. 키 막대는 두 줄로 접힌다).

```
 IoT 엣지 관리 화면 (C15) | WELD-EDGE-013 @ HHI-D01-P03 | 에이전트 2.1.0 dev      15:37:39
─ 에이전트 ────────────────────────────────────────────────────────────────────────────────
 상태         RUNNING
 데몬         실행 중  [process]
 릴리스       3.1.0 sha256:cb8595ca9858…   설정 sha256:96242990e401…   링 ring-25
 인증서       364일 남음 (2027-12-31 까지)
 동기화       23초 전 성공 (변경 없음) · 다음 4분 36초 뒤 (주기 5m)
 마지막 적용  ok 12-31 10:16 sha256:cb8595ca9858…
 저널         LIVE   브로커 연결   미전송 0 (590B)   버림 0   [u] 자세히
 레지스트리   harbor.p03.local:5000   RA https://est.p03.local:8443
─ 호스트 ──────────────────────────────────────────────────────────────────────────────────
 CPU 13.4%   메모리 57.0%   디스크 / 14.0%   저널 파티션 14.0%
 시각 차이 0ms   Docker 27.5.1   지표 5.1초 전
─ 컨테이너 6 ──────────────────────────────────────────────────────────────────────────────
   서비스                상태        헬스        재시작   설비
 > uplink                running     healthy     0        -
   collector-opcua       running     healthy     0        PLC-03
─ 이벤트 ──────────────────────────────────────────────────────────────────────────────────
15:37:35 관리 화면 시작 (사용자 root). 변경 조작은 감사 기록에 남는다
[↑↓]선택 [Enter]상세 [s]동기화 [b]롤백 [n]인증서 [r]재시작 [l]로그 [u]저널 [c]명령
[a]에이전트로그 [d]진단 [L]English [q]끝내기
```

| 키 | 화면·동작 |
|---|---|
| ↑↓, Enter | 컨테이너 선택, 상세(이미지, 헬스 이력 5건, CPU·메모리 추이, 서비스별 지표, 수집 컨테이너는 설비별 연결·태그 품질·엔드포인트·수집 주기·최근 사유, 최근 로그) |
| `s` | 동기화 화면(현재 조합: 릴리스·설정·드라이버·명령 링크, 직전 릴리스, 대기·실패·거부, 최근 10회). 그 안에서 `s` 지금 동기화(y/N, 단계 목록), `b` 롤백 |
| `b` | 직전 릴리스로 롤백 (y/N. 직전 릴리스가 없으면 묻지 않는다) |
| `n` | 인증서 화면(내용, 갱신 이력, 다음 자동 확인). 그 안에서 `r` 지금 갱신 (y/N) |
| `r` | 선택한 컨테이너 재시작 (컨테이너 이름 입력. `cmd` 는 경고 한 번 더) |
| `l`, `a` | 선택한 컨테이너 로그, 에이전트 로그 |
| `u` | 저널·업링크 화면 (상태, 모드, 브로커, 미전송, 미확인, 버퍼, 버림, 저널 파티션) |
| `c` | 명령 화면 (로컬 명령 스위치, C04 처리 현황, 명령 링크). 그 안에서 `t` 스위치 전환 (y/N, 원격 세션이면 거부) |
| `d`, `L`, `?`, `q` | 진단 파일, 한국어/English, 도움말, 끝내기 |

- 값의 출처: `state.json`, `host-metrics.json`(호스트 구역), `/run/iiot/status/edge-status.json`(C05, 계약 `EdgeStatus`), Docker(`docker inspect`, `docker stats`), 인증서 파일, `/proc`(데몬 `iiot-agent run` 이 떠 있는지. cgroup 이 `iiot-agent.service` 면 `[systemd]`, 아니면 `[process]`).
- 이벤트는 ui 가 떠 있는 동안만 기억한다(200건): 화면에서 한 조작의 시작·결과와 그동안의 에이전트 로그 줄, 그리고 2초마다 직전 값과 비교해 찾은 변화(상태, 데몬, 컨테이너 상태·재시작, 동기화·적용 결과, 인증서 교체, 상태 파일 지연·복구, 저널 상태, 브로커, 설비 연결, 명령 스위치, 최근 명령). 변경 없는 자동 동기화는 적지 않는다.
- `edge-status.json` 의 `ts` 가 15초보다 오래됐거나 파일이 없으면 저널 줄과 저널·명령 화면, 컨테이너 상세의 지표 대신 **"상태 정보 지연"** 을 쓴다. 컨테이너 표(Docker)와 호스트 구역은 계속 갱신된다.
- 상태는 색과 함께 항상 글자(`healthy`, `HOLD`, `연결`/`끊김`)로도 쓴다.
- 변경 조작(동기화, 롤백, 갱신, 재시작, 명령 스위치)은 root(euid 0) 일 때만 메뉴에 보이고 키도 동작한다. 모두 감사 기록에 남는다
  (`ui sync`, `ui rollback`, `ui renew`, `ui restart 서비스`, `ui cmd-switch on|off`). 토큰·키는 어느 화면에도 나오지 않는다.
- 언어: `L` 로 한국어와 영어를 바꾼다. `--lang en` 이나 `IIOT_UI_LANG=en` 으로 영어로 시작한다. 번역 표는 `internal/tui/i18n.go` 하나이고,
  화면 글자를 더하면 표에도 넣어야 한다 (`TestEnglishTableCovers` 가 빠진 것을 잡는다). 에이전트가 만든 글(오류, 로그, 인증서 내용)은 옮기지 않는다.
- 터미널이 아니거나 `--once` 면 홈 화면을 색 없이 한 번 출력하고 0 으로 끝난다 (컨테이너가 많으면 줄을 늘려 모두 보인다).
- `localbus` 상세의 접속 수·큐·폐기 수는 상태 파일에 값이 없어 비워 둔다.

### 수집 드라이버 팩 (B05, 계약 2.0: INTERFACES-v2.3)

번들 `bundle.yaml` 의 `driverTemplate` 으로 동작한다. 템플릿이 없는 번들에 `drivers` 를 쓴 엣지 설정은 20 으로 거부한다.

1. 엣지 설정의 `drivers` 를 `iiot/edge-driver/{name}` 의 `version` 태그(없으면 엣지의 `ring` 태그)로 다이제스트에 푼다.
   개발 빌드의 `driver install --dev` 로 넣은 팩이 있으면 그것이 우선한다.
2. 후보 번들의 `trust/driver-sign-*.pub` 로만 서명을 검증한다 (`cosign.pub` 으로 서명한 팩은 거부, S3-20).
3. 종류 확인: 매니페스트의 artifactType·layer 가 드라이버 것이어야 하고, 팩에 `cmdlink.yaml` 이 있으면 거부 (같은 키로 서명하므로 이것이 경계다).
4. `driver.yaml` v2 검사(이름 일치, `apiVersion: iiot/v2`, `spiVersion "2"`, `minHostVer` ≤ `collectorHost.version`, 자원 상한 cpus 1.0·memory 1g,
   `native: false`, `review.id`·`review.reviewers ≥ 1`. `capabilities`·`allowWrite` 는 없다), **`schema/connector.schema.json` 필수·프로파일 v1 (D-4)**,
   `config/driver-denylist.yaml`. 실패한 팩은 디스크에 풀지 않고 `state.json` 의 `rejectedDrivers` 에 적는다.
5. `/opt/iiot/drivers/{name}/{digest hex}/` 에 푼다. 드라이버별로 현재·직전(·직전 조합) 만 남긴다.
6. 템플릿을 드라이버마다 실행해 `render/compose.drivers.yaml` 을 만든다 (변수 `Name Version Digest HostImage Cpus Memory`, `AllowWrite` 없음).
   로컬 버스 `render/localbus/acl.drivers`(계정 `c01-{name}` 은 자기 장치의 `raw`·`birth`·`conn` 쓰기만, INTERFACES-v2.3 §6) 와
   `credentials/c01-{name}`(비밀번호는 처음 한 번 만들어 `/var/lib/iiot/agent/localbus/` 에 보관) 을 쓴다. 기본 계정은 아래 "로컬 버스 계정".
7. **팩을 푼 뒤 엣지 설정을 팩 스키마로 검사한다** (장치 → 드라이버 스키마, 명령 `{endpoint, base, params, deviceParams}` → 링크 스키마, Java `EdgeConfigValidator.validate(c, edge, catalog)` 와 같다).
   위반이면 적용하지 않고 20, 새 설정이면 CONFIG_INVALID 로 적고 기존 조합을 유지한다 (S3-33).
8. 합친 결과(`compose.yaml` + `compose.drivers.yaml` + `compose.cmd.yaml`)에 R1–R13. 같은 서비스 이름이 두 파일에 있으면 거부.
9. 헬스 게이트에서 실패한 컨테이너가 **바뀐 드라이버 서비스뿐**이면 그 드라이버만 직전 다이제스트(새 드라이버면 빼고)로 다시 올리고 `failedDrivers` 에 적는다 (21).

### 명령 링크 팩 (B16-4, INTERFACES-v2.3 §3)

엣지 설정 `commandLinks` 가 있고 `cmd` 프로파일이 켜져 있을 때만 받는다 (꺼져 있으면 받지도 않는다). 번들에 `cmdLinkTemplate`·`cmd.version` 이 있어야 한다.

1. `iiot/edge-cmdlink/{name}` 의 `version` 태그(없으면 `ring` 태그) → 다이제스트 → **드라이버 서명 키**로 서명 검증 (D-7, 번들 키 서명은 거부).
2. artifactType `application/vnd.iiot.edge.cmdlink.v1`·layer `…cmdlink.layer.v1.tar+gzip`, 팩에 `driver.yaml` 이 있으면 거부.
3. `cmdlink.yaml` 검사 (`kind: EdgeCommandLink`, `spiVersion "1"`, `review.reviewers ≥ 2`, `minCmdVer` ≤ 번들 `cmd.version`, `native: false`), 스키마 필수.
4. `/opt/iiot/cmdlinks/{name}/{digest hex}/` 에 푼다 (링크별 최근 2개, 거부는 `rejectedCmdLinks`).
5. 번들 `config/cmd-links.tmpl.yaml`(변수 `.Links = [{Name, Version, Digest}]`)로 `render/compose.cmd.yaml` 을 만든다. 링크가 없으면 `services: {}`.
   덧씌움은 `cmd` 서비스의 `environment`·`volumes` 만 바꿀 수 있다. R13: 명령 링크 마운트는 `cmd` 에만, `/opt/iiot/cmdlinks/{name}/{hex}:/opt/iiot/cmdlinks/{name}:ro` 형태만.
6. 실행은 `-f compose.yaml -f render/compose.drivers.yaml -f render/compose.cmd.yaml`. 링크 갱신 뒤 헬스 게이트에서 **`cmd` 만** 실패하면
   바뀐 링크만 직전 다이제스트로 되돌리고 `failedCmdLinks` 에 적는다 (21, S3-39. C04 3.0.0 은 `CMD_LINKS` 의 링크를 못 올리면 헬스가 DOWN).
7. 적용 조합 `state.json` 에 `cmdlinks{name: digest}`, 상태 `status --json` 에도 `cmdlinks`.

### 로컬 버스 계정 (점검 A-02, `AUDIT-2026-12-31.md` §5.1, S3-41)

로컬 버스 계정 비밀번호는 번들에 없다 (공통 번들 3.1.0). C15 가 엣지마다 만든다.

| 계정 | 쓰는 서비스 | 보관 (처음 한 번 생성, 0600, 디렉터리 0700) | 렌더링 (매 적용, 0644 — 컨테이너 uid 1001 이 읽는다) |
|---|---|---|---|
| `c03` | `uplink` | `/var/lib/iiot/agent/localbus/c03` | `/opt/iiot/current/render/localbus/credentials/c03` |
| `c04` | `cmd` | `…/localbus/c04` | `…/credentials/c04` |
| `c05` | `health` | `…/localbus/c05` | `…/credentials/c05` |
| `c01-{name}` | `collector-{name}` (드라이버마다) | `…/localbus/c01-{name}` | `…/credentials/c01-{name}` |

- 값은 `crypto/rand` 24바이트(hex 48자). 한 번 만들면 바뀌지 않는다 (번들이 바뀌어 릴리스 디렉터리가 새로 생겨도 같은 값을 다시 쓴다).
  `unenroll --purge` 만 보관소를 지운다. 고정 계정 `c01` 은 만들지 않는다. `credentials/` 에는 C15 가 쓴 파일만 남긴다 (그 밖의 파일은 지운다).
- 번들 쪽 약속 (3.1.0): 서비스는 `/opt/iiot/current/render/localbus/credentials/c03:/etc/iiot-localbus/c03:ro` 처럼 **렌더링된 파일**을 붙이고(uplink c03, cmd c04, health c05),
  `localbus` 는 `/opt/iiot/current/render/localbus:/etc/iiot-localbus-render:ro` 디렉터리만 붙인다. `localbus-render` 는 `credentials/` 의 `c03`·`c04`·`c05`·`c01-{name}` 만 계정으로 등록한다.
- 번들 3.0.0 (계정 파일이 번들 `config/localbus/credentials/` 에 있음) 도 2.1.0 에서 그대로 돈다: 그 번들의 서비스와 `localbus-render` 는 번들 파일을 쓰고,
  C15 가 더 렌더링한 `c03`·`c04`·`c05` 는 쓰이지 않는다 (3.0.0 `localbus-render` 는 `c01-{name}` 이 아닌 파일을 무시한다).
- 보관소를 잃어(디스크 교체, 손으로 삭제) 기본 계정 비밀번호가 다시 만들어지면, 렌더링 파일이 바뀐 계정의 서비스(`uplink`·`cmd`·`health`)를 재시작한다
  (파일 하나를 붙인 컨테이너는 교체 전 파일을 보고 있기 때문이다). 로컬 버스에는 SIGHUP 이 간다.
- `config show --rendered` 는 계정 이름만 보이고 값은 보이지 않는다. `diag` 묶음에는 계정 파일을 넣지 않는다.

### 로컬 버스 SIGHUP (B16-7, INTERFACES-v2.3 §6)

`render/localbus` 가 바뀌면 `localbus` 를 재시작하지 않고 `docker kill -s HUP` 을 보낸다. 그 뒤 10초 안에 새로 생긴(비밀번호 파일이 새로 쓰인) 드라이버 계정마다
`docker exec <localbus> mosquitto_sub -h 127.0.0.1 -u c01-{name} -P … -t 'local/v1/raw/#' -C 1 -W 2` 로 붙어 본다 (종료 0·27 성공, 5 등은 다시 시도).
끝내 안 되면 그때만 `restart localbus` 로 대체하고 로그에 경고("SIGHUP 재적재를 확인하지 못했다")를 남긴다. 이번 적용에서 localbus 가 새로 시작됐으면 아무것도 하지 않는다.
SIGHUP 은 `compose up` **앞**에서 보낸다 (새 드라이버 계정이 먼저 있어야 새 collector 가 헬스 게이트를 넘는다). 대체 재시작까지 실패하면(재시작 오류, 재시작 뒤 unhealthy)
`up` 을 하지 않고 적용 실패로 처리한다 (점검 B-02): `lastApply`·`failed` 에 기록하고 직전 조합으로 되돌린 뒤 `ROLLED_BACK`, 종료 21 (사유 `localbus reload: …`).
조합이 그대로인 재적용(reconcile)에서 실패하면 되돌릴 것이 없으므로 `DEGRADED` + 21 이다.
드라이버를 추가해도 다른 컨테이너 재시작은 0 이다 (S3-19).

- 적용 조합은 `state.json` 의 `(deployRev, configRev, drivers{name: digest}, cmdlinks{name: digest})`. 실패 기록 키도 팩을 포함한다(팩이 없으면 예전 키와 같다).
- 팩 하나를 쓸 수 없으면 지금 쓰는 다이제스트(없으면 직전)를 유지하고 20 으로 알린다. 대신할 것이 없으면 조합 전체를 적용하지 않는다(기존 수집 유지, S3-21).
  지금 쓰는 다이제스트가 거부 목록에 오르면 직전 다이제스트로 되돌린다 (S3-30).
- 엣지 설정 공통 검사(프로토콜을 모른다, B16-3): ID·중복·태그 이름·`type`, `connector` ∈ `drivers` 또는 `vendor`, `command.link` ∈ `commandLinks`,
  `command.base` 필수, 화이트리스트, `commandLinks` 는 `cmd` 프로파일과 명령 있는 장치가 필요. `opcua`·`modbus`·`lora` 이름은 코드에 없다
  (변환 규칙 `edgeconfig/migrate.go` 의 "링크가 있던 connector" 목록만 계약 `EdgeConfigMigrator.LINKABLE` 그대로).
- 렌더링: `render/uplink.yaml` = 엣지 설정 `uplink` 항목 원문(없으면 `{}`). 바뀌면 `uplink` 재시작 (C03 `UPLINK_SETTINGS_FILE`).
- 설정만 바뀌었을 때 재시작: 바뀐 장치의 `collector-{connector}`, command 가 걸린 장치면 `cmd`, uplink.yaml 이 바뀌면 `uplink`. ACL·계정 변경은 SIGHUP.
  릴리스(번들)가 바뀌면 예전처럼 `/opt/iiot` 를 마운트한 컨테이너 전부.

`bundlectl` (팩·변환):

| 명령 | 동작 | 종료 코드 |
|---|---|---|
| `push-driver (--dir\|--file) --registry H --key driver-sign.key [--ring R] [--plain-http] [--no-sign] [--no-validate]` | `driver.yaml` v2 + 스키마 필수·프로파일 v1 + `cmdlink.yaml` 없음 검사 뒤 `iiot/edge-driver/{name}:{version}` (version 태그는 바꾸지 않는다) | 0 / 1 (검사 실패·게시 실패) |
| `verify-driver --ref … --pub driver-sign.pub [--host-ver 3.0.0]` | 서명·종류·`driver.yaml`·스키마 | 0 / 1 |
| `push-cmdlink (--dir\|--file) --registry H --key driver-sign.key [--ring R] …` | `cmdlink.yaml`(`review.reviewers ≥ 2`) + 스키마 필수 + `driver.yaml` 없음 검사 뒤 `iiot/edge-cmdlink/{name}:{version}`. **검수 규칙은 `--no-validate` 로도 넘기지 못한다** | 0 / 1 |
| `verify-cmdlink --ref … --pub driver-sign.pub [--cmd-ver 3.0.0]` | 서명·종류·`cmdlink.yaml`(`minCmdVer`)·스키마 | 0 / 1 |
| `migrate-config --file in.yaml [-o out.yaml]` | `iiot/v1` → `iiot/v2` (계약 `EdgeConfigMigrator` 와 같은 규칙). 이미 v2 면 그대로 | 0 문제 없음 / 3 변환했지만 고칠 곳 있음(표준 오류에 목록, 결과는 씀) / 1 오류 |
| `push-config --file … [--no-validate]` | 구조(`iiot/v1`·옛 필드·알 수 없는 필드)·공통 검사 뒤 게시 (팩 스키마 검사는 콘솔·C15) | 0 / 1 |
| `policy --compose compose.yaml [--drivers compose.drivers.yaml] [--cmd compose.cmd.yaml]` | 합친 결과에 R1–R13 | 0 / 1 |

`--no-validate` (시험용) 가 하는 일 (점검 2026-12-31):

| 명령 | `--no-validate` 로 넘기는 것 | 넘기지 못하는 것 |
|---|---|---|
| `push-config` | 구조·공통 검사 전부 | — |
| `push-driver` | `driver.yaml` 규칙 위반(spiVersion, native, 자원 상한, review 등), 스키마 없음·프로파일 밖 | 매니페스트가 없거나 읽을 수 없는 팩, 이름 형식 |
| `push-cmdlink` | `cmdlink.yaml` 의 그 밖의 규칙 위반, 스키마 없음·프로파일 밖 | 위와 같음 + **검수 규칙 (`review.id`, `review.reviewers ≥ 2`)** |

넘긴 검사 실패는 표준 오류에 `검사: …` 로 찍힌다. 엣지(C15)는 같은 검사를 다시 하므로 그렇게 게시한 아티팩트는 엣지에서 20 으로 거부된다 — 우회는 거부 경로를 시험하는 용도뿐이다.
PLC 쓰기 코드(명령 링크)의 2인 검수만은 도구에서도 우회를 막았다: 1인 검수 링크는 `--no-validate` 로도 게시되지 않는다 (종료 1, "검수 규칙 위반은 --no-validate 로도 게시할 수 없다").
서명 키를 가진 사람이 다른 도구로 직접 올린 1인 검수 링크는 C15 가 거부한다 (`review.reviewers must be >= 2 for a command link`, 단위 시험 `TestCmdLinkRejected`).

## 4. 동작 요약 (스펙과 다른 점은 6장)

- **동기화**: 엣지 설정 `iiot/edge-config/{edge 소문자}:current` → 서명 검증 → 스키마·ID 검증 → `ring` 으로 `iiot/edge-bundle:{ring}` → 서명 검증 →
  (메모리에서) 정책 R1–R13, `apiVersion: iiot/v2`·`contractVer: "2.0"`, `minAgentVer` → `/opt/iiot/releases/{digest}/` 에 푼다. 서명·정책에 실패한 번들은 디스크에 풀지 않는다.
- **적용 단위**는 (공통 번들 다이제스트, 엣지 설정 다이제스트) 조합이다. 실패한 조합은 `state.json` 의 `failed` 에 적고 다시 시도하지 않는다.
  거부한 번들 다이제스트는 `rejected` 에 사유와 함께 적는다.
- **적용**: 렌더링 → 이미지 레지스트리 고정 확인(`docker compose config --images` 가 모두 `agent.yaml` 의 레지스트리) → `current` 링크 교체 →
  `docker compose pull` → `up -d --wait --wait-timeout {healthGateSeconds} --remove-orphans` → 꺼진 프로파일의 컨테이너 삭제 → 성공 기록, 오래된 릴리스 정리.
  Compose 프로젝트 이름은 `iiot-edge`, 프로젝트 디렉터리는 `/opt/iiot/current`.
- **롤백**: 직전 조합으로 다시 렌더링하고 `up`. 상태 `ROLLED_BACK`.
- **전원 차단**: 적용 전에 `pending` 을 `state.json` 에 적는다. 다음 실행(데몬 기동 또는 `sync`)이 `pending` 을 보면 링크를 적용 완료된 릴리스로 되돌리고,
  반쯤 푼 릴리스를 지우고, 1단계부터 다시 한다.
- **헬스 감시**: `health` 간격마다 컨테이너 상태를 읽어 2회 연속 unhealthy 면 `docker restart` (기본 간격 20초. 스펙 §6.5 의 30초·3회와 다르다. 6장 참고). `/run/iiot/host-metrics.json` 을 임시 파일 + rename 으로 쓴다.
  unhealthy·정지 컨테이너가 있거나 인증서 잔여 7일 이하면 `DEGRADED`.
- **인증서 갱신**: `certCheck` 간격마다 잔여 30일 이하이면 같은 키로 `simplereenroll`(현재 인증서 mTLS) → 파일 교체 → `uplink` 서비스 재시작.
  실패하면 `certRenewFailures` 증가, 503 이면 5분 뒤 재시도.

### 커넥터 파일 형식 (런타임 팀이 읽는다)

`/opt/iiot/current/render/connectors/{deviceId}.yaml` — 장치마다 1개. **edge-config.yaml 의 `devices[]` 항목 하나를 그대로** YAML 매핑으로 쓴다
(키는 계약 라이브러리 `EdgeConfig.Device` 와 같다. 모르는 키도 지우지 않고 그대로 옮긴다). `edgeNodeId`, `groupId` 같은 상위 값은 넣지 않는다.
장치가 설정에서 빠지면 파일도 지운다. 파일은 임시 파일 + rename 으로 바꾼다.

```yaml
# render/connectors/PLC-03.yaml
deviceId: PLC-03
connector: opcua
endpoint: opc.tcp://10.20.3.13:4840
scanIntervalMs: 1000
params: {security: none}
tags:
  - {tag: weld/current, type: Float, engUnit: A, addr: 'ns=3;s="DB10"."Weld"."Current"'}
  - {tag: weld/current_sp, type: Float, engUnit: A, addr: 'ns=3;s="DB10"."Weld"."CurrentSp"'}
command:
  link: opcua
  base: 'ns=3;s="DB20"."Cmd"'
  whitelist: [{commandCode: 1201, tag: weld/current_sp, min: 80.0, max: 320.0}]
```

커넥터 설정이나 릴리스가 바뀌었는데 Compose 가 다시 만들지 않은 컨테이너 가운데 `/opt/iiot/` 아래를 마운트한 것은 에이전트가 재시작한다
(bind mount 는 컨테이너 시작 시점의 `current` 링크 대상을 잡고 있기 때문이다). 런타임은 시작할 때 파일을 읽으면 된다.

`render/.env` 는 계약 `BundleSpec.ENV_KEYS` 의 8개 키만, 그 순서로 쓴다: `IIOT_REGISTRY`(= `agent.yaml` 의 `registry`), `IIOT_BROKER_URL`, `COMPOSE_PROFILES`,
`IIOT_JOURNAL_RETAIN_HOURS`, `IIOT_JOURNAL_REPLAY_FACTOR`, `IIOT_JOURNAL_REWIND_SECONDS`, `IIOT_JOURNAL_COMMIT_MS`, `IIOT_CONTRACT_VER`(= `bundle.yaml` 의 `contractVer`).
저널 값은 엣지 설정 `journal.{retainHours, replayFactor, rewindSeconds, commitMs}` 이고 없으면 72 / 5 / 10 / 1000 이다 (`IIOT_JOURNAL_COMMIT_MS` 는 점검 B-05 에서 추가. 번들 `uplink` 가 환경변수로 받는다).

신뢰 키: 번들 `trust/` 의 `cmd-sign-*.pub` 만 `/etc/iiot/trust/` 로 복사하고, 번들에 없는 `cmd-sign-*.pub` 는 지운다.
`cosign.pub`, `ca-roots.pem` 은 번들이 바꾸지 못한다.

## 5. 시험 키트

```bash
# 사전: 개발 PKI
docker compose -f shared/dev-pki/compose.yaml run --rm pki-init

KIT=l2-edge/host/spec02-deploy-agent/testkit
flock /tmp/iiot-docker.lock $KIT/kit.sh up          # 이미지 빌드, registry + mock-est + edge-host 기동, hello 이미지·번들·설정 게시
$KIT/kit.sh code K7QF-2M9P                          # 모의 EST 에 등록 코드 추가 (사이트 콘솔의 코드 발급 흉내)
echo K7QF-2M9P | docker exec -i iiot-agent-kit-edge-host-1 iiot-agent enroll --site est.p03.local --plain-http
$KIT/kit.sh edge iiot-agent status
$KIT/kit.sh edge docker ps                          # 안쪽 docker 의 iiot-edge 컨테이너
$KIT/kit.sh push hello-v2 && $KIT/kit.sh edge iiot-agent sync
$KIT/kit.sh push bad-ports && $KIT/kit.sh edge iiot-agent sync     # 종료 코드 20
$KIT/kit.sh code XPRD-2222 WELD-EDGE-012 600 365    # kit.sh code <코드> [엣지] [ttl초] [유효일수] [등록 정보의 엣지 ID]
$KIT/kit.sh down

# 수용 시험 전체 (올리기 → 확인 → down -v)
flock /tmp/iiot-docker.lock $KIT/tests/acceptance.sh
# 통합 스택이 iiot/edge-host:dev·iiot/bundlectl:dev 를 쓰는 중이면 다른 태그로 (그 이미지를 덮어쓰지 않는다)
KIT_TAG=kit flock /tmp/iiot-docker.lock $KIT/tests/acceptance.sh
```

| 구성 | 내용 |
|---|---|
| `registry` | `registry:2`, 호스트 포트 5001, 키트 네트워크 이름 `harbor.p03.local:5000` (평문 HTTP) |
| `mock-est` | 모의 EST. 호스트 포트 8444, 네트워크 이름 `est.p03.local:8443`. 서버 인증서 `shared/dev-pki/out/est/server.{crt,key}`, 발급 CA `ca.{crt,key}` |
| `edge-host` | 엣지 PC 흉내 (privileged DinD + `iiot-agent`). 아래 5.2 |
| `hello` 번들 | 공통 번들 3.0.0 형식. busybox 컨테이너 2개: `uplink`(프로파일 `core`), `vendor-hello`(프로파일 `vendor-hello`). 헬스체크, 다이제스트 고정 |
| `hello2` 번들 | 3.1.0 형식(`minAgentVer: 2.1.0`, 로컬 버스 계정 파일 없음) + `driverTemplate`·`cmdLinkTemplate`. `localbus` 흉내(SIGHUP 에 `c03`·`c04`·`c05`·`c01-{name}` 계정을 다시 읽고, `mosquitto_sub` 흉내는 다시 읽은 계정이면 27·아니면 5), `uplink`·`cmd` 는 렌더링된 `c03`·`c04` 를 붙인다. `cmd` 흉내(링크에 `broken` 이 있으면 unhealthy) |
| 팩 | `kit.sh push-driver NAME VER [signed\|unsigned\|bundlekey\|broken\|native\|noschema\|spi1]`, `kit.sh push-cmdlink NAME VER [signed\|bundlekey\|broken\|reviewers1\|noschema]`. 키트 `opcua` 드라이버 스키마는 `endpoint ^opc\.tcp://`·`params.security` 를 본다. `reviewers1` 은 게시되지 않는다 (bundlectl 이 `--no-validate` 로도 거부, 종료 1) |
| `bad` 번들 | `bad-unsigned`(서명 없음), `bad-ports`(R2), `bad-health`(헬스 미통과), `bad-foreign`(다른 레지스트리, R1) |

### 5.1 모의 EST (`iiot/mock-est:dev`)

스펙 00 §7 과 같은 계약이다. 요청 본문은 base64 PKCS#10, 응답은 base64 PKCS#7(certs-only).

| 환경변수 | 뜻 |
|---|---|
| `EST_EDGES` | 등록 목록 `edge:group,…` (기본 `WELD-EDGE-012:HHI-D01-P03`) |
| `EST_TOKENS` | 1회용 토큰 `토큰:엣지[:ttl초[:유효일수]],…` |
| `EST_VALID_DAYS` | 인증서 유효기간 (기본 365) |
| `EST_CA_CERT`, `EST_CA_KEY`, `EST_TLS_CERT`, `EST_TLS_KEY`, `EST_ADDR` | 기본 `/pki/ca.crt`, `/pki/ca.key`, `/pki/est/server.crt`, `/pki/est/server.key`, `:8443` |

| 동작 | 응답 |
|---|---|
| `simpleenroll` 토큰 없음·모름·만료·사용됨 | 401 |
| CSR 의 CN 이 토큰의 엣지와 다르거나 등록 목록에 없음 | 403 (토큰은 소모하지 않는다) |
| 그 엣지에 유효한 인증서가 이미 있음 | 409 |
| `simplereenroll` 클라이언트 인증서 없음 / CN 불일치 | 401 / 403 |
| `POST /admin/pki?available=false` 뒤 | 503 |
| 엣지당 1시간 `simplereenroll` 이 `EST_REENROLL_LIMIT`(기본 3) 회를 넘음 | 429 + `Retry-After` |

시험용 관리 API (인증 없음, 개발 전용): `POST /admin/codes?code=&edge=&registry=&ra=&raCaSha256=[&groupId=][&ttl=][&validDays=][&packEdge=][&hosts=이름=IP,…]`(등록 코드),
`/admin/tokens?token=&edge=&ttl=&validDays=`, `/admin/edges?edge=&group=`, `/admin/reset?edge=`, `/admin/pki?available=`,
`/admin/ratelimit?limit=N&reset=EDGE`, `GET /admin/state`.

### 5.2 엣지 호스트 컨테이너 (`iiot/edge-host:dev`) — 통합에서 다시 쓰는 법

`docker:27-dind` 위에 `iiot-agent`(개발 빌드, `IIOT_DEV=1`)를 넣은 이미지다. 시작하면 안쪽 `dockerd` 를 띄우고, 신뢰 앵커를 `/etc/iiot/trust` 에 복사하고,
`iiot-agent run` 을 계속 돌린다(끝나면 2초 뒤 다시 띄움 = systemd `Restart=always` 흉내). 번들의 컨테이너는 **안쪽 docker** 에서 돈다.

필요한 것

- `privileged: true` (DinD. 개발 환경 전용)
- 마운트: `shared/dev-pki/out/trust` → `/trust-src` (읽기 전용). `cosign.pub`, `ca-roots.pem` 이 들어 있어야 한다
- 네트워크: 레지스트리와 RA 의 DNS 이름이 풀려야 한다. RA 서버 인증서의 SAN 이 `IIOT_RA` 의 호스트 이름과 같아야 한다
- 안쪽 컨테이너가 닿아야 하는 곳(사이트 브로커, 시뮬레이터)은 안쪽 docker 의 NAT 를 거쳐 edge-host 컨테이너의 네트워크로 나간다.
  안쪽 컨테이너는 Compose 네트워크 DNS 를 edge-host 를 통해 그대로 쓴다 (안쪽 dockerd 가 edge-host 의 resolv.conf 를 물려준다)

| 환경변수 | 뜻 | 통합 값 예 |
|---|---|---|
| `IIOT_REGISTRY` | 레지스트리 `host:port`. 안쪽 dockerd 의 `--insecure-registry` 로도 들어간다 | `harbor.p03.local:5000` |
| `IIOT_REGISTRY_PLAIN_HTTP` | `true`(기본)면 평문 HTTP | `true` |
| `IIOT_RA` | 등록 프록시 URL | `https://est.p03.local:8443` |
| `IIOT_EDGE_ID` | 엣지 ID | `WELD-EDGE-012` |
| `IIOT_ENROLL_CODE` / `IIOT_ENROLL_CODE_FILE` | 등록 코드 (자동 등록용. 사이트 주소는 `IIOT_SITE`, 없으면 `IIOT_RA`) | |
| `IIOT_AUTO_ENROLL` | `true` 면 시작할 때 `enroll` 실행 (기본 `false`) | `true` 또는 수동 |
| `IIOT_SYNC_INTERVAL`, `IIOT_HEALTH_INTERVAL`, `IIOT_CERT_CHECK_INTERVAL`, `IIOT_HEALTH_GATE` | `agent.yaml` 값 (enroll 때 기록). 비우면 5m / 20s / 24h / 120 | `30s`, `30s`, `1h`, `120` |
| `IIOT_INSECURE_REGISTRIES` | 추가 insecure-registry (공백 구분) | |
| `IIOT_TRUST_SRC` | 신뢰 앵커 원본 (기본 `/trust-src`) | |

통합 compose 예

```yaml
  edge-host:
    image: iiot/edge-host:dev
    build: { context: ., dockerfile: l2-edge/host/spec02-deploy-agent/Dockerfile, target: edge-host }
    privileged: true
    mem_limit: 2g            # 런타임 번들(JVM 여러 개)이 안쪽에서 돈다
    environment:
      IIOT_REGISTRY: harbor.p03.local:5000
      IIOT_RA: https://est.p03.local:8443
      IIOT_EDGE_ID: WELD-EDGE-012
      IIOT_SYNC_INTERVAL: 30s
    volumes:
      - ./shared/dev-pki/out/trust:/trust-src:ro
    networks: [site-dmz, edge-ot]      # 레지스트리·C20·브로커, 시뮬레이터
```

수동 등록과 확인

```bash
echo "$CODE" | docker exec -i <edge-host> iiot-agent enroll --site est.p03.local --plain-http   # CODE = 콘솔 POST /api/edges/{edge}/code 의 code
docker exec <edge-host> iiot-agent status          # 0 = RUNNING
docker exec <edge-host> docker ps                  # iiot-edge-* 컨테이너
docker exec <edge-host> cat /run/iiot/host-metrics.json
docker exec <edge-host> tail -f /var/log/iiot-agent.log
```

자동 등록(`IIOT_AUTO_ENROLL=true` + `IIOT_ENROLL_CODE`)은 컨테이너가 뜰 때 `iiot-agent enroll --site …`에 코드를 표준 입력으로 넣는다. 등록에 실패해도 컨테이너는 떠 있고, 원인을 고친 뒤 수동 명령을 다시 실행하면 된다.
`/etc/iiot`, `/opt/iiot` 는 컨테이너 파일시스템에 있다. 컨테이너를 지우면 등록이 사라지므로(C20 쪽은 409) 유지하려면 볼륨을 붙인다.

번들과 설정 게시 (통합에서도 같은 도구)

```bash
docker run --rm --network <레지스트리가 보이는 네트워크> -v $PWD:/w -v $PWD/shared/dev-pki/out/cosign:/keys:ro iiot/bundlectl:dev \
  push-bundle --dir /w/<번들 디렉터리> --ref harbor.p03.local:5000/iiot/edge-bundle:ring-25 --key /keys/cosign.key --plain-http
docker run --rm --network <…> -v $PWD:/w -v $PWD/shared/dev-pki/out/cosign:/keys:ro iiot/bundlectl:dev \
  push-config --file /w/edge-config.yaml --ref harbor.p03.local:5000/iiot/edge-config/WELD-EDGE-012:current --key /keys/cosign.key --plain-http
```

`push-bundle` 은 정책 위반이 있으면 올리지 않는다(`--no-policy` 로 끔). `push-config` 는 스키마 검증에 실패하면 올리지 않는다(`--no-validate`).
둘 다 표준 출력에 `<registry>/<repo>@sha256:…` 한 줄을 낸다.

## 6. 스펙과 다르게 한 것, 계약에 올릴 후보

### 헬스 감시 기본값 (S2-07 결정, 2026-12-01)

스펙 §6.5 는 "30초마다 확인, unhealthy 3회 연속이면 재시작"이고 §10 의 S2-07 은 "90초 이내 재시작"이다. 둘은 함께 지킬 수 없어서 기본값을 바꿨다.

| 단계 | 스펙 값 | 바꾼 값 | 걸리는 시간 (바꾼 뒤) |
|---|---|---|---|
| Docker 가 unhealthy 로 판정 (번들 헬스체크, 스펙 03) | 10초 × 6회 | 10초 × 3회 (로컬 버스는 5초 × 6회) | 30–40초 (검사마다 타임아웃 3초가 더해진다) |
| C15 가 재시작 결정 | 30초 × 3회 연속 | 20초 × 2회 연속 | 20–40초 |
| 재시작 실행 (`docker restart`) | | | 약 10초 (멈춘 프로세스는 종료 대기 10초를 다 쓴다) |
| 합계 | 120–150초 | | 60–90초. 실측 74초 |

- 연속 횟수를 줄여도 되는 이유: Docker 가 이미 여러 번 연속 실패를 확인한 뒤에 unhealthy 로 바꾼다.
- 지표 파일(`/run/iiot/host-metrics.json`)도 헬스 주기에 맞춰 20초마다 쓰인다. 스펙 00 §9 의 "30초"보다 잦다.
- `agent.yaml` 의 `intervals.health` 로 주기를 바꿀 수 있다. 연속 횟수는 코드 상수(`unhealthyRestart`)다.

| 항목 | 내용 |
|---|---|
| **엣지 설정 저장소 이름은 소문자** | OCI 저장소 이름은 소문자만 된다. `registry:2` 는 `iiot/edge-config/WELD-EDGE-012` 에 404 를 돌려준다(확인함). 에이전트와 `bundlectl` 은 저장소 이름을 소문자로 바꿔 `iiot/edge-config/weld-edge-012` 를 쓴다. **스펙 04 콘솔(Java)도 소문자로 올려야 한다.** 계약 라이브러리 `BundleSpec.configRepo()` 에 올릴 후보 |
| `current` 링크를 바꾸는 시점 | 스펙 §6.3 은 성공 뒤(5단계)에 바꾸지만, 번들이 `/opt/iiot/current/render/…` 를 마운트하므로 `up` 전에 새 릴리스를 가리켜야 컨테이너가 새 설정을 본다. `up` 직전에 바꾸고 실패하면 되돌린다. `deployRev`·`configRev` 기록은 성공 뒤에만 한다 |
| 프로파일에서 빠진 서비스 | `--remove-orphans` 는 compose 파일에 정의된 서비스를 지우지 않는다. `up` 뒤에 켜지지 않은 프로파일의 컨테이너를 에이전트가 지운다 |
| 설정만 바뀐 컨테이너 | 4장 참고: `/opt/iiot/` 를 마운트한 컨테이너를 재시작한다 |
| OCI 받기 | ORAS 라이브러리 대신 Distribution API 를 직접 부른다 (manifest·blob GET/PUT 만 필요). 의존성 2개로 끝난다 |
| 서명 검증 | cosign 라이브러리 대신 CONVENTIONS §8 의 정적 키 검증을 직접 구현했다. payload 의 `docker-reference` 는 보지 않는다(미러 주소가 다를 수 있다). 다이제스트와 서명만 본다 |
| 레지스트리 인증 | 익명 또는 Basic(`IIOT_REGISTRY_USER`/`IIOT_REGISTRY_PASSWORD` 환경변수)만. Harbor 의 토큰(Bearer) 인증 흐름은 없다 |
| CSR 의 SAN | 최초 등록 때 사람이 넣는 값은 4개라 그룹 ID 를 모른다. CSR 은 `CN={edge}` 만 담고, 받은 인증서의 CN 과 SAN URI(`urn:iiot:*:{edge}`), OU = SAN 의 그룹을 확인한다. 갱신 CSR 은 OU 와 SAN URI 를 담는다 |
| 409 | 로컬에 인증서가 있으면 `simplereenroll` 로 전환한다. 없으면 12 로 끝내고 RA 에서 폐기하라고 안내한다 |
| 503 (enroll) | CLI 는 기다리지 않고 12 로 끝낸다(운영자가 다시 실행). 데몬의 갱신은 5분 뒤 재시도한다 |
| `clockOffsetMs` | `chronyc -c tracking` 값. chrony 가 없으면 0 (edge-host 컨테이너는 0) |
| `host-metrics.json` 의 `containers[].name` | Compose 서비스 이름 (`uplink`). 스펙 예시와 같다 |

## 7. 수용 기준

"확인"은 `testkit/tests/acceptance.sh` 를 DinD 엣지 호스트에서 실제로 돌린 결과다. 시간을 줄이려고 간격을 줄였다
(health 5초, 헬스 게이트 30초, certCheck 15초, S2-09 에서 sync 10초). 운영 기본값(20초, 120초, 24시간, 5분)으로 돌린 것은 아니다.

| # | 시험 | 구현 | 확인 | 근거 (acceptance.sh, 단위 시험) |
|---|---|---|---|---|
| S2-01 | 새 PC에서 `enroll` 1회 | 예 | 확인 | 종료 0, RUNNING, 인증서 CN, 컨테이너 2개 healthy, 8초 (hello 번들 기준). `.env` 키·커넥터 파일·재실행·토큰 미저장도 확인 |
| S2-02 | 만료·없는 등록 코드 | 예 | 확인 | 없는·만료 코드 모두 종료 10, 인증서 없음 (예전에는 토큰으로 봤다. 토큰 직접 입력은 2027-01-02에 없앰) |
| S2-03 | 등록값과 다른 ID | 예 | 확인 | 등록 정보의 엣지 ID 가 사이트 등록값과 다르면 종료 11, 인증서 없음 (PKI 가 다른 CN 을 돌려주는 경우는 단위 시험) |
| S2-04 | 서명 없는 번들 | 예 | 확인 | 종료 20, 릴리스 유지, 디스크에 풀지 않음 |
| S2-05 | 포트 게시 번들 | 예 | 확인 | 종료 20, `R2 … ports is forbidden`. 다른 레지스트리 이미지는 `R1` |
| S2-06 | 헬스 미통과 번들 | 예 | 확인 (게이트 30초) | 종료 21, ROLLED_BACK, 직전 릴리스 healthy, 같은 다이제스트 재시도 안 함. 120초 게이트로는 돌리지 않음 |
| S2-07 | 컨테이너 hang 주입 | 예 | 확인 (운영 기본값: health 20초, 2회 연속) | 2026-12-01 통합 환경에서 실제 런타임 번들의 `uplink` 프로세스를 정지(SIGSTOP)시켜 측정: 36초에 Docker가 unhealthy 판정, 63초에 C15가 재시작 결정, 74초에 재시작 완료. 기준 90초 이내 (6장) |
| S2-08 | 레지스트리 중단 | 예 | 확인 | 종료 20(unreachable), 릴리스·컨테이너 유지, 복구 뒤 새 릴리스 적용 (수동 `sync` 로 확인) |
| S2-09 | 컨테이너를 손으로 삭제 | 예 | 확인 (sync 10초) | 데몬의 주기 동기화가 다시 만든다 |
| S2-10 | 프로파일 변경 | 예 | 확인 | `vendor-hello` 를 끄면 그 컨테이너만 삭제, `uplink` 는 같은 컨테이너. 다시 켜면 추가 |
| S2-11 | 다른 엣지의 설정 번들 | 예 | 확인 | 종료 20, CONFIG_INVALID, `configRev` 유지, 컨테이너 계속 실행. 서명 없는 설정도 같다 |
| S2-12 | 잔여 30일 인증서 | 예 | 일부 확인 | 20일짜리 인증서 → 데몬이 `simplereenroll` 로 갱신, `uplink` 재시작. "데이터 유실 없음"은 hello 번들로 볼 수 없다 |
| S2-13 | 적용 도중 전원 차단 | 예 | 일부 확인 | 적용 중 에이전트와 compose 를 `kill -9` → state.json 이 SYNCING + pending → 다시 `sync` 하면 RUNNING, 링크 일치. 실제 전원 차단은 아님 |
| S2-14 | 지표 파일 | 예 | 확인 (health 5초) | 키·타입이 스펙 00 §9 와 일치, 주기 갱신, 임시 파일 없음 |

### v2.2 추가 (B14 온보딩·관리·대시보드, B05 드라이버 팩)

| # | 시험 | 구현 | 확인 | 근거 (acceptance.sh, 단위 시험) |
|---|---|---|---|---|
| S2-15 | 골든 이미지 실제 PC 에서 등록 코드로 enroll (사전 점검 포함) | 예 (dev 경로) | 미확인 | 골든 이미지·TPM 없음. DinD 에서 `preflight`(TPM SKIP)·등록 코드 `enroll --site`(hosts 관리 구역, `--health-gate 240s`)를 본다. 없앤 인자(`enroll --pack`, `--edge/--token`, `preflight --pack`)는 2 (꾸러미 방식은 2027-01-02에 없앰) |
| S2-16 | TPM 이 없는 PC | 예 | 단위 시험 | 운영 모드 `preflight` → `FAIL tpm`, 30 (`TestPreflight`) |
| S2-17 | 시각 오차 5분 | 예 | 단위 시험 | RA 응답 `Date` 대비 60초 초과 → `FAIL clock`, 30 (`TestPreflight`) |
| S2-18 | 등록 정보 `raCaSha256` 변조 | 예 | 확인 | 변조한 지문을 등록 코드로 받게 하면 30, 모의 EST 발급 기록 없음(토큰 미사용). 같은 토큰으로 정상 등록 성공은 내부 함수 단위 시험 (`TestEnrollWithPack`) |
| S2-19 | 코드·토큰 검색 0건 | 예 | 확인 (디스크·로그) | 코드를 표준 입력으로 주면 프로세스 목록의 인자에 없음. 감사 기록은 `--code` 값을 `***` 로 |
| S2-20 | 디스크 교체 뒤 reissue → enroll | 예 (`reenroll`) | 단위 시험 | 409 면 12 + 키·인증서 복구, reissue(모의 `Reset`) 뒤 새 키·새 일련번호, 릴리스 유지 (`TestReenroll`). 브로커 접속 거부는 P4 |
| S2-21 | `unenroll --purge` | 예 | 확인 + 단위 시험 | 불일치 33·아무것도 안 지움(키트), purge 로 인증서·키·저널·릴리스 삭제·컨테이너 0 (`TestUnenroll`, 다른 루트에서 키트). 삭제 범위는 아래 B-04 |
| S2-22 | 원격 SSH 세션 cmd-switch on | 예 | 확인 + 단위 시험 | `SSH_CONNECTION` 있으면 32, 스위치 그대로. SSH_* 없이 부모 프로세스가 `sshd` 여도 32 (키트: 이름이 `sshd` 인 스크립트 아래에서 `env -i` 로 실행). logind 원격 세션·audit 세션 ID·자기 이름 제외는 `TestRemoteSessionSignals`. 실제 SSH 로그인으로는 돌려 보지 않았다 |
| S2-23 | `endpoint set` 잘못된 주소 | 예 | 확인 | 31, `agent.yaml` 그대로, status 0 |
| S2-24 | 전원 재투입 | 예 (데몬 첫 동기화 즉시) | 미확인 | systemd 실기 없음 |
| S2-25 | `ui` 홈 | 예 | 확인 (엣지 쌍 `ui --once`) + 단위 시험 | 홈에 에이전트·호스트·컨테이너·이벤트, 80열 이내, 80×24·값 출처 (`TestHomeFits80x24`, 한국어·영어) |
| S2-26 | 서비스 선택 → 상세, Esc | 예 | 단위 시험 | `TestNavigation` (실제 터미널 조작은 하지 않음) |
| S2-27 | health 정지 → 상태 정보 지연 | 예 | 확인 (파일 없음) | 키트에 C05 가 없어 항상 "상태 정보 지연". 15초 기준은 `TestStale` |
| S2-28 | 수집 주기 바꿔 `s` | 예 | 단위 시험 | 설정만 바뀌면 바뀐 장치의 `collector-{connector}` 만 재시작 (`render.RenderDetail` + `restartTargets`). 런타임 통합은 미확인 |
| S2-29 | 자동 동기화 중 `sync` | 예 | 확인 | 잠금을 쥔 동안 `sync` → 30초 뒤 23, 풀리면 실행 (`TestLockBusy`) |
| S2-30 | 잔여 300일 인증서 `renew` | 예 | 확인 | 0, 새 일련번호, uplink 재시작 후 healthy. 저널 HOLD → LIVE 는 hello 번들로 볼 수 없음 |
| S2-31 | 1시간 4번째 renew | 예 | 확인 | 모의 EST 429 → 24, 일련번호 그대로, 감사 기록 `exit 24` |
| S2-32 | `sync --check` | 예 | 확인 | 1(변경 있음)·요약 출력·재시작 0·링크 그대로, 적용 뒤 0. 서명 없는 번들은 20 (`TestSyncCheck`) |
| S2-33 | 터미널 아님 `ui --once` | 예 | 확인 | 0, 색 이스케이프 없음 (`TestOnceNonTTY`) |
| S2-34 | 일반 계정 `ui` | 예 | 단위 시험 (키트 문구는 2027-01-01 화면에 맞춰 고침, 다시 돌리지 않음) | `su nobody` 로 `[b]롤백`·`[r]재시작` 없음, 화면 안 실행 키도 없음, 키도 무시 (`TestRootOnlyKeys`) |
| S3-19 (재) | 새 드라이버 팩 추가 | 예 | 확인 | 번들 다이제스트 그대로, `collector-xgt` 1개, uplink·collector-opcua·**localbus** 시작 시각 그대로, localbus 는 SIGHUP 으로 `c01-xgt` 를 읽음, 대체 재시작 경고 없음 (`TestDriverAddOnlyNewService`: 재시작 0·`HUP`·`mosquitto_sub -u c01-xgt`, `TestLocalbusSighupFallback`: 인증 실패 5 → restart 대체) |
| S3-20 | 무서명·번들 키 서명 팩 | 예 | 확인 | 20, 풀지 않음, 기존 다이제스트 유지 |
| S3-21 | spiVersion·minHostVer | 예 | 단위 시험 | 20, 풀지 않음 (`spiVersion 1 not supported (want 2)`, `minHostVer 4.0.0 > collector-host 3.0.0`). 새 번들의 수집 호스트와 맞지 않는 드라이버가 있으면 번들 통째로 거부 |
| S3-22 | 드라이버 갱신본 헬스 미통과 | 예 | 확인 | 21, 그 드라이버만 직전 다이제스트, uplink·collector-xgt 무중단, `lastApply.result=partial` |
| S3-23 | 다른 장치 토픽 발행 | 예 (ACL 렌더링) | 단위 시험 | `acl.drivers` 가 자기 장치 토픽만. 실제 거부는 P3 localbus 가 이 파일을 읽어야 한다 |
| S3-24 | 자원 상한·native | 예 | 단위 시험 | `resources.cpus exceeds 1.0`, `resources.memory exceeds 1g`, `native libraries are not allowed` |
| S3-30 | 거부 목록 다이제스트 | 예 | 단위 시험 | 20, 적용돼 있던 것은 직전 다이제스트로 (`TestDriverDenylist`) |

### B16 (계약 2.0, 명령 링크, SIGHUP)

| # | 시험 | 구현 | 확인 | 근거 |
|---|---|---|---|---|
| S0-20 | 변환 시험 벡터 | 예 | 단위 시험 | `TestMigrateVectors`: `test-vectors/migrate/*` 트리 비교 + 문제 수 (001: 0, 002: 2). 키트: `migrate-config` 0 |
| S0-21 | 커넥터 스키마 시험 벡터 | 예 | 단위 시험 | `connschema.TestVectors`: `test-vectors/connector-schema/*.json` 4개, 오류 경로 집합 일치, 프로파일 밖(`$ref`·`if`·비불리언 `additionalProperties`) 거부 |
| S0-22 | `iiot/v1`·옛 필드·알 수 없는 필드 | 예 | 단위 + 키트 확인 | `TestStructure`: Java 와 같은 문구·순서 (`field nodeId is not allowed in iiot/v2; use addr` 등). 키트: `push-config` v1 → 1, migrator 안내 |
| S3-33 | 스키마 위반 설정 직접 게시 | 예 | 단위 + 키트 확인 | 20, CONFIG_INVALID, 설정·드라이버 유지, 장치·경로별 사유 (`TestConfigViolatesPackSchema`) |
| S3-34 | SPI 1 팩, 스키마 없는 팩 | 예 | 단위 + 키트 확인 | `bundlectl` 게시 거부(1), 미러에 직접 올린 것은 C15 20·풀지 않음 (`TestDriverPackKindAndSchema`, `TestDriverManifestRejected/spi`) |
| S3-36 | 프로토콜 이름 검색 | 예 | 확인 | `grep '"opcua"\|"modbus"\|"lora"'` 시험 밖 Go 코드: 변환 규칙 `migrate.go` 1곳(계약 `LINKABLE` 그대로)뿐 |
| S3-38 | 번들 키 서명 링크·종류 어긋난 팩·1인 검수 | 예 | 단위 + 키트 확인 (번들 키: C15 거부 / 1인 검수: bundlectl 이 `--no-validate` 로도 게시 거부·미러에 없음. C15 의 1인 검수 거부는 단위 시험) | 20, 풀지 않음 (`TestCmdLinkRejected`: 번들 키·무서명·reviewers 1·minCmdVer·kind·드라이버 팩을 링크 저장소에·드라이버 미디어 타입·스키마 없음) |
| S3-39 | 링크 갱신 헬스 게이트 실패 | 예 | 단위 + 키트 확인 | 21, 그 링크만 직전 다이제스트, collector 무중단, `failedCmdLinks`, 같은 다이제스트 재시도 안 함 (`TestCmdLinkHealthGateOnlyThatLink`) |
| (기타) | 계약 2.0 아닌 번들 | 예 | 단위 시험 | `contractVer "1.1"` → 20 "accepts only contract 2.0 bundles" (`TestBundleContractVersion`) |
| S3-35·37·40, S6-07 | 명령 왕복·ACL 거부·HB_EDGE·엣지 쌍 | P3·통합 몫 | 미확인 | C15 는 링크 디렉터리·ACL 파일만 만든다. 실제 동작은 P3 런타임과 `integration/` 에서 |

### 점검 2026-12-31 (`docs/specs-v2.3/AUDIT-2026-12-31.md`, 에이전트 2.1.0)

| # | 항목 | 구현 | 확인 | 근거 |
|---|---|---|---|---|
| A-01 | 설치물의 로컬 명령 스위치 기본값 `disabled`, 있는 파일은 그대로 | 예 | 키트 확인 (postinst 스크립트 실행) | `postinst` 를 빈 컨테이너에서 두 번 실행: 처음 `disabled`, `enabled` 로 바꾼 뒤 다시 실행해도 `enabled`. 골든 이미지 레시피는 같은 줄인지 글자로 확인 (레시피 실행은 범위 밖). deb 를 실제 호스트에 설치해 보지는 않았다 |
| A-02 / S3-41 | 로컬 버스 계정: 번들에 없음, 엣지마다 무작위, 보관 0600·렌더링 0644 | 예 (C15 쪽) | 단위 + 키트 확인 (흉내 localbus) | 키트: 릴리스에 `credentials` 없음, 보관소 0700·파일 0600, 렌더링 0644·보관소와 같은 값·`c01` 없음, 5개 값이 서로 다른 hex 48자, `uplink` 가 `c03` 을 읽음, 드라이버 컨테이너(uid 1001)에 자기 파일만, 흉내 localbus 에서 자기 계정 27·`c01` 5·남의 `c01-{name}` 5. 단위: 두 엣지의 `c03` 이 다르다, 번들이 바뀌어도 같은 값 (`TestLocalbusCredentialsPerEdge`, `render.TestLocalbus`). **실제 Mosquitto 의 인증 실패는 P3 `localbus-render` 가 3.1.0 으로 바뀐 뒤 런타임·통합에서 봐야 한다** |
| B-01 | deb·이미지 버전 기본값 = 코드의 버전 상수 | 예 | 키트 확인 + 빌드 | `iiot-agent version` = `version.go` 의 값 = 2.1.0. `build-deb.sh` 를 인자 없이 돌려 `iiot-agent_2.1.0_amd64.deb` 가 나오는지는 아래 "마지막 실행 결과" |
| B-02 | 로컬 버스 재적재 실패 → 실패 기록·롤백 | 예 | 단위 시험 | `TestLocalbusReloadFailureRollsBack`: 인증 실패 5 + 재시작 오류 → 21, `ROLLED_BACK`, `lastApply.result=rolled_back`(사유 `localbus reload`), `failed` 기록, 새 조합으로 `up` 하지 않음, 다음 `sync` 는 "not retried". 키트에서는 재시작 실패를 만들 수 없어 돌리지 않았다 |
| B-04 | `unenroll --purge` 삭제 범위, 명령 스위치 `disabled` | 예 | 단위 + 키트 확인 | 키트: `/opt/iiot/cmdlinks`·`drivers`·`/var/lib/iiot/cmd`·`agent/localbus`·`releases`·`edge-config` 없음, 스위치 `enabled` → `disabled`, 컨테이너·프로젝트 볼륨 0, 신뢰 앵커·감사 기록 유지, `UNENROLLED`. 단위: `TestUnenrollPurgeRemovesEverything`, `TestUnenrollWithoutPurgeKeepsSwitch` |
| B-05 | `journal.commitMs` → `.env` `IIOT_JOURNAL_COMMIT_MS` | 예 (C15 쪽) | 단위 + 키트 확인 | 기본 1000, `commitMs: 250` → 250, 키 순서 = 계약 `ENV_KEYS`. 번들 `uplink` 가 이 값을 쓰는지는 P3 |
| (낮음) | `cmd-switch` 원격 세션 판별 | 예 | 위 S2-22 | 한계는 8장 |
| (낮음) | `bundlectl --no-validate` 와 1인 검수 링크 | 예 | 키트 확인 | 위 S3-38, 3장 표 |

마지막 실행 결과 (에이전트 2.1.0, 계약 2.0): `PASS 202, FAIL 0` (2026-12-31, 안쪽 Docker 27, 시험 키트의 hello·hello2 번들과 busybox 흉내 localbus·cmd 기준). `go build ./... && go vet ./... && go test ./...` (호스트 Go 1.22) 와
`--target test` 빌드(gofmt, vet, 단위 시험, `vet -tags prod`) 통과. deb 는 `packaging/build-deb.sh` 를 인자 없이 돌려 `iiot-agent_2.1.0_amd64.deb` 가 만들어지는 것까지 확인 (설치는 해 보지 않음).

## 8. 하지 않은 것

- **TPM / PKCS#11 키 공급자**: 운영 모드(`--dev` 없음)는 `/dev/tpmrm0` 가 없으면 12 로 중단하고, 있어도 "TPM 공급자 미포함"으로 중단한다. `internal/keys` 의 `Provider` 인터페이스에 끼울 자리만 있다. 따라서 운영 빌드로는 등록할 수 없다 (1차 범위는 `--dev`).
- 골든 이미지 실제 빌드, systemd 유닛과 deb 를 실제 호스트에 설치해 돌려 보는 것 (deb 는 만들어지는 것만 확인).
- Harbor 토큰 인증, cosign keyless·투명성 로그.
- S2-12 의 "데이터 유실 없음": hello 번들에는 저널이 없어 볼 수 없다. 런타임 번들과의 통합에서 봐야 한다.
- 운영 기본 간격(120초 게이트, 5분 동기화)으로의 장시간 시험, 실제 전원 차단 시험(프로세스 강제 종료로 대신함).
- rpm 패키지.
- B14: `iiot-site edge` (P4), TPM 키 삭제(`unenroll` 은 개발 PEM 키만 지운다), TPM 키 증명,
  **`local cmd-switch` 원격 세션 판별의 한계**: 환경변수·부모 프로세스 사슬·logind 세션 셋을 보지만(3장), logind 도 audit 도 없는 호스트에서 부모 사슬을 끊으면
  (`setsid`/`nohup`, 세션 밖에서 띄운 tmux 서버) 잡지 못한다. cron·systemd 유닛·`at` 처럼 세션 밖에서 실행시키는 것, root 가 `/etc/iiot/local/cmd-switch` 를 직접 고치는 것도
  막지 못한다. 직렬 콘솔·IPMI SOL·원격 KVM 은 콘솔로 본다. 이 검사는 실수 방지이고 보안 경계는 명령 서명 검증(C04)과 스위치 파일 권한(root)이다.
  실제 SSH 로그인 세션에서 돌려 보지 않았다 (단위 시험과 키트의 흉내로만 확인).
  `preflight` 의 인바운드 포트 검사는 nftables `input policy drop` 또는 `/proc/net/tcp` LISTEN 기준의 최선 노력이다.
- B05: 설비망 egress 를 장치 주소 ∩ `driver.yaml` egress 로 묶는 DOCKER-USER 규칙(운영 SHOULD), `_sys/connector_ver` 확장(C05 몫).
  거부 목록에 오른 직전 다이제스트로 `driver rollback` 하는 것을 막지 않는다.
- B16: 명령 링크 헬스 게이트 실패 때 어느 링크가 깨졌는지는 `cmd` 헬스만으로 가를 수 없어 **이번에 바뀐 링크 전부**를 직전 다이제스트로 되돌린다
  (보통 한 개). 수집 드라이버와 같은 거부 목록(`driver-denylist.yaml`)을 명령 링크 다이제스트에도 적용한다(별도 목록 없음).
  SIGHUP 확인은 새로 생긴 **드라이버** 계정만 본다(장치만 바뀐 ACL 변경, 기본 계정 `c03`·`c04`·`c05` 변경은 SIGHUP 만 보내고 접속 확인은 생략). 로컬 버스 이미지가 `render/localbus` 를
  **디렉터리로** 마운트해야 원자적 교체(rename)가 컨테이너에 보인다(파일 단위 bind mount 면 SIGHUP 해도 옛 파일을 본다).
- ui: localbus 지표(접속 수·큐·폐기)는 상태 파일에 없어 비워 둔다. 헬스·CPU 이력은 ui 가 떠 있는 동안만 기억한다.
