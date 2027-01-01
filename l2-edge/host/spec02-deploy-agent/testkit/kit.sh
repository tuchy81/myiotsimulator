#!/usr/bin/env bash
# 스펙 02 시험 키트 도우미.
#   kit.sh build                이미지 빌드 (iiot/bundlectl, iiot/mock-est, iiot/edge-host — 태그는 KIT_TAG, 기본 dev)
#   kit.sh up                   레지스트리 + 모의 EST + 엣지 호스트 기동, hello 이미지와 번들·설정 게시
#   kit.sh push <이름> [ring]   번들 게시: hello | hello-v2 | hello-v3 | … | bad-unsigned | bad-ports | bad-health | bad-foreign
#   kit.sh push-config <파일>   엣지 설정 게시 (configs/ 아래 파일 이름 또는 경로). 서명 없이: NO_SIGN=1
#   kit.sh push hello2 [ring]   공통 번들 3.1.0 형식 (드라이버·명령 링크 템플릿, localbus·cmd 흉내, 번들에 로컬 버스 계정 없음. B05·B16, 감사 A-02)
#   kit.sh push-driver <이름> <버전> [signed|unsigned|bundlekey|broken|native|noschema|spi1]   수집 드라이버 팩 게시 (ring-25 태그도 옮긴다)
#   kit.sh push-cmdlink <이름> <버전> [signed|bundlekey|broken|reviewers1|noschema]           명령 링크 팩 게시 (B16-4)
#   kit.sh est-admin <경로?질의>  모의 EST 관리 API (예: ratelimit?reset=WELD-EDGE-012)
#   kit.sh code <코드> [엣지] [ttl초] [유효일수] [등록 정보의 엣지 ID]   모의 EST 에 등록 코드 추가 (사이트 콘솔의 코드 발급 흉내)
#   kit.sh edge <명령…>         엣지 호스트 안에서 실행 (예: kit.sh edge iiot-agent status)
#   kit.sh bundlectl <인자…>    iiot/bundlectl:$KIT_TAG 를 키트 네트워크에서 실행
#   kit.sh down                 모두 내리고 볼륨 삭제
# KIT_TAG (기본 dev): 키트가 만들고 쓰는 이미지 태그 (iiot/bundlectl, iiot/mock-est, iiot/edge-host).
#   통합 스택이 :dev 이미지를 쓰는 중이면 KIT_TAG=kit 처럼 다른 태그로 돌려 그 이미지를 덮어쓰지 않는다.
# docker build / up 은 무겁다. 밖에서 잠금을 잡고 부른다: flock /tmp/iiot-docker.lock testkit/kit.sh up
set -euo pipefail
HERE=$(cd "$(dirname "$0")" && pwd)
ROOT=$(cd "$HERE/../../../.." && pwd)
PKI=${PKI_DIR:-$ROOT/shared/dev-pki/out}
WORK=$HERE/.work
NET=iiot-agent-kit
REG=${KIT_REGISTRY:-harbor.p03.local:5000}        # 키트 네트워크 안에서 본 레지스트리
EDGE_ID=${IIOT_EDGE_ID:-WELD-EDGE-012}
DC=(docker compose -f "$HERE/compose.yaml")
EDGE_CT=iiot-agent-kit-edge-host-1
export KIT_TAG=${KIT_TAG:-dev}

edge() { docker exec -i "$EDGE_CT" "$@"; }

bundlectl() {
  docker run --rm --network "$NET" -v "$WORK:/work" -v "$HERE/configs:/configs:ro" -v "$PKI/cosign:/keys:ro" \
    -v "$PKI/driver-sign:/dkeys:ro" "iiot/bundlectl:$KIT_TAG" "$@"
}

est_admin() { curl -fsS --cacert "$PKI/ca.crt" -X POST "https://localhost:8444/admin/$1" >/dev/null; }

build() {
  local df=$ROOT/l2-edge/host/spec02-deploy-agent/Dockerfile
  docker build -q -f "$df" --target bundlectl -t "iiot/bundlectl:$KIT_TAG" "$ROOT" >/dev/null
  docker build -q -f "$df" --target mock-est -t "iiot/mock-est:$KIT_TAG" "$ROOT" >/dev/null
  docker build -q -f "$df" --target edge-host -t "iiot/edge-host:$KIT_TAG" "$ROOT" >/dev/null
  echo "[kit] images built"
}

# hello 이미지(busybox)를 개발 레지스트리에 올리고 다이제스트를 기록한다.
# 호스트 docker 의 insecure-registry 설정에 기대지 않으려고 엣지 호스트 안쪽 docker 로 push 한다.
push_image() {
  mkdir -p "$WORK"
  docker image inspect busybox:1.36.1 >/dev/null 2>&1 || docker pull -q busybox:1.36.1
  docker save busybox:1.36.1 | edge docker load >/dev/null
  edge docker tag busybox:1.36.1 "$REG/iiot/hello:1"
  edge docker push -q "$REG/iiot/hello:1" >/dev/null
  local d
  d=$(edge docker image inspect --format '{{range .RepoDigests}}{{println .}}{{end}}' "$REG/iiot/hello:1" | grep "^$REG/iiot/hello@" | head -1)
  [ -n "$d" ] || { echo "[kit] hello 이미지 다이제스트를 얻지 못했다" >&2; exit 1; }
  echo "iiot/hello@${d##*@}" > "$WORK/hello-image"
  # 안쪽 docker 에서 지워 둔다: 에이전트의 `compose pull` 이 실제로 레지스트리에서 받게 한다
  edge docker rmi -f "$REG/iiot/hello:1" busybox:1.36.1 >/dev/null 2>&1 || true
  echo "[kit] pushed $REG/$(cat "$WORK/hello-image")"
}

# stage <이름> : $WORK/<이름>/ 에 번들 디렉터리를 만든다
stage() {
  local name=$1 image version=$1 health="test -f /tmp/ready" extra="" dir
  image=$(cat "$WORK/hello-image")
  dir=$WORK/$name
  rm -rf "$dir" && mkdir -p "$dir/trust"
  local src=$HERE/bundles/hello
  case $name in hello2*) src=$HERE/bundles/hello2 ;; esac
  cp -r "$src/config" "$dir/"
  sed -e "s#@@IMAGE@@#$image#g" "$src/bundle.yaml" > "$dir/bundle.yaml"
  cp "$PKI"/trust/cmd-sign-*.pub "$dir/trust/"
  # 번들 3.0: 드라이버 서명 공개키 (C15 는 드라이버·명령 링크 팩을 이 키로만 검증한다, D-7)
  case $name in hello2*) cp "$PKI"/driver-sign/driver-sign-*.pub "$dir/trust/" ;; esac
  case $name in
    bad-ports) extra='    ports: ["18080:8080"]' ;;                 # R2 위반
    bad-health) health="exit 1" ;;                                 # 헬스 게이트 미통과
    bad-foreign) : ;;                                              # 아래에서 레지스트리를 바꾼다 (R1 위반)
  esac
  sed -e "s#@@IMAGE@@#$image#g" -e "s#@@VERSION@@#$version#g" -e "s#@@COLLECTOR_HEALTH@@#$health#g" \
      -e "s#@@EXTRA@@#$extra#g" "$src/compose.yaml.tmpl" > "$dir/compose.yaml"
  if [ "$name" = bad-foreign ]; then
    sed -i "0,/\${IIOT_REGISTRY}\/iiot\/hello/s##docker.io/library/busybox#" "$dir/compose.yaml"
  fi
}

push() {
  local name=$1 ring=${2:-ring-25} flags=(--plain-http)
  stage "$name"
  case $name in
    bad-unsigned) flags+=(--no-sign) ;;
    bad-*) flags+=(--no-policy) ;;
  esac
  bundlectl push-bundle --dir "/work/$name" --ref "$REG/iiot/edge-bundle:$ring" --key /keys/cosign.key "${flags[@]}"
}

# 팩 스키마 (schema/connector.schema.json, 커넥터 스키마 프로파일 v1, D-4 필수).
# 시험 키트 opcua 팩은 endpoint·params.security 를 검사한다 (S3-33). 다른 팩은 객체이기만 하면 된다
pack_schema() {
  if [ "$1" = opcua ]; then
    cat <<'JSON'
{ "type": "object", "required": ["endpoint", "tags"],
  "properties": {
    "endpoint": { "type": "string", "pattern": "^opc\\.tcp://" },
    "params": { "type": "object", "additionalProperties": false, "properties": { "security": { "enum": ["none", "basic256sha256"] } } },
    "tags": { "type": "array", "items": { "type": "object", "required": ["addr"] } } } }
JSON
  else
    echo '{ "type": "object" }'
  fi
}

# push_driver <이름> <버전> [signed|unsigned|bundlekey|broken|native|noschema|spi1] : 수집 드라이버 팩 (INTERFACES-v2.3)
push_driver() {
  local name=$1 ver=$2 mode=${3:-signed} dir flags=(--plain-http --ring ring-25 --key /dkeys/driver-sign-2027.key) native=false spi=2
  dir=$WORK/drv-$name-$ver
  rm -rf "$dir" && mkdir -p "$dir/lib" "$dir/schema"
  [ "$mode" = native ] && native=true
  [ "$mode" = spi1 ] && spi=1
  cat > "$dir/driver.yaml" <<YAML
apiVersion: iiot/v2
kind: EdgeDriver
name: $name
version: $ver
spiVersion: "$spi"
minHostVer: 3.0.0
maker: 시험 키트
mode: poll
egress: [{proto: tcp, port: 2004}]
resources: {cpus: "0.25", memory: 64m}
native: $native
review: {id: KIT-$name-$ver, reviewers: 1}
YAML
  echo "kit driver $name $ver" > "$dir/lib/$name-driver-$ver.jar"
  pack_schema "$name" > "$dir/schema/connector.schema.json"
  case $mode in
    unsigned) flags+=(--no-sign) ;;
    bundlekey) flags=(--plain-http --ring ring-25 --key /keys/cosign.key) ;;   # 번들 키로 서명 (S3-20: 거부돼야 한다)
    broken) echo broken > "$dir/broken" ;;                                     # 헬스 게이트 미통과 (S3-22)
    native|spi1) flags+=(--no-validate) ;;                                      # bundlectl 은 거부한다. 시험용으로 우회
    noschema) rm -rf "$dir/schema"; flags+=(--no-validate) ;;                  # D-4 위반 (S3-34)
  esac
  bundlectl push-driver --dir "/work/drv-$name-$ver" --registry "$REG" "${flags[@]}"
}

# push_cmdlink <이름> <버전> [signed|bundlekey|broken|reviewers1|noschema] : 명령 링크 팩 (INTERFACES-v2.3 §3)
push_cmdlink() {
  local name=$1 ver=$2 mode=${3:-signed} dir flags=(--plain-http --ring ring-25 --key /dkeys/driver-sign-2027.key) reviewers=2
  dir=$WORK/lnk-$name-$ver
  rm -rf "$dir" && mkdir -p "$dir/lib" "$dir/schema"
  [ "$mode" = reviewers1 ] && reviewers=1
  cat > "$dir/cmdlink.yaml" <<YAML
apiVersion: iiot/v2
kind: EdgeCommandLink
name: $name
version: $ver
spiVersion: "1"
minCmdVer: 3.0.0
maker: 시험 키트
egress: [{proto: tcp, port: 4840}]
native: false
review: {id: KIT-LNK-$name-$ver, reviewers: $reviewers}
YAML
  echo "kit cmdlink $name $ver" > "$dir/lib/$name-link-$ver.jar"
  echo '{ "type": "object", "required": ["base"], "properties": { "base": { "type": "string", "minLength": 1 } } }' > "$dir/schema/connector.schema.json"
  case $mode in
    bundlekey) flags=(--plain-http --ring ring-25 --key /keys/cosign.key) ;;   # S3-38: 번들 키 서명 → 거부
    broken) echo broken > "$dir/broken" ;;                                     # S3-39: cmd 헬스 게이트 미통과
    reviewers1) flags+=(--no-validate) ;;                                      # S3-38: 1인 검수. --no-validate 로도 게시되지 않는다 (종료 1)
    noschema) rm -rf "$dir/schema"; flags+=(--no-validate) ;;
  esac
  bundlectl push-cmdlink --dir "/work/lnk-$name-$ver" --registry "$REG" "${flags[@]}"
}

push_config() {
  local f=$1 flags=(--plain-http) path
  if [ -f "$HERE/configs/$f" ]; then path=/configs/$f; else mkdir -p "$WORK"; cp "$f" "$WORK/_config.yaml"; path=/work/_config.yaml; fi
  [ -n "${NO_SIGN:-}" ] && flags+=(--no-sign)
  [ -n "${NO_VALIDATE:-}" ] && flags+=(--no-validate)
  bundlectl push-config --file "$path" --ref "$REG/iiot/edge-config/$EDGE_ID:current" --key /keys/cosign.key "${flags[@]}"
}

case ${1:-} in
  build) build ;;
  up)
    [ -f "$PKI/ca.crt" ] || { echo "개발 PKI 가 없다: docker compose -f shared/dev-pki/compose.yaml run --rm pki-init" >&2; exit 1; }
    build
    "${DC[@]}" up -d --wait
    push_image
    push hello
    push_config edge-config.yaml
    echo "[kit] 준비됨. 등록 예:"
    echo "  testkit/kit.sh code K7QF-2M9P"
    echo "  echo K7QF-2M9P | docker exec -i $EDGE_CT iiot-agent enroll --site est.p03.local --plain-http"
    ;;
  push) shift; push "$@" ;;
  push-config) shift; push_config "$@" ;;
  push-driver) shift; push_driver "$@" ;;
  push-cmdlink) shift; push_cmdlink "$@" ;;
  push-image) push_image ;;
  code)
    casha=$(edge sh -c "openssl x509 -in /etc/iiot/trust/ca-roots.pem -outform DER | sha256sum | cut -d' ' -f1")
    est_admin "codes?code=$2&edge=${3:-$EDGE_ID}&groupId=HHI-D01-P03&registry=$REG&ra=https://est.p03.local:8443&raCaSha256=$casha&ttl=${4:-3600}&validDays=${5:-365}${6:+&packEdge=$6}" ;;
  est-admin) est_admin "$2" ;;
  edge) shift; edge "$@" ;;
  bundlectl) shift; bundlectl "$@" ;;
  down) "${DC[@]}" down -v --remove-orphans ;;
  *) sed -n '2,18p' "$0"; exit 2 ;;
esac
