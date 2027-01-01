# 백업·복구 안내서 (개발·시험 환경)

| 항목 | 내용 |
|---|---|
| 대상 | Docker Compose로 올린 개발·시험 환경 (`integration/up.sh`, 파트 단독 스택, DinD 엣지 쌍) |
| 다루는 것 | 상태가 어디에 있는지, 스냅숏을 뜨고 되살리는 방법, **다른 식별자로 복구하면 안 되는 것** |
| 다루지 않는 것 | 운영 환경의 백업 (Kubernetes 볼륨, 사내 PKI, TPM 키, Harbor 복제). 운영 설치(B07)가 정해진 뒤 따로 쓴다 |
| 확인 범위 | 스냅숏 명령(볼륨 tar, `pg_dump`)은 통합 스택에서 돌려 봤다. **복구 명령(§4)과 전체 스냅숏 → 삭제 → 복구 → `check.sh` 흐름은 돌려 보지 않았다.** 처음 쓸 때는 버려도 되는 환경에서 먼저 해 본다 |

명령은 저장소 루트에서 실행한다고 본다. 예시의 백업 디렉터리는 `$BK`다.

```bash
export BK=$HOME/iiot-backup/$(date +%Y%m%d-%H%M)      # 저장소 밖에 둔다 (비밀값이 들어간다)
mkdir -p "$BK" && chmod 700 "$BK"
```

---

## 1. 상태가 있는 곳

### 1.1 Compose 프로젝트별 볼륨

| 프로젝트 | 볼륨 (실제 이름) | 들어 있는 것 | 잃으면 |
|---|---|---|---|
| `iiot-kafka` | `iiot-kafka_kafka-data` (3노드는 `kafka-1-data`–`kafka-3-data`) | 토픽 데이터, 컨슈머 그룹 오프셋, ACL, KRaft 메타데이터(클러스터 ID) | `iiot.raw` 7일분 등 전부. 다시 온보딩해야 한다 |
| `iiot-kafka` | `iiot-kafka_kafka-audit` (`kafka-N-audit`) | 브로커 권한 감사 로그 | 관리자 계정 사용 감지 이력 |
| `iiot-kafka` | `iiot-kafka_console-db` | Kafka 콘솔 DB (사이트, 적용 이력, 경보, 감사 기록) | 사이트 온보딩 상태·감사 기록 |
| `iiot-site` | `iiot-site_pg-data` | 사이트 콘솔 DB = **간이 레지스트리** (엣지 등록, 토큰 해시, 인증서·발급 이력, `edge_ban`, 엣지 설정, 경보, 감사 기록) | 모든 엣지를 다시 등록해야 한다. C20이 이 DB를 직접 읽는다 |
| `iiot-site` | `iiot-site_emqx-data` | EMQX 데이터 (retained, 세션, **`banned` 목록**, ext 계정) | 접속 금지가 풀린다 (콘솔 DB의 `edge_ban`과 어긋남) |
| `iiot-site` | `iiot-site_registry-data` | **레지스트리 미러** (이미지, 공통 배포 번들, 엣지 설정 번들, 팩과 서명) | 번들 CI와 엣지 설정 게시를 다시 해야 한다 |
| `iiot-site` | `iiot-site_ext-spool` | 예외 어댑터 디스크 버퍼 (프로파일 `ext`) | 버퍼에 있던 ext 메시지 |
| `iiot-hub` | `iiot-hub_hub-db` | 허브 DB: 스키마 `c13`(자산·바인딩), `c11`(엣지·섀도), `c14`(시계열) | 바인딩 등록, 시계열. C13은 바인딩 0건이면 stub `bindings.yaml`로 다시 채운다 |
| `iiot-edge` (직접 실행 엣지) | `iiot-edge_uplink-journal`, `iiot-edge_localbus-data`, `iiot-edge_cmd-data`, `iiot-edge_health-status` | 저널, 로컬 버스 영속 세션, 명령 이력(24시간), 상태 파일 | 밀린 저널 |
| `iiot-sim`, `iiot-hub-stubs` | 없음 | 상태 없음 (설정 파일로 다시 뜬다) | — |

- C09(메모리)와 C12(Kafka compact 토픽 `iiot.device.state`)는 자기 볼륨이 없다. Kafka 데이터가 곧 그 상태다.
- 빌드 캐시 `iiot-gradle-cache`·`iiot-gradle-home`은 백업하지 않는다.

### 1.2 엣지 쌍 볼륨 (`integration/edges.sh`)

엣지 쌍은 Compose 프로젝트가 아니라 컨테이너 둘이다. `{slug}`는 엣지 ID 소문자 (예 `weld-edge-013`).

| 볼륨 | 엣지 안 경로 | 들어 있는 것 | 식별자에 묶임 |
|---|---|---|---|
| `iiot-edge-host-{slug}-etc` | `/etc/iiot` | `agent.yaml`(엣지 ID, 레지스트리, RA), **엣지 인증서·개인키**, 신뢰 키, `local/cmd-switch` | **엣지 ID, CA** |
| `iiot-edge-host-{slug}-opt` | `/opt/iiot` | 번들 릴리스, `current`, 렌더링 결과, 풀린 팩 | 엣지 설정 |
| `iiot-edge-host-{slug}-var` | `/var/lib/iiot` | `agent/state.json`, **로컬 버스 계정 보관소** `agent/localbus/`, 업링크 저널 `buffer/`, 명령 이력 `cmd/` | **엣지 ID** (저널의 jid, 엣지별 비밀번호) |
| `iiot-edge-host-{slug}-docker` | `/var/lib/docker` | 안쪽 Docker의 이미지·컨테이너·볼륨 | 다시 받으면 된다 (크다) |
| `iiot-equip-host-{slug}-docker` | 설비 호스트 `/var/lib/docker` | 시뮬레이터 이미지 | 다시 받으면 된다 |

### 1.3 볼륨 밖의 파일

| 경로 | 내용 | git | 다시 만들 수 있나 |
|---|---|---|---|
| `shared/dev-pki/out/` | **개발 CA(`ca.key`)**, 모든 파트의 인증서, 서명 키 3종(`cmd-sign`, `cosign`, `driver-sign`), `trust/` | 제외 | 만들 수는 있으나 **CA와 서명 키가 바뀐다** (§5) |
| `integration/.run/` | `site.yaml`(통합용 사이트 설정, 콘솔이 바꾼 한도 값 포함), `bridge-conn.json`(접속 패키지), `edges/{slug}.env`(쌍 번호·주소)·엣지 설정 사본, 콘솔 세션 쿠키(`site.jar`, `k.jar`) | 제외 | `up.sh`·`edges.sh`가 다시 만든다. `edges/{slug}.env`의 쌍 번호가 바뀌면 설비망 주소가 달라진다 |
| `l35-dmz/spec04-site-stack/install/.render/` | 렌더링된 `emqx.conf`, `acl.conf`, `api_keys`, `.env`, `conn/bridge-conn.json` | 제외 | `iiot-site render`로 다시 만든다 |
| `l4-it/spec05-kafka-area/catalog/sites.yaml` | 온보딩한 사이트 목록 (Kafka 콘솔이 쓴다) | 제외 | 사이트를 다시 온보딩하면 생긴다. **`down -v` 뒤에도 남는다** |
| `l4-it/spec05-kafka-area/install/compose/.env` | 렌더링된 compose 환경 | 제외 | `iiot-kafka render` |
| 운영 설치의 `secretsFile` (`site.yaml`이 가리키는 0600 파일) | 사이트 스택 비밀값, 콘솔 사용자 해시 | 저장소 밖 | **못 만든다.** 따로 보관한다 |
| 직접 고친 설정 (`site.yaml`, `kafka-area.yaml`, `edge-config.yaml` 사본) | — | 일부 | 커밋하거나 백업한다 |

### 1.4 한 묶음으로 다뤄야 하는 것

상태는 서로 맞물려 있다. 한쪽만 되돌리면 어긋난다.

| 묶음 | 구성 | 어긋나면 |
|---|---|---|
| **PKI 묶음** | `shared/dev-pki/out` + 그 CA로 발급·서명된 모든 것 (엣지 인증서, 콘솔 DB의 인증서 기록, 미러의 서명, Kafka ACL의 주체 이름) | 인증서 검증 실패, 서명 검증 실패(종료 20), `raCaSha256` 불일치(종료 30) |
| **사이트 묶음** | `iiot-site_pg-data` + `iiot-site_emqx-data` + `iiot-site_registry-data` + `.run/site.yaml`(또는 `site.yaml`) | 폐기·접속 금지 상태가 서로 다름, 콘솔이 게시했다고 아는 설정이 미러에 없음, 설정 어긋남 경보 |
| **Kafka 묶음** | `kafka-data` + `console-db` + `catalog/sites.yaml` | 콘솔은 사이트가 있다고 아는데 토픽·ACL이 없음 (또는 반대) → 카탈로그 차이 |
| **허브 묶음** | `hub-db` + Kafka의 `c09-*`·`c14-*` 컨슈머 오프셋 | 오프셋보다 DB가 옛것이면 그 사이 시계열이 빈다 (오프셋을 되감아 다시 적재) |
| **엣지 묶음** | 한 엣지의 `-etc` + `-opt` + `-var` + 사이트 묶음의 그 엣지 등록·인증서 | 엣지는 인증서가 있는데 콘솔은 모름(또는 폐기로 앎) → 접속 거부, 갱신 403 |

---

## 2. 무엇을 언제 백업하나

| 상황 | 뜰 것 | 방법 |
|---|---|---|
| 계약·번들을 올리는 전환 전 ([전환 절차서](migration-1x-to-2.0.md)) | 사이트 묶음, Kafka 콘솔 DB + `sites.yaml`, 코드 커밋 | §3.2 (DB 덤프) + §3.1 (미러 볼륨) |
| 파괴적인 시험 전 (`down -v`, 폐기·재발급 시연, 저널 가득 채우기) | 그 시험이 건드리는 묶음 | §3.1 |
| 개발 PC를 옮기거나 다시 설치 | PKI 묶음 전체 = `shared/dev-pki/out` + 모든 볼륨 + `.run/` + `sites.yaml` | §3.1 전체 |
| 개발 PKI를 다시 만들기 전 | `shared/dev-pki/out` | §3.3 |
| 매일 | 하지 않는다. 개발 환경은 `up.sh`로 다시 만드는 것이 기본이다 | — |

- 다시 만드는 편이 빠른 것은 백업하지 않는다: 이미지, 안쪽 Docker 볼륨(`-docker`), 빌드 캐시, `.render/`.
- **운영에서 쓰는 비밀값을 개발 백업에 섞지 않는다** (MUST).

---

## 3. 스냅숏 뜨기

### 3.1 볼륨 통째로 (스택을 내린 상태에서)

DB와 Kafka 볼륨은 쓰는 중에 복사하면 깨질 수 있다. **스택을 내리고**(볼륨은 남긴다) 뜬다 (MUST).

```bash
integration/edges.sh stop WELD-EDGE-013        # 엣지 쌍이 있으면 (볼륨 유지)
integration/down.sh                            # -v 를 주지 않는다

snap() {   # snap <볼륨 이름>
  docker run --rm -v "$1":/v:ro -v "$BK":/b alpine tar czf "/b/$1.tgz" -C /v .
}

# 사이트 묶음
for v in iiot-site_pg-data iiot-site_emqx-data iiot-site_registry-data; do snap "$v"; done
# Kafka 묶음
for v in iiot-kafka_kafka-data iiot-kafka_kafka-audit iiot-kafka_console-db; do snap "$v"; done
# 허브
snap iiot-hub_hub-db
# 엣지 쌍 (쌍마다. -docker 볼륨은 뜨지 않는다)
for s in etc opt var; do snap "iiot-edge-host-weld-edge-013-$s"; done

docker volume ls --format '{{.Name}}' | grep -E '^iiot-' > "$BK/volumes.txt"     # 무엇이 있었는지
git rev-parse HEAD > "$BK/commit.txt"                                             # 어느 코드였는지
```

### 3.2 DB만 논리 덤프 (스택이 떠 있는 채로)

전환 전처럼 DB 내용만 필요하면 스택을 내리지 않고 뜬다.

```bash
docker exec iiot-site-postgres-1            pg_dump -U site          site_console  > "$BK/site_console.sql"
docker exec iiot-kafka-kafka-console-db-1   pg_dump -U kafka_console kafka_console > "$BK/kafka_console.sql"
docker exec iiot-hub-hub-db-1               pg_dump -U iiot          iiot_hub      > "$BK/iiot_hub.sql"
```

- 컨테이너 이름은 `docker ps --format '{{.Names}}'`로 확인한다 (프로젝트 이름을 바꿨으면 다르다).
- 덤프에는 토큰 해시, 인증서, 감사 기록이 들어 있다. `$BK`는 권한 700으로 둔다.
- EMQX의 `banned`·retained와 레지스트리 미러는 덤프 방법이 따로 없다. 필요하면 §3.1로 뜬다.

### 3.3 파일

```bash
tar czf "$BK/dev-pki-out.tgz"   -C shared/dev-pki out                 # CA 키·서명 키가 들어 있다. 권한 주의
tar czf "$BK/integration-run.tgz" -C integration .run
cp l4-it/spec05-kafka-area/catalog/sites.yaml "$BK/" 2>/dev/null || true
cp l35-dmz/spec04-site-stack/install/site.yaml l4-it/spec05-kafka-area/install/kafka-area.yaml "$BK/"
chmod -R go-rwx "$BK"
```

### 3.4 엣지 설정만 (가장 가벼운 백업)

엣지 설정은 콘솔에서 파일로 받을 수 있다. 전환 전에는 이것만으로도 많은 것을 되살린다.

```bash
cd l35-dmz/spec04-site-stack/install
export IIOT_SITE_USER=operator IIOT_SITE_PASSWORD=operator
./iiot-site edge list --json > "$BK/edges.json"
for e in WELD-EDGE-012 WELD-EDGE-013; do ./iiot-site edge config get "$e" -o "$BK/$e.edge-config.yaml"; done
cd -
```

---

## 4. 복구

### 4.1 볼륨 통째로

같은 PC, 같은 코드 커밋(`commit.txt`), 같은 개발 PKI에서만 한다 (§5).

```bash
integration/down.sh                             # 떠 있으면 내린다 (-v 없이)

restore() {   # restore <볼륨 이름>  — 기존 내용을 지우고 스냅숏으로 채운다
  docker volume create "$1" >/dev/null
  docker run --rm -v "$1":/v -v "$BK":/b:ro alpine sh -c "rm -rf /v/* /v/..?* /v/.[!.]* 2>/dev/null; tar xzf /b/$1.tgz -C /v"
}

# 묶음 단위로 되살린다 (§1.4). 사이트 묶음의 예:
for v in iiot-site_pg-data iiot-site_emqx-data iiot-site_registry-data; do restore "$v"; done

git checkout "$(cat "$BK/commit.txt")"          # 스냅숏을 뜬 코드로 (DB 스키마·계약 버전을 맞춘다)
integration/up.sh --no-build                    # 다시 올린다. 망 연결(브리지 ↔ Kafka 등)은 up.sh 가 다시 붙인다
integration/check.sh --cmd                      # 통과 9, 실패 0
```

- 볼륨 이름이 Compose가 만든 이름(`{프로젝트}_{볼륨}`)과 같아야 Compose가 그 볼륨을 쓴다.
- Kafka 볼륨을 되살렸으면 `catalog/sites.yaml`도 같은 시점 것으로 놓는다. 그 뒤 `iiot-kafka check`로 카탈로그 차이 0을 확인한다.
- 사이트 묶음을 되살렸는데 그 사이에 등록한 엣지가 있으면, 그 엣지는 콘솔이 모르는 인증서를 갖고 있다 → §4.4.

### 4.2 DB 덤프에서

```bash
# 사이트 콘솔 DB (콘솔 API와 C20을 멈춘 뒤)
docker compose -p iiot-site stop console-api est-proxy
docker exec -i iiot-site-postgres-1 psql -U site -d postgres -c 'DROP DATABASE site_console' -c 'CREATE DATABASE site_console OWNER site'
docker exec -i iiot-site-postgres-1 psql -U site -d site_console < "$BK/site_console.sql"
docker compose -p iiot-site start console-api est-proxy
```

- Kafka 콘솔 DB·허브 DB도 같은 방법이다 (서비스·DB·사용자 이름은 §3.2).
- DB를 되돌리면 **그 뒤에 한 폐기·접속 금지가 DB에서 사라진다.** EMQX의 `banned`는 남아 있으므로 엣지는 여전히 막혀 있지만 콘솔 화면은 금지가 없다고 보여 준다. 되돌린 뒤 D7 이력과 EMQX Banned Clients를 대조하고, 필요한 엣지는 다시 `폐기`한다 (MUST).
- 반대로 DB는 그대로 두고 `emqx-data`만 옛것으로 되돌리면 콘솔은 금지라고 아는데 브로커는 받아 준다. 두 볼륨은 같이 되돌린다.

### 4.3 개발 PKI

```bash
integration/down.sh -v                            # PKI를 바꾸면 그 CA로 만든 상태를 모두 버려야 한다
rm -rf shared/dev-pki/out && tar xzf "$BK/dev-pki-out.tgz" -C shared/dev-pki
```

- PKI를 **백업에서 되살리는 것**은 그 PKI로 만든 볼륨 스냅숏과 함께일 때만 뜻이 있다.
- PKI를 **새로 만들었다면**(`pki-init`) 옛 볼륨 스냅숏은 쓸 수 없다. 모두 `-v`로 지우고 처음부터 올린다.

### 4.4 엣지 쌍

| 경우 | 방법 |
|---|---|
| 컨테이너만 지워졌다 (볼륨은 있음) | `integration/edges.sh up EDGE` — 볼륨의 등록 정보를 보고 다시 등록하지 않는다 |
| 볼륨을 스냅숏으로 되살린다 (같은 엣지 ID, 같은 사이트 묶음 시점) | `integration/edges.sh down EDGE` → `restore iiot-edge-host-{slug}-etc` 등 3개 → `integration/edges.sh up EDGE` |
| 볼륨이 없다, 또는 사이트 묶음이 엣지 스냅숏과 다른 시점이다 | 되살리지 않는다. `integration/edges.sh down EDGE -v` → `up EDGE` (새로 등록) |
| 엣지는 살아 있는데 콘솔 DB를 되돌려 등록이 사라졌다 | 콘솔에서 같은 ID를 다시 등록 → `재발급`(새 등록 코드) → 엣지에서 `iiot-agent reenroll --site 주소` (저널·릴리스 유지) |
| 엣지를 `unenroll --purge`했다 | 되살릴 것이 없다 (`--purge`는 `iiot-edge` 볼륨·저널·계정 보관소까지 지운다). 콘솔에서 `재발급`으로 새 등록 코드를 받아 `enroll --site 주소`로 등록한다 |
| 엣지 PC의 설정만 잃었다 | 콘솔 D4에 설정이 있으면 `게시`만 다시, 없으면 §3.4의 파일로 `iiot-site edge config put` → `publish` |

---

## 5. 다른 식별자로 복구하면 안 되는 것 (MUST)

아래는 **그 식별자를 가진 원래 자리로만** 되돌린다. 복사해서 다른 엣지·사이트·환경을 만드는 데 쓰지 않는다.

| 대상 | 묶인 식별자 | 다른 곳에 되살리면 |
|---|---|---|
| 엣지 `-etc` (인증서·개인키, `agent.yaml`) | 엣지 ID(인증서 CN), 사이트(OU·SAN), CA | 같은 엣지 ID의 클라이언트가 둘이 되어 브로커에서 서로 밀어낸다. 다른 엣지 ID로 쓰면 CN 불일치로 설정이 거부된다 (`edgeNodeId` ≠ CN). **개인키를 복제하는 것 자체가 금지다** — 엣지를 늘릴 때는 새로 등록한다 |
| 엣지 `-var`의 로컬 버스 계정 보관소 (`agent/localbus/`) | 엣지 (엣지마다 무작위) | 두 엣지가 같은 로컬 버스 비밀번호를 갖게 된다. 엣지별 계정으로 바꾼 뜻이 없어진다 (점검 A-02, S3-41). 다른 엣지에는 복사하지 않는다. 없으면 에이전트가 새로 만든다 |
| 엣지 `-var`의 저널 (`buffer/`) | 엣지 ID, jid 순번 | 다른 엣지에 넣으면 남의 데이터를 자기 이름으로 올린다. 같은 엣지라도 **옛 저널을 돌고 있는 엣지에 덮어쓰면** jid가 되감겨 이미 올라간 번호를 다시 쓴다 → `jid-check`의 유실 판정이 틀어지고 중복이 올라간다. 저널은 그 엣지가 멈춘 상태에서, 그 뒤 새 데이터가 없을 때만 되돌린다 |
| 엣지 `-var`의 `agent/state.json` + `-opt` | 그 엣지의 적용 조합(다이제스트) | 둘 중 하나만 되돌리면 `current` 링크와 상태가 어긋난다. 같이 되돌리거나 둘 다 버리고 `sync`로 다시 받는다 |
| 사이트 콘솔 DB (`pg-data`) | 사이트 코드, CA, 그 사이트의 엣지 인증서 일련번호 | 다른 사이트 스택에 넣으면 `groupId` 불일치로 설정 검증이 실패하고, 그 사이트의 엣지가 모두 "모르는 인증서"가 된다. 옛 시점으로 되돌리면 폐기가 취소된 것처럼 보인다 (§4.2) |
| EMQX 데이터 (`emqx-data`) | 사이트, 콘솔 DB의 `edge_ban` | 콘솔 DB와 다른 시점이면 접속 금지가 어긋난다 |
| 레지스트리 미러 (`registry-data`) | 번들 서명 키·드라이버 서명 키 | 다른 PKI 환경에 넣으면 모든 번들·팩이 서명 검증에 실패한다 (종료 20). 엣지 설정 번들은 엣지 ID별 저장소라 다른 사이트 미러에 두면 안 된다 |
| 개발 PKI (`shared/dev-pki/out`) | 그 CA로 발급·서명한 환경 전체 | 다른 환경의 볼륨과 섞으면 mTLS·서명·`raCaSha256`이 모두 깨진다. **개발 CA를 운영·시험 공용 환경에 가져가지 않는다** |
| Kafka 데이터 (`kafka-data`) | KRaft 클러스터 ID, 브로커 수, 주체 이름(인증서 CN) | 노드 수가 다른 구성(단일 ↔ 3노드)이나 다른 PKI에 넣으면 기동하지 않거나 ACL이 맞지 않는다 |
| Kafka 콘솔 DB + `sites.yaml` | 그 클러스터의 토픽·ACL | 다른 클러스터에 넣으면 없는 사이트를 있다고 표시한다 → 카탈로그 차이. 사이트는 `iiot-kafka onboard`로 다시 만든다 |
| 허브 DB (`hub-db`)의 `c11` | 사이트 콘솔과 같은 엣지 등록 (이중 원본 위험, X25) | 콘솔 DB와 다른 시점의 `c11`을 원본처럼 쓰지 않는다 |
| 접속 패키지 (`bridge-conn.json`) | 사이트, Kafka 클러스터의 CA, 계약 주 버전 | 다른 사이트·다른 계약 버전의 스택에 넣으면 콘솔 마법사가 거부한다 |
| 예전 등록 꾸러미 파일 (`*.pack.json`, 꾸러미 방식은 2027-01-02에 없앰) | 엣지 ID, 1회용 토큰(24시간) | 백업 대상이 아니다. 남아 있으면 지운다 |
| 운영 `secretsFile` | 그 사이트 스택 | 개발 환경에 복사하지 않는다. 개발 값을 운영에 쓰면 설치가 거부된다 (아키텍처 §11.7) |

정리하면

- **엣지를 복제하지 않는다.** 엣지를 늘리는 방법은 새 엣지 ID 등록뿐이다 (`edges.sh up 새ID`, 운영은 콘솔 등록 + 등록 코드).
- **한 묶음(§1.4)은 같은 시점으로** 되돌린다.
- **CA가 다르면 아무것도 옮기지 않는다.** 옮길 수 있는 것은 엣지 설정 파일(§3.4)과 `site.yaml`·`kafka-area.yaml` 같은 원본 설정뿐이다.

---

## 6. 처음부터 다시 만들기 (백업 없이)

개발 환경은 이것이 가장 확실하다.

```bash
integration/edges.sh ls                                   # 쌍마다
integration/edges.sh down WELD-EDGE-013 -v
integration/down.sh -v                                    # 볼륨까지
rm -f l4-it/spec05-kafka-area/catalog/sites.yaml          # down -v 뒤에도 남는다. 깨끗이 시작하려면 지운다
rm -rf integration/.run
# (선택) 개발 PKI까지 새로: rm -rf shared/dev-pki/out
integration/up.sh
integration/check.sh --cmd
```

| 다시 생기는 것 | 다시 해야 하는 것 |
|---|---|
| 개발 PKI(없으면), Kafka 토픽·ACL, 사이트 `HHI-D01-P03` 온보딩, 사이트 스택, 엣지 `WELD-EDGE-012` 등록, 허브 초기 바인딩 | 엣지 쌍(`edges.sh up`), 손으로 등록한 엣지·바인딩·ext 소스, 콘솔에서 바꾼 한도 값, 번들·팩 게시(`edges.sh up`이 링에 없으면 번들 CI를 돌린다) |

## 7. 점검표

| ☐ | 항목 |
|---|---|
| ☐ | 백업 디렉터리가 저장소 밖에 있고 권한이 700이다 |
| ☐ | 볼륨 스냅숏은 스택을 내린 상태에서 떴다 |
| ☐ | 한 묶음(§1.4)을 같은 시점으로 떴다 |
| ☐ | 코드 커밋(`commit.txt`)과 볼륨 목록을 같이 남겼다 |
| ☐ | 복구는 같은 PKI, 같은 식별자, 같은 커밋으로 했다 |
| ☐ | DB를 되돌린 뒤 폐기·접속 금지 상태를 EMQX와 대조했다 |
| ☐ | 복구 뒤 `check.sh --cmd`(통합) 또는 파트 연기 시험을 돌렸다 |
| ☐ | 쓰고 난 백업(특히 `dev-pki-out.tgz`, DB 덤프)을 지웠다 |
