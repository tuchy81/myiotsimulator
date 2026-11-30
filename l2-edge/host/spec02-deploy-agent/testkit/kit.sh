#!/usr/bin/env bash
# 스펙 02 시험 키트 도우미.
#   kit.sh build                이미지 빌드 (iiot/bundlectl:dev, iiot/mock-est:dev, iiot/edge-host:dev)
#   kit.sh up                   레지스트리 + 모의 EST + 엣지 호스트 기동, hello 이미지와 번들·설정 게시
#   kit.sh push <이름> [ring]   번들 게시: hello | hello-v2 | hello-v3 | … | bad-unsigned | bad-ports | bad-health | bad-foreign
#   kit.sh push-config <파일>   엣지 설정 게시 (configs/ 아래 파일 이름 또는 경로). 서명 없이: NO_SIGN=1
#   kit.sh token <토큰> [엣지] [ttl초] [유효일수]   모의 EST 에 1회용 토큰 추가
#   kit.sh edge <명령…>         엣지 호스트 안에서 실행 (예: kit.sh edge iiot-agent status)
#   kit.sh bundlectl <인자…>    iiot/bundlectl:dev 를 키트 네트워크에서 실행
#   kit.sh down                 모두 내리고 볼륨 삭제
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

edge() { docker exec -i "$EDGE_CT" "$@"; }

bundlectl() {
  docker run --rm --network "$NET" -v "$WORK:/work" -v "$HERE/configs:/configs:ro" -v "$PKI/cosign:/keys:ro" iiot/bundlectl:dev "$@"
}

est_admin() { curl -fsS --cacert "$PKI/ca.crt" -X POST "https://localhost:8444/admin/$1" >/dev/null; }

build() {
  local df=$ROOT/l2-edge/host/spec02-deploy-agent/Dockerfile
  docker build -q -f "$df" --target bundlectl -t iiot/bundlectl:dev "$ROOT" >/dev/null
  docker build -q -f "$df" --target mock-est -t iiot/mock-est:dev "$ROOT" >/dev/null
  docker build -q -f "$df" --target edge-host -t iiot/edge-host:dev "$ROOT" >/dev/null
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
  cp -r "$HERE/bundles/hello/config" "$HERE/bundles/hello/bundle.yaml" "$dir/"
  cp "$PKI"/trust/cmd-sign-*.pub "$dir/trust/"
  case $name in
    bad-ports) extra='    ports: ["18080:8080"]' ;;                 # R2 위반
    bad-health) health="exit 1" ;;                                 # 헬스 게이트 미통과
    bad-foreign) : ;;                                              # 아래에서 레지스트리를 바꾼다 (R1 위반)
  esac
  sed -e "s#@@IMAGE@@#$image#g" -e "s#@@VERSION@@#$version#g" -e "s#@@COLLECTOR_HEALTH@@#$health#g" \
      -e "s#@@EXTRA@@#$extra#g" "$HERE/bundles/hello/compose.yaml.tmpl" > "$dir/compose.yaml"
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
    echo "  echo dev-token-012 | docker exec -i $EDGE_CT iiot-agent enroll --edge $EDGE_ID --registry $REG --ra https://est.p03.local:8443 --plain-http"
    ;;
  push) shift; push "$@" ;;
  push-config) shift; push_config "$@" ;;
  push-image) push_image ;;
  token) est_admin "tokens?token=$2&edge=${3:-$EDGE_ID}&ttl=${4:-3600}&validDays=${5:-365}" ;;
  est-admin) est_admin "$2" ;;
  edge) shift; edge "$@" ;;
  bundlectl) shift; bundlectl "$@" ;;
  down) "${DC[@]}" down -v --remove-orphans ;;
  *) sed -n '2,12p' "$0"; exit 2 ;;
esac
