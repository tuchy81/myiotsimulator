#!/bin/bash
# 공통 배포 번들 CI (스펙 03 §10): 빌드 → 레지스트리에 올림 → 다이제스트 확인 → 조립 → 검사 → 서명·게시 → ring-5 태그 이동.
#
#   bundle/ci/build-bundle.sh [단계…]            단계: build push assemble check publish (기본: 전부)
#
# 환경변수
#   REGISTRY      이미지를 올리고 번들을 게시할 레지스트리 (기본 localhost:5000. 통합 환경은 harbor.p03.local:5000). 개발은 평문 HTTP
#   RING          옮길 링 태그 (기본 ring-5. 이후 링은 관찰 뒤 수동 승격)
#   COSIGN_KEY    번들 서명 키 (기본 shared/dev-pki/out/cosign/cosign.key)
#   TRUST_DIR     명령 서명 공개키가 있는 곳 (기본 shared/dev-pki/out/trust). cmd-sign-*.pub 최대 2개를 번들 trust/에 넣는다
#   BUNDLECTL     bundlectl 실행 명령 (기본: docker run … iiot/bundlectl:dev). 스펙 02 시험 키트가 제공한다
#   PLAIN_HTTP    1이면 bundlectl에 --plain-http (기본 1)
#   OUT           조립 결과 디렉터리 (기본 <파트>/out/bundle)
#
# 무거운 docker 작업은 규약대로 /tmp/iiot-docker.lock 을 잡고 한다.
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
SPEC="$(cd "$HERE/../.." && pwd)"
ROOT="$(cd "$SPEC/../../.." && pwd)"
SPEC_REL="l2-edge/containers/spec03-edge-runtime"

REGISTRY="${REGISTRY:-localhost:5000}"
RING="${RING:-ring-5}"
COSIGN_KEY="${COSIGN_KEY:-$ROOT/shared/dev-pki/out/cosign/cosign.key}"
TRUST_DIR="${TRUST_DIR:-$ROOT/shared/dev-pki/out/trust}"
PLAIN_HTTP="${PLAIN_HTTP:-1}"
OUT="${OUT:-$SPEC/out/bundle}"
LOCK=/tmp/iiot-docker.lock
VERSION="$(sed -n 's/^version: *//p' "$SPEC/bundle/bundle.yaml" | tr -d '"')"

# 이미지 이름 → Gradle 모듈 (mosquitto는 자체 Dockerfile)
IMAGES="mosquitto uplink-agent health-agent cmd-agent collector"
module_of() {
  case "$1" in
    uplink-agent) echo uplink ;;
    health-agent) echo health-agent ;;
    cmd-agent) echo cmd-agent ;;
    collector) echo collector ;;
  esac
}

log() { echo "[bundle-ci] $*"; }

build() {
  log "build: 이미지 5종 + 시험 키트(정책 검사 도구)"
  flock "$LOCK" docker build -q -f "$ROOT/$SPEC_REL/localbus/Dockerfile" -t iiot/mosquitto:dev "$ROOT"
  for img in uplink-agent health-agent cmd-agent collector; do
    flock "$LOCK" docker build -q -f "$ROOT/$SPEC_REL/docker/edge-java.Dockerfile" \
      --build-arg MODULE="$(module_of "$img")" -t "iiot/$img:dev" "$ROOT"
  done
  flock "$LOCK" docker build -q -f "$ROOT/$SPEC_REL/docker/edge-java.Dockerfile" --build-arg MODULE=testkit -t iiot/edge-testkit:dev "$ROOT"
}

push() {
  log "push: $REGISTRY/iiot/<name>:$VERSION"
  : > "$SPEC/out/digests.env"
  for img in $IMAGES; do
    docker tag "iiot/$img:dev" "$REGISTRY/iiot/$img:$VERSION"
    flock "$LOCK" docker push -q "$REGISTRY/iiot/$img:$VERSION" >/dev/null
    # 다이제스트는 레지스트리가 정한 값을 쓴다
    digest="$(docker inspect --format '{{range .RepoDigests}}{{println .}}{{end}}' "$REGISTRY/iiot/$img:$VERSION" \
      | grep "^$REGISTRY/iiot/$img@sha256:" | head -1 | sed 's/.*@sha256://')"
    [ ${#digest} -eq 64 ] || { echo "cannot resolve digest of $img" >&2; exit 1; }
    echo "$img=$digest" >> "$SPEC/out/digests.env"
    log "  $img sha256:$digest"
  done
}

assemble() {
  log "assemble: $OUT"
  [ -s "$SPEC/out/digests.env" ] || { echo "out/digests.env missing: run the push step first" >&2; exit 1; }
  rm -rf "$OUT"
  mkdir -p "$OUT/config" "$OUT/trust"
  cp "$SPEC/bundle/bundle.yaml" "$OUT/bundle.yaml"
  cp -r "$SPEC/bundle/config/." "$OUT/config/"
  cp "$SPEC/bundle/compose.yaml" "$OUT/compose.yaml"
  while IFS='=' read -r img digest; do
    sed -i "s#/iiot/$img@sha256:[0-9a-f]\{64\}#/iiot/$img@sha256:$digest#g" "$OUT/compose.yaml"
  done < "$SPEC/out/digests.env"
  # 명령 서명 공개키: 현재 + 다음, 최대 2개 (스펙 00 §8.1)
  n=0
  for k in $(ls "$TRUST_DIR"/cmd-sign-*.pub 2>/dev/null | sort | tail -2); do
    cp "$k" "$OUT/trust/"
    n=$((n + 1))
  done
  [ "$n" -ge 1 ] || { echo "no cmd-sign-*.pub in $TRUST_DIR" >&2; exit 1; }
  # compose.dev.yaml은 번들에 넣지 않는다 (MUST)
  if find "$OUT" -name 'compose.dev.yaml' | grep -q .; then echo "compose.dev.yaml must not be in the bundle" >&2; exit 1; fi
  (cd "$OUT" && find . -type f | sort)
}

check() {
  log "check: R1–R11, 스펙 03 §2 표, bundle.yaml 형식"
  docker run --rm -v "$OUT:/bundle:ro" iiot/edge-testkit:dev policy-check --compose /bundle/compose.yaml --bundle /bundle/bundle.yaml --final
  if docker image inspect iiot/bundlectl:dev >/dev/null 2>&1 || [ -n "${BUNDLECTL:-}" ]; then
    bundlectl policy --compose /bundle/compose.yaml
  else
    log "  iiot/bundlectl:dev 없음: bundlectl policy는 건너뛴다 (같은 R1–R11을 위에서 Java BundlePolicy로 검사했다)"
  fi
}

bundlectl() {
  if [ -n "${BUNDLECTL:-}" ]; then
    $BUNDLECTL "$@"
  else
    docker run --rm --network host -v "$OUT:/bundle:ro" -v "$(dirname "$COSIGN_KEY"):/keys:ro" iiot/bundlectl:dev "$@"
  fi
}

publish() {
  log "publish: 서명해서 $REGISTRY/iiot/edge-bundle 에 올리고 $RING 태그를 옮긴다"
  if ! docker image inspect iiot/bundlectl:dev >/dev/null 2>&1 && [ -z "${BUNDLECTL:-}" ]; then
    echo "iiot/bundlectl:dev not found (스펙 02 시험 키트가 제공). 조립·검사까지는 끝났다: $OUT" >&2
    exit 3
  fi
  plain=""
  [ "$PLAIN_HTTP" = "1" ] && plain="--plain-http"
  key="/keys/$(basename "$COSIGN_KEY")"
  # 버전 태그로 한 번, 링 태그로 한 번 올린다. 링 태그를 다시 올리는 것이 "태그를 옮기는" 것이다
  bundlectl push-bundle --dir /bundle --ref "$REGISTRY/iiot/edge-bundle:v$VERSION" --key "$key" $plain
  bundlectl push-bundle --dir /bundle --ref "$REGISTRY/iiot/edge-bundle:$RING" --key "$key" $plain
  bundlectl verify --ref "$REGISTRY/iiot/edge-bundle:$RING" --pub "/keys/cosign.pub" $plain
  log "published $REGISTRY/iiot/edge-bundle:$RING (v$VERSION)"
}

mkdir -p "$SPEC/out"
steps=("$@")
[ ${#steps[@]} -eq 0 ] && steps=(build push assemble check publish)
for s in "${steps[@]}"; do
  case "$s" in
    build | push | assemble | check | publish) "$s" ;;
    *) echo "unknown step $s (build push assemble check publish)" >&2; exit 2 ;;
  esac
done
