#!/usr/bin/env bash
# integration/edges.sh
#
# 엣지 PC(DinD)와 전용 설비 호스트(DinD, 안쪽에 장비 시뮬레이터)를 한 쌍으로 묶어
# 여러 벌을 따로 띄우고 내린다. 개발·시험 전용이다 (바깥 컨테이너가 privileged).
#
# 선행 조건
#   1) docker compose -f shared/dev-pki/compose.yaml run --rm pki-init
#   2) integration/up.sh            (Kafka 영역 + DMZ 사이트 스택)
#
# 놓는 곳: 저장소의 integration/ 디렉터리. 사용법: integration/edges.sh help
#
# 근거: integration/up-agent.sh 의 절차를 엣지 ID별로 일반화했다.
#       사양은 구현 사양서 B15, 아키텍처 §12.7.
# v2.2 반영: 콘솔이 등록 꾸러미(POST /api/edges/{edge}/pack, B14 (2))를 내면 enroll --pack - 로 등록하고,
#            없는 콘솔이면 1회용 토큰 방식으로 돌아간다. 드라이버 팩(B05)도 링에 없으면 번들 CI로 게시한다.

set -euo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$HERE/.." && pwd)"
RUN="$HERE/.run"
EDGES_DIR="$RUN/edges"
JAR="$RUN/site.jar"

# ── 환경값 (필요하면 환경변수로 덮어쓴다) ────────────────────────────────
SITE_PROJECT="${IIOT_SITE_PROJECT:-iiot-site}"
API="${IIOT_SITE_API:-http://localhost:3001/api}"
ADMIN_USER="${IIOT_SITE_USER:-admin}"            # 개발용 설정 파일 사용자
ADMIN_PASS="${IIOT_SITE_PASS:-admin}"

BROKER_DNS="${IIOT_BROKER_DNS:-mqtt.p03.local}"
EST_DNS="${IIOT_EST_DNS:-est.p03.local}"
REGISTRY_DNS="${IIOT_REGISTRY_DNS:-harbor.p03.local}"
REGISTRY_IN="${IIOT_REGISTRY_IN:-$REGISTRY_DNS:5000}"   # 엣지에서 보는 레지스트리
REGISTRY_OUT="${IIOT_REGISTRY_OUT:-localhost:5000}"     # 개발 PC에서 보는 레지스트리
RA_URL="${IIOT_RA:-https://$EST_DNS:8443}"

DMZ_NET="${IIOT_DMZ_NET:-iiot-edge-dmz}"
DMZ_SUBNET="${IIOT_DMZ_SUBNET:-10.210.6.0/24}"
OT_PREFIX="${IIOT_OT_PREFIX:-10.211}"                   # 쌍마다 10.211.{n}.0/24

EDGE_IMAGE="${IIOT_EDGE_IMAGE:-iiot/edge-host:dev}"
SIM_IMAGE="${IIOT_SIM_IMAGE:-iiot/equipment-simulator:dev}"
DIND_IMAGE="${IIOT_DIND_IMAGE:-docker:27-dind}"

EQUIP_MEM="${IIOT_EQUIP_MEM:-768m}"
SIM_MEM="${IIOT_SIM_MEM:-512m}"
SIM_UI_BASE="${IIOT_SIM_UI_BASE:-8190}"                 # 화면 포트 = 8190 + n
HEALTH_GATE="${IIOT_HEALTH_GATE:-240}"                  # 초 (enroll --health-gate 는 정수)
DOCKER_LOCK="${IIOT_DOCKER_LOCK:-/tmp/iiot-docker.lock}"

SIM_DIR="$ROOT/l1-equipment/spec01-equipment-simulator"
RUNTIME_DIR="$ROOT/l2-edge/containers/spec03-edge-runtime"
TRUST_DIR="$ROOT/shared/dev-pki/out/trust"

# ── 공통 ────────────────────────────────────────────────────────────────
log() { printf '[edges] %s\n' "$*" >&2; }
die() { printf '[edges] 오류: %s\n' "$*" >&2; exit 1; }
need() { command -v "$1" >/dev/null 2>&1 || die "$1 명령이 필요합니다"; }

usage() {
  cat <<'EOF'
사용법: integration/edges.sh <명령> [인자]

  up EDGE [옵션]              엣지 PC + 설비 호스트 한 쌍을 띄우고 등록한다
  up-many 부서코드 시작 끝 [옵션]
                              예) up-many WELD 13 15  → WELD-EDGE-013..015
  ls                          쌍 목록과 상태
  sh EDGE                     엣지 PC 안으로 들어간다
  ui EDGE                     대시보드 (iiot-agent ui, 없으면 2초 갱신 상태 화면)
  status EDGE                 iiot-agent status
  sync EDGE                   지금 동기화 (iiot-agent sync)
  renew EDGE                  지금 인증서 갱신 (iiot-agent renew)
  ps EDGE                     엣지 PC 안쪽 컨테이너 목록
  exec EDGE -- 명령...        엣지 PC 안에서 명령 실행
  cmd-switch EDGE on|off      로컬 명령 스위치
  stop EDGE / start EDGE      쌍을 정지 / 시작 (볼륨 유지, 전원 차단 시험)
  down EDGE [-v]              쌍 삭제. -v 는 볼륨·설비망·콘솔 등록까지 삭제
  stop-direct                 up.sh 가 직접 띄운 엣지 런타임(WELD-EDGE-012)을 내린다

up 옵션
  --ring RING          등록할 링 (기본 ring-25)
  --org 이름           콘솔에 적을 담당 조직 (기본 시험조직)
  --config FILE        엣지 설정 본 (기본 integration/edge-config.yaml)
  --sim-config PATH    시뮬레이터 설정, 설비 호스트 안 경로 (기본 /etc/sim/sim.yaml)
  --no-sim             설비 호스트 없이 엣지 PC만
  --cmd-enabled        로컬 명령 스위치를 켠 채로 시작 (기본 꺼짐)
  --mem SIZE           엣지 PC 메모리 한도 (기본 2g)
  --force-enroll       등록돼 있어 보여도 토큰을 새로 받아 enroll 한다

EDGE 형식: {부서코드}-EDGE-{3자리}   예) WELD-EDGE-013
EOF
}

slug() { printf '%s' "$1" | tr '[:upper:]' '[:lower:]'; }

check_edge_id() {
  [[ "$1" =~ ^[A-Z][A-Z0-9]{1,15}-EDGE-[0-9]{3}$ ]] \
    || die "엣지 ID 형식이 아닙니다: $1 (예: WELD-EDGE-013)"
}

set_names() {
  EDGE="$1"
  SLUG="$(slug "$EDGE")"
  EDGE_C="iiot-edge-host-$SLUG"
  EQUIP_C="iiot-equip-host-$SLUG"
  OT_NET="edge-ot-$SLUG"
  META="$EDGES_DIR/$SLUG.env"
}

meta_get() {
  [ -f "$META" ] || return 0
  sed -n "s/^$1=//p" "$META" | head -n1
}

alloc_idx() {
  local used n
  used="$(cat "$EDGES_DIR"/*.env 2>/dev/null | sed -n 's/^IDX=//p' | tr '\n' ' ' || true)"
  for n in $(seq 1 250); do
    case " $used " in
      *" $n "*) ;;
      *) printf '%s' "$n"; return 0 ;;
    esac
  done
  die "빈 쌍 번호가 없습니다 (1-250)"
}

set_addrs() {
  OT_SUBNET="$OT_PREFIX.$IDX.0/24"
  PLC_IP="$OT_PREFIX.$IDX.10"
  EDGE_OT_IP="$OT_PREFIX.$IDX.20"
  SIM_UI_PORT=$((SIM_UI_BASE + IDX))
}

c_exists() { docker container inspect "$1" >/dev/null 2>&1; }
c_running() { [ "$(docker container inspect -f '{{.State.Running}}' "$1" 2>/dev/null || true)" = "true" ]; }
c_state() { docker container inspect -f '{{.State.Status}}' "$1" 2>/dev/null || printf '%s' '-'; }

require_edge_host() {
  c_running "$EDGE_C" || die "$EDGE_C 가 떠 있지 않습니다. 먼저: edges.sh up $EDGE"
}

lock_run() {
  if command -v flock >/dev/null 2>&1; then
    flock "$DOCKER_LOCK" "$@"
  else
    "$@"
  fi
}

# ── 사이트 스택 연결 ────────────────────────────────────────────────────
site_cid() {
  docker ps -q \
    --filter "label=com.docker.compose.project=$SITE_PROJECT" \
    --filter "label=com.docker.compose.service=$1" | head -n1
}

ensure_dmz() {
  docker network inspect "$DMZ_NET" >/dev/null 2>&1 \
    || docker network create --subnet "$DMZ_SUBNET" "$DMZ_NET" >/dev/null
  local pair svc alias cid nets
  for pair in "site-broker:$BROKER_DNS" "est-proxy:$EST_DNS" "registry:$REGISTRY_DNS"; do
    svc="${pair%%:*}"
    alias="${pair#*:}"
    cid="$(site_cid "$svc")"
    [ -n "$cid" ] || die "사이트 스택의 $svc 컨테이너가 없습니다. 먼저 integration/up.sh 를 실행하세요"
    docker network connect --alias "$alias" "$DMZ_NET" "$cid" 2>/dev/null || true
    nets="$(docker container inspect -f '{{json .NetworkSettings.Networks}}' "$cid" 2>/dev/null || true)"
    [[ "$nets" == *"\"$DMZ_NET\""* ]] || die "$svc 를 $DMZ_NET 에 붙이지 못했습니다"
  done
}

ensure_images() {
  [ -d "$TRUST_DIR" ] || die "개발 PKI가 없습니다. 먼저: docker compose -f shared/dev-pki/compose.yaml run --rm pki-init"
  if [ "${IIOT_REBUILD:-0}" = 1 ] || ! docker image inspect "$EDGE_IMAGE" >/dev/null 2>&1; then
    log "$EDGE_IMAGE 빌드"
    lock_run docker build -f "$ROOT/l2-edge/host/spec02-deploy-agent/Dockerfile" \
      --target edge-host -t "$EDGE_IMAGE" "$ROOT"
  fi
  if [ "$WITH_SIM" = 1 ] && ! docker image inspect "$SIM_IMAGE" >/dev/null 2>&1; then
    log "$SIM_IMAGE 빌드"
    lock_run docker build -f "$SIM_DIR/Dockerfile" --target runtime -t "$SIM_IMAGE" "$ROOT"
  fi
}

tag_published() {   # 저장소 태그
  local tags
  tags="$(curl -fsS "http://$REGISTRY_OUT/v2/$1/tags/list" 2>/dev/null || true)"
  [[ "$tags" == *"\"$2\""* ]]
}

bundle_published() {
  tag_published iiot/edge-bundle "$1" || return 1
  # 번들 3.0.0(계약 2.0): 수집은 수집 드라이버 팩, PLC 쓰기는 명령 링크 팩이다 (B05, B16). 공식 팩이 같은 링에 있어야 한다.
  local d
  for d in opcua modbus lora; do
    tag_published "iiot/edge-driver/$d" "$1" || return 1
  done
  for d in opcua modbus; do
    tag_published "iiot/edge-cmdlink/$d" "$1" || return 1
  done
}

ensure_bundle() {
  if bundle_published "$RING"; then
    return 0
  fi
  log "공통 배포 번들을 $RING 로 게시 (build-bundle.sh)"
  # 번들 CI가 공용 잠금을 스스로 잡으므로 여기서는 잠금을 걸지 않는다.
  ( cd "$RUNTIME_DIR" && REGISTRY="$REGISTRY_OUT" RING="$RING" \
      bundle/ci/build-bundle.sh )   # 기본 단계 전부 (build push drivers cmdlinks assemble check publish)
}

wait_inner_docker() {
  local i
  for i in $(seq 1 60); do
    if docker exec "$1" docker info >/dev/null 2>&1; then
      return 0
    fi
    sleep 2
  done
  die "$1 안쪽 Docker가 120초 안에 뜨지 않았습니다 (시도 $i회)"
}

# ── 설비 호스트 (DinD + 안쪽 시뮬레이터) ────────────────────────────────
equip_up() {
  # 안쪽 Docker는 docker exec 로만 쓴다. dind 의 TLS 인증서 생성은 끈다 (DOCKER_TLS_CERTDIR 빈 값):
  # 생성 직후 검증이 시계 흔들림으로 "certificate is not yet valid" 로 실패해 컨테이너가 죽는 일이 있다.
  if ! c_exists "$EQUIP_C"; then
    log "설비 호스트 $EQUIP_C  PLC 주소 $PLC_IP  화면 http://localhost:$SIM_UI_PORT"
    docker run -d --name "$EQUIP_C" --hostname "plc-$SLUG" \
      --privileged --memory "$EQUIP_MEM" \
      -e DOCKER_TLS_CERTDIR= \
      --network "$OT_NET" --ip "$PLC_IP" --network-alias plc-sim \
      -v "$EQUIP_C-docker:/var/lib/docker" \
      -v "$SIM_DIR/config:/etc/sim:ro" \
      -v "$SIM_DIR/csv:/var/sim/csv:ro" \
      -p "$SIM_UI_PORT:8090" \
      "$DIND_IMAGE" >/dev/null
  elif ! c_running "$EQUIP_C"; then
    docker start "$EQUIP_C" >/dev/null
  fi
  wait_inner_docker "$EQUIP_C"
  if ! docker exec "$EQUIP_C" docker container inspect simulator >/dev/null 2>&1; then
    log "시뮬레이터 이미지를 설비 호스트 안쪽 Docker에 적재"
    docker save "$SIM_IMAGE" | docker exec -i "$EQUIP_C" docker load >/dev/null
    # 안쪽 시뮬레이터의 포트를 설비 호스트 주소에 그대로 연다 (Modbus 502번대, OPC UA 4840번대).
    docker exec "$EQUIP_C" docker run -d --name simulator --hostname plc-sim \
      --restart unless-stopped --user 0:0 --memory "$SIM_MEM" \
      -e "SIM_CONFIG=$SIM_CONFIG" \
      -e "SIM_OPCUA_HOSTS=plc-sim,$PLC_IP" \
      -v /etc/sim:/etc/sim:ro \
      -v /var/sim/csv:/var/sim/csv:ro \
      -p 8090:8090 -p 4840-4859:4840-4859 -p 502-521:502-521 \
      "$SIM_IMAGE" >/dev/null
  fi
}

# ── 엣지 호스트 (DinD + iiot-agent) ────────────────────────────────────
set_cmd_switch() {
  local v=disabled
  if [ "$1" = on ]; then v=enabled; fi
  docker exec "$EDGE_C" sh -c "mkdir -p /etc/iiot/local && echo $v > /etc/iiot/local/cmd-switch"
}

edge_up() {
  local created=0
  if ! c_exists "$EDGE_C"; then
    log "엣지 호스트 $EDGE_C  설비망 주소 $EDGE_OT_IP"
    # 등록 정보(/etc/iiot, /opt/iiot)와 저널(/var/lib/iiot)을 볼륨에 둔다.
    # 볼륨이 없으면 컨테이너를 지울 때 등록이 사라지고 재등록에서 C20이 409를 낸다.
    docker run -d --name "$EDGE_C" --hostname "$SLUG" \
      --privileged --memory "$EDGE_MEM" \
      --network "$DMZ_NET" \
      -v "$TRUST_DIR:/trust-src:ro" \
      -v "$EDGE_C-etc:/etc/iiot" \
      -v "$EDGE_C-opt:/opt/iiot" \
      -v "$EDGE_C-var:/var/lib/iiot" \
      -v "$EDGE_C-docker:/var/lib/docker" \
      -e "IIOT_REGISTRY=$REGISTRY_IN" \
      -e IIOT_REGISTRY_PLAIN_HTTP=true \
      -e "IIOT_RA=$RA_URL" \
      -e "IIOT_EDGE_ID=$EDGE" \
      -e "IIOT_HEALTH_GATE=$HEALTH_GATE" \
      "$EDGE_IMAGE" >/dev/null
    docker network connect --ip "$EDGE_OT_IP" "$OT_NET" "$EDGE_C"
    created=1
  elif ! c_running "$EDGE_C"; then
    docker start "$EDGE_C" >/dev/null
  fi
  wait_inner_docker "$EDGE_C"
  if [ "$created" = 1 ] || [ "$CMD_ENABLED" = 1 ]; then
    if [ "$CMD_ENABLED" = 1 ]; then set_cmd_switch on; else set_cmd_switch off; fi
  fi
}

# 등록 여부: agent.yaml 과 엣지 인증서가 볼륨에 남아 있으면 등록된 것으로 본다 (스펙 02 §3 경로).
is_enrolled() {
  docker exec "$EDGE_C" sh -c 'test -s /etc/iiot/agent.yaml && test -s /etc/iiot/certs/edge.crt'
}

# ── 사이트 콘솔 API ────────────────────────────────────────────────────
json_obj() {
  python3 -c 'import json,sys; a=sys.argv[1:]; print(json.dumps(dict(zip(a[0::2],a[1::2])),ensure_ascii=False))' "$@"
}
json_get() {
  python3 -c 'import json,sys; print(json.load(sys.stdin).get(sys.argv[1],""))' "$1"
}
yaml_body() {
  python3 -c 'import json,sys; print(json.dumps({"yaml":open(sys.argv[1],encoding="utf-8").read()},ensure_ascii=False))' "$1"
}

api_login() {
  mkdir -p "$RUN"
  curl -fsS -c "$JAR" -H 'Content-Type: application/json' \
    -d "$(json_obj username "$ADMIN_USER" password "$ADMIN_PASS")" \
    "$API/auth/login" >/dev/null
}

make_edge_config() {
  CFG_OUT="$EDGES_DIR/$SLUG.edge-config.yaml"
  [ -f "$CFG_SRC" ] || die "엣지 설정 본이 없습니다: $CFG_SRC"
  if [ "$WITH_SIM" = 1 ]; then
    # PLC 주소는 이름이 아니라 IP로 적는다 (안쪽 Docker는 바깥 이름을 풀지 못한다).
    sed -E \
      -e "s/^edgeNodeId:.*/edgeNodeId: $EDGE/" \
      -e "s/^ring:.*/ring: $RING/" \
      -e "s#(opc\.tcp://)[^:/]+#\1$PLC_IP#g" \
      -e "s/10\.210\.5\.10/$PLC_IP/g" \
      "$CFG_SRC" > "$CFG_OUT"
  else
    sed -E \
      -e "s/^edgeNodeId:.*/edgeNodeId: $EDGE/" \
      -e "s/^ring:.*/ring: $RING/" \
      "$CFG_SRC" > "$CFG_OUT"
  fi
}

register_edge() {
  api_login || die "사이트 콘솔 로그인 실패 ($API). integration/up.sh 가 떠 있는지 확인하세요"
  # 이미 등록돼 있으면 실패하므로 결과는 보지 않는다 (up-agent.sh 와 같은 처리).
  curl -fsS -b "$JAR" -H 'Content-Type: application/json' \
    -d "$(json_obj edgeNodeId "$EDGE" ring "$RING" org "$ORG")" \
    "$API/edges" >/dev/null 2>&1 || true
  make_edge_config
  yaml_body "$CFG_OUT" > "$EDGES_DIR/$SLUG.config-body.json"
  curl -fsS -b "$JAR" -X PUT -H 'Content-Type: application/json' \
    --data-binary "@$EDGES_DIR/$SLUG.config-body.json" \
    "$API/edges/$EDGE/config" >/dev/null || die "엣지 설정 저장 실패: $EDGE"
  curl -fsS -b "$JAR" -X POST "$API/edges/$EDGE/config/publish" >/dev/null \
    || die "엣지 설정 게시 실패: $EDGE"
}

do_enroll() {
  local token rc pack code ecode
  # 0) 등록 코드 (짧은 임시 번호): 현장과 같은 길. 콘솔이 코드를 내고, 엣지는 사이트 주소와 코드만 넣는다.
  #    IIOT_ENROLL=pack 이면 건너뛰고 꾸러미로 간다. 코드 API 가 없는 콘솔이면 아래 1) 로 내려간다.
  if [ "${IIOT_ENROLL:-code}" = code ]; then
    ecode="$(curl -fsS -b "$JAR" -X POST "$API/edges/$EDGE/code" 2>/dev/null | json_get code 2>/dev/null || true)"
    if [ -n "$ecode" ]; then
      log "등록 코드로 enroll (iiot-agent enroll --site $RA_URL, 코드는 표준 입력)"
      set +e
      printf '%s\n' "$ecode" | docker exec -i "$EDGE_C" iiot-agent enroll --dev --plain-http \
        --health-gate "$HEALTH_GATE" --site "$RA_URL"
      rc=$?
      set -e
      ecode=""
      enroll_result "$rc"
      return "$rc"
    fi
  fi
  # 1) 등록 꾸러미 (B14 (2)). 꾸러미는 파일로 남기지 않고 표준 입력으로만 넘긴다.
  pack="$(curl -sS -b "$JAR" -X POST -w '\n%{http_code}' "$API/edges/$EDGE/pack" 2>/dev/null || true)"
  code="${pack##*$'\n'}"
  pack="${pack%$'\n'*}"
  set +e
  if [ "$code" = 200 ] && [ -n "$pack" ]; then
    log "등록 꾸러미로 enroll (iiot-agent enroll --pack -)"
    printf '%s\n' "$pack" | docker exec -i "$EDGE_C" iiot-agent enroll --dev --plain-http \
      --health-gate "$HEALTH_GATE" --pack -
    rc=$?
  else
    # 2) 꾸러미 API가 없는 콘솔: 1회용 토큰 (인자가 아니라 표준 입력으로)
    token="$(curl -fsS -b "$JAR" -X POST "$API/edges/$EDGE/tokens" | json_get token)"
    [ -n "$token" ] || die "등록 토큰 발급 실패: $EDGE"
    printf '%s\n' "$token" | docker exec -i "$EDGE_C" iiot-agent enroll --dev \
      --edge "$EDGE" --registry "$REGISTRY_IN" --ra "$RA_URL" --plain-http --health-gate "$HEALTH_GATE"
    rc=$?
  fi
  set -e
  token=""; pack=""
  enroll_result "$rc"
  return "$rc"
}

enroll_result() {
  local rc="$1"
  case "$rc" in
    0) log "enroll 완료: $EDGE" ;;
    10) log "enroll 종료 10: 등록 코드·토큰 오류 (틀림·만료·재사용)" ;;
    11) log "enroll 종료 11: 엣지 ID 불일치" ;;
    12) log "enroll 종료 12: PKI 불가 또는 기존 인증서 충돌 (콘솔에서 옛 인증서 폐기 필요)" ;;
    20) log "enroll 종료 20: 번들 오류 (서명·정책·minAgentVer·레지스트리·드라이버 팩)" ;;
    30) log "enroll 종료 30: preflight 실패 (iiot-agent preflight 로 항목 확인)" ;;
    21) log "enroll 종료 21: 적용 실패 후 롤백" ;;
    *) log "enroll 종료 코드 $rc" ;;
  esac
}

# ── 명령 ────────────────────────────────────────────────────────────────
cmd_up() {
  [ $# -ge 1 ] || die "사용: edges.sh up EDGE [옵션]"
  check_edge_id "$1"
  set_names "$1"
  shift

  RING="$(meta_get RING)"
  RING="${RING:-ring-25}"
  ORG="시험조직"
  CFG_SRC="$HERE/edge-config.yaml"
  SIM_CONFIG="/etc/sim/sim.yaml"
  WITH_SIM=1
  CMD_ENABLED=0
  EDGE_MEM="${IIOT_EDGE_MEM:-2g}"
  FORCE_ENROLL=0
  while [ $# -gt 0 ]; do
    case "$1" in
      --ring) RING="${2:?--ring 값이 없습니다}"; shift 2 ;;
      --org) ORG="${2:?--org 값이 없습니다}"; shift 2 ;;
      --config) CFG_SRC="${2:?--config 값이 없습니다}"; shift 2 ;;
      --sim-config) SIM_CONFIG="${2:?--sim-config 값이 없습니다}"; shift 2 ;;
      --no-sim) WITH_SIM=0; shift ;;
      --cmd-enabled) CMD_ENABLED=1; shift ;;
      --mem) EDGE_MEM="${2:?--mem 값이 없습니다}"; shift 2 ;;
      --force-enroll) FORCE_ENROLL=1; shift ;;
      *) die "모르는 옵션: $1" ;;
    esac
  done

  need docker; need curl; need python3
  mkdir -p "$EDGES_DIR"

  IDX="$(meta_get IDX)"
  if [ -z "$IDX" ]; then IDX="$(alloc_idx)"; fi
  set_addrs
  printf 'EDGE=%s\nIDX=%s\nRING=%s\nSIM=%s\n' "$EDGE" "$IDX" "$RING" "$WITH_SIM" > "$META"

  log "쌍 $IDX: $EDGE  링 $RING  설비망 $OT_SUBNET"
  ensure_dmz
  ensure_images
  ensure_bundle

  docker network inspect "$OT_NET" >/dev/null 2>&1 \
    || docker network create --subnet "$OT_SUBNET" "$OT_NET" >/dev/null

  if [ "$WITH_SIM" = 1 ]; then equip_up; fi
  edge_up

  local rc=0
  if [ "$FORCE_ENROLL" = 0 ] && is_enrolled; then
    log "$EDGE 는 이미 등록돼 있습니다. 토큰 발급과 enroll 을 건너뜁니다"
  else
    register_edge
    do_enroll || rc=$?
  fi

  docker exec "$EDGE_C" iiot-agent status || true
  local equip_line="없음 (--no-sim)"
  if [ "$WITH_SIM" = 1 ]; then
    equip_line="$EQUIP_C  PLC $PLC_IP  화면 http://localhost:$SIM_UI_PORT"
  fi
  cat >&2 <<EOF
[edges] ── $EDGE ──
  엣지 PC      : $EDGE_C   (들어가기: integration/edges.sh sh $EDGE)
  설비 호스트  : $equip_line
  대시보드     : integration/edges.sh ui $EDGE
  수동 동기화  : integration/edges.sh sync $EDGE
  인증서 갱신  : integration/edges.sh renew $EDGE
EOF
  return "$rc"
}

cmd_up_many() {
  [ $# -ge 3 ] || die "사용: edges.sh up-many 부서코드 시작 끝 [옵션]"
  local prefix="$1" from="$2" to="$3" n id failed=""
  shift 3
  [[ "$from" =~ ^[0-9]+$ && "$to" =~ ^[0-9]+$ ]] || die "시작·끝은 숫자여야 합니다"
  # 메모리와 공용 잠금 때문에 차례로 띄운다.
  for n in $(seq "$((10#$from))" "$((10#$to))"); do
    id="$(printf '%s-EDGE-%03d' "$prefix" "$n")"
    if ! bash "${BASH_SOURCE[0]}" up "$id" "$@"; then
      failed="$failed $id"
    fi
  done
  if [ -n "$failed" ]; then
    die "실패한 엣지:$failed"
  fi
}

cmd_ls() {
  need docker
  mkdir -p "$EDGES_DIR"
  printf '%-20s %-4s %-10s %-10s %-14s %-7s %s\n' EDGE IDX EDGE-HOST EQUIP-HOST PLC-IP SIM-UI RING
  local f
  for f in "$EDGES_DIR"/*.env; do
    [ -e "$f" ] || continue
    META="$f"
    set_names "$(meta_get EDGE)"
    IDX="$(meta_get IDX)"
    set_addrs
    printf '%-20s %-4s %-10s %-10s %-14s %-7s %s\n' \
      "$EDGE" "$IDX" "$(c_state "$EDGE_C")" "$(c_state "$EQUIP_C")" "$PLC_IP" "$SIM_UI_PORT" "$(meta_get RING)"
  done
}

cmd_ui() {
  require_edge_host
  local help_text
  help_text="$(docker exec "$EDGE_C" iiot-agent help 2>&1 || true; docker exec "$EDGE_C" iiot-agent --help 2>&1 || true)"
  if [[ "$help_text" =~ (^|[[:space:]])ui([[:space:]]|$) ]]; then
    exec docker exec -it "$EDGE_C" iiot-agent ui
  fi
  log "이 빌드에는 iiot-agent ui 가 없습니다. 2초 갱신 상태 화면으로 대신합니다 (Ctrl-C 로 종료)"
  exec docker exec -it "$EDGE_C" sh -c \
    'while :; do clear; date; echo; iiot-agent status 2>&1; echo; docker ps --format "table {{.Names}}\t{{.Status}}"; sleep 2; done'
}

cmd_down() {
  local purge=0
  if [ "${1:-}" = "-v" ]; then purge=1; fi
  docker rm -f "$EDGE_C" "$EQUIP_C" >/dev/null 2>&1 || true
  if [ "$purge" = 1 ]; then
    docker volume rm "$EDGE_C-etc" "$EDGE_C-opt" "$EDGE_C-var" "$EDGE_C-docker" "$EQUIP_C-docker" \
      >/dev/null 2>&1 || true
    docker network rm "$OT_NET" >/dev/null 2>&1 || true
    if api_login 2>/dev/null; then
      curl -fsS -b "$JAR" -X DELETE "$API/edges/$EDGE" >/dev/null 2>&1 \
        || log "콘솔에서 $EDGE 삭제 실패. 같은 ID를 다시 쓰려면 콘솔에서 엣지와 인증서를 정리하세요"
    else
      log "콘솔에 로그인하지 못해 $EDGE 등록을 지우지 못했습니다"
    fi
    rm -f "$META" "$EDGES_DIR/$SLUG.edge-config.yaml" "$EDGES_DIR/$SLUG.config-body.json"
    log "$EDGE 쌍과 볼륨을 지웠습니다"
  else
    log "$EDGE 쌍을 내렸습니다 (볼륨·설비망·등록은 유지). 다시 띄우기: edges.sh up $EDGE"
  fi
}

cmd_stop_direct() {
  need docker
  local cid
  cid="$(site_cid site-broker)"
  if [ -n "$cid" ]; then
    docker network disconnect iiot-edge_edge-uplink "$cid" 2>/dev/null || true
  fi
  docker compose --env-file "$HERE/edge.env" \
    -f "$RUNTIME_DIR/bundle/compose.yaml" \
    -f "$RUNTIME_DIR/dev/compose.dev.yaml" \
    -f "$HERE/edge.override.yaml" down -v
}

# EDGE 를 받는 명령의 공통 앞부분
with_edge() {
  [ $# -ge 1 ] || die "엣지 ID가 필요합니다"
  check_edge_id "$1"
  set_names "$1"
  need docker
}

main() {
  local cmd="${1:-help}"
  if [ $# -gt 0 ]; then shift; fi
  case "$cmd" in
    help|-h|--help) usage ;;
    up) cmd_up "$@" ;;
    up-many) cmd_up_many "$@" ;;
    ls) cmd_ls ;;
    sh) with_edge "$@"; require_edge_host; exec docker exec -it "$EDGE_C" sh ;;
    ui) with_edge "$@"; cmd_ui ;;
    status) with_edge "$@"; require_edge_host; docker exec "$EDGE_C" iiot-agent status ;;
    sync) with_edge "$@"; require_edge_host; docker exec "$EDGE_C" iiot-agent sync ;;
    renew) with_edge "$@"; require_edge_host; docker exec "$EDGE_C" iiot-agent renew ;;
    ps) with_edge "$@"; require_edge_host
        docker exec "$EDGE_C" docker ps --format 'table {{.Names}}\t{{.Status}}' ;;
    exec)
      with_edge "$@"; require_edge_host; shift
      if [ "${1:-}" = "--" ]; then shift; fi
      [ $# -ge 1 ] || die "사용: edges.sh exec EDGE -- 명령..."
      docker exec "$EDGE_C" "$@" ;;
    cmd-switch)
      with_edge "$@"; require_edge_host
      case "${2:-}" in
        on|off) set_cmd_switch "$2"; log "$EDGE 로컬 명령 스위치: $2" ;;
        *) die "사용: edges.sh cmd-switch EDGE on|off" ;;
      esac ;;
    stop) with_edge "$@"; docker stop "$EDGE_C" "$EQUIP_C" 2>/dev/null || true ;;
    start)
      with_edge "$@"
      if c_exists "$EQUIP_C"; then docker start "$EQUIP_C" >/dev/null; fi
      c_exists "$EDGE_C" || die "$EDGE_C 가 없습니다. 먼저: edges.sh up $EDGE"
      docker start "$EDGE_C" >/dev/null
      wait_inner_docker "$EDGE_C" ;;
    down) with_edge "$@"; shift; cmd_down "$@" ;;
    stop-direct) cmd_stop_direct ;;
    *) usage; die "모르는 명령: $cmd" ;;
  esac
}

main "$@"
