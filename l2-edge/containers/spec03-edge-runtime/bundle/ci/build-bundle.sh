#!/bin/bash
# 공통 배포 번들 CI (스펙 03 §10, 번들 3.1.0 / 계약 2.0, B05·B16): 빌드 → 이미지 게시·다이제스트 → 수집 드라이버 팩 서명·게시
# → 명령 링크 팩 서명·게시 → 조립 → 검사 → 번들 서명·게시.
#
#   bundle/ci/build-bundle.sh [단계…]     단계: build push drivers cmdlinks assemble check publish (기본: 전부)
#
# 환경변수
#   REGISTRY      이미지·팩·번들을 올릴 레지스트리 (기본 localhost:5000. 통합 환경은 harbor.p03.local:5000). 개발은 평문 HTTP
#   RING          옮길 링 태그 (기본 ring-5. 이후 링은 관찰 뒤 수동 승격). 번들·드라이버 팩·명령 링크 팩에 같이 쓴다
#   COSIGN_KEY    번들 서명 키 (기본 shared/dev-pki/out/cosign/cosign.key)
#   DRIVER_KEY    드라이버 서명 키 (기본 shared/dev-pki/out/driver-sign/driver-sign-2027.key). 번들 키와 다르다 (INTERFACES §1.1).
#                 수집 드라이버 팩과 명령 링크 팩을 같은 키로 서명한다 (D-7). 둘은 kind·저장소로 구분한다
#   TRUST_DIR     공개키가 있는 곳 (기본 shared/dev-pki/out/trust). cmd-sign-*.pub, driver-sign-*.pub 각각 최대 2개를 번들 trust/에 넣는다
#   BUNDLECTL     bundlectl 실행 명령 (기본: docker run … iiot/bundlectl:dev). 스펙 02 시험 키트가 제공한다
#   PLAIN_HTTP    1이면 bundlectl에 --plain-http (기본 1)
#   OUT           조립 결과 디렉터리 (기본 <파트>/out/bundle). 드라이버 팩은 <파트>/out/drivers/{name}/(driver.tar.gz, pack/),
#                 명령 링크 팩은 <파트>/out/cmdlinks/{name}/(cmdlink.tar.gz, pack/)
#
# 번들 3.1.0 (점검 A-02): 로컬 버스 계정 파일(credentials)은 번들에 넣지 않는다. assemble과 check가 둘 다 막는다.
# 무거운 docker 작업은 규약대로 /tmp/iiot-docker.lock 을 잡고 한다.
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
SPEC="$(cd "$HERE/../.." && pwd)"
ROOT="$(cd "$SPEC/../../.." && pwd)"
SPEC_REL="l2-edge/containers/spec03-edge-runtime"

REGISTRY="${REGISTRY:-localhost:5000}"
RING="${RING:-ring-5}"
COSIGN_KEY="${COSIGN_KEY:-$ROOT/shared/dev-pki/out/cosign/cosign.key}"
DRIVER_KEY="${DRIVER_KEY:-$ROOT/shared/dev-pki/out/driver-sign/driver-sign-2027.key}"
TRUST_DIR="${TRUST_DIR:-$ROOT/shared/dev-pki/out/trust}"
PLAIN_HTTP="${PLAIN_HTTP:-1}"
OUT="${OUT:-$SPEC/out/bundle}"
DRIVERS_OUT="$SPEC/out/drivers"
CMDLINKS_OUT="$SPEC/out/cmdlinks"
LOCK=/tmp/iiot-docker.lock
VERSION="$(sed -n 's/^version: *//p' "$SPEC/bundle/bundle.yaml" | tr -d '"')"
HOST_VERSION="$(sed -n '/^collectorHost:/,/^[a-z]/s/^  version: *//p' "$SPEC/bundle/bundle.yaml" | sed 's/ *#.*//' | tr -d '"')"
CMD_VERSION="$(sed -n '/^cmd:/,/^[a-z]/s/^  version: *//p' "$SPEC/bundle/bundle.yaml" | sed 's/ *#.*//' | tr -d '"')"
# 공식 수집 드라이버 팩 2.0.1 (INTERFACES-v2.3 §1). demo는 S6-07(엣지 쌍에 드라이버 추가) 확인용으로 함께 게시한다
DRIVERS="opcua modbus lora demo"
# 공식 명령 링크 팩 2.0.1 (INTERFACES-v2.3 §1, §3). 모듈 cmdlinks:{name}
CMDLINKS="opcua modbus demo"

# 이미지 이름 → Gradle 모듈 (mosquitto는 자체 Dockerfile)
IMAGES="mosquitto uplink-agent health-agent cmd-agent collector-host"
module_of() {
  case "$1" in
    uplink-agent) echo uplink ;;
    health-agent) echo health-agent ;;
    cmd-agent) echo cmd-agent ;;
    collector-host) echo collector-host ;;
  esac
}

log() { echo "[bundle-ci] $*"; }
plain_flag() { [ "$PLAIN_HTTP" = "1" ] && echo "--plain-http" || true; }

build() {
  log "build: 이미지 5종 + 시험 키트(정책 검사 도구) + 수집 드라이버 팩 ($DRIVERS) + 명령 링크 팩 ($CMDLINKS)"
  flock "$LOCK" docker build -q -f "$ROOT/$SPEC_REL/localbus/Dockerfile" -t iiot/mosquitto:dev "$ROOT"
  for img in uplink-agent health-agent cmd-agent collector-host; do
    flock "$LOCK" docker build -q -f "$ROOT/$SPEC_REL/docker/edge-java.Dockerfile" \
      --build-arg MODULE="$(module_of "$img")" -t "iiot/$img:dev" "$ROOT"
  done
  flock "$LOCK" docker build -q -f "$ROOT/$SPEC_REL/docker/edge-java.Dockerfile" --build-arg MODULE=testkit -t iiot/edge-testkit:dev "$ROOT"
  # 드라이버 팩: driver.tar.gz + 풀린 팩(pack/, 개발 모드가 그대로 마운트) + driver-tck 결과
  rm -rf "$DRIVERS_OUT"
  mkdir -p "$DRIVERS_OUT"
  flock "$LOCK" docker build -q -f "$ROOT/$SPEC_REL/docker/edge-java.Dockerfile" --target driver-packs \
    -o "type=local,dest=$DRIVERS_OUT" "$ROOT"
  for d in $DRIVERS; do
    log "  $d: $(tail -1 "$DRIVERS_OUT/$d/tck-report.txt")"
    grep -q "TCK RESULT: PASS" "$DRIVERS_OUT/$d/tck-report.txt" || { echo "driver-tck failed for $d" >&2; exit 1; }
  done
  # 명령 링크 팩 (B16-4): cmdlink.tar.gz + 풀린 팩 + cmdlink-tck 결과
  rm -rf "$CMDLINKS_OUT"
  mkdir -p "$CMDLINKS_OUT"
  flock "$LOCK" docker build -q -f "$ROOT/$SPEC_REL/docker/edge-java.Dockerfile" --target cmdlink-packs \
    -o "type=local,dest=$CMDLINKS_OUT" "$ROOT"
  for l in $CMDLINKS; do
    [ -f "$CMDLINKS_OUT/$l/cmdlink.tar.gz" ] || { echo "command link pack $l missing" >&2; exit 1; }
    if [ -f "$CMDLINKS_OUT/$l/tck-report.txt" ]; then
      log "  cmdlink $l: $(tail -1 "$CMDLINKS_OUT/$l/tck-report.txt")"
      grep -q "RESULT: PASS" "$CMDLINKS_OUT/$l/tck-report.txt" || { echo "cmdlink-tck failed for $l" >&2; exit 1; }
    fi
  done
}

push() {
  log "push: $REGISTRY/iiot/<name>:<version>"
  : > "$SPEC/out/digests.env"
  for img in $IMAGES; do
    tag="$VERSION"
    [ "$img" = "collector-host" ] && tag="$HOST_VERSION"
    [ "$img" = "cmd-agent" ] && tag="$CMD_VERSION"
    docker tag "iiot/$img:dev" "$REGISTRY/iiot/$img:$tag"
    flock "$LOCK" docker push -q "$REGISTRY/iiot/$img:$tag" >/dev/null
    # 다이제스트는 레지스트리가 정한 값을 쓴다
    digest="$(docker inspect --format '{{range .RepoDigests}}{{println .}}{{end}}' "$REGISTRY/iiot/$img:$tag" \
      | grep "^$REGISTRY/iiot/$img@sha256:" | head -1 | sed 's/.*@sha256://')"
    [ ${#digest} -eq 64 ] || { echo "cannot resolve digest of $img" >&2; exit 1; }
    echo "$img=$digest" >> "$SPEC/out/digests.env"
    log "  $img sha256:$digest"
  done
}

bundlectl() {
  if [ -n "${BUNDLECTL:-}" ]; then
    $BUNDLECTL "$@"
  else
    mkdir -p "$OUT" "$DRIVERS_OUT" "$CMDLINKS_OUT"
    docker run --rm --network host -v "$OUT:/bundle:ro" -v "$DRIVERS_OUT:/drivers:ro" -v "$CMDLINKS_OUT:/cmdlinks:ro" -v "$(dirname "$COSIGN_KEY"):/keys:ro" \
      -v "$(dirname "$DRIVER_KEY"):/driver-keys:ro" -v "$TRUST_DIR:/trust:ro" iiot/bundlectl:dev "$@"
  fi
}

have_bundlectl() { docker image inspect iiot/bundlectl:dev >/dev/null 2>&1 || [ -n "${BUNDLECTL:-}" ]; }

drivers() {
  log "drivers: 공식 수집 드라이버 팩 서명·게시 ($DRIVERS, 키 $(basename "$DRIVER_KEY"), 태그 {version}·$RING)"
  [ -d "$DRIVERS_OUT/opcua" ] || { echo "$DRIVERS_OUT missing: run the build step first" >&2; exit 1; }
  if ! have_bundlectl; then
    echo "iiot/bundlectl:dev not found (스펙 02 시험 키트가 제공). 드라이버 팩은 $DRIVERS_OUT 에 있다" >&2
    exit 3
  fi
  # 인자 없이 부르면 사용법을 찍고 0이 아닌 코드로 끝난다. pipefail 때문에 출력을 먼저 받아 검사한다
  usage_text="$(bundlectl 2>&1 || true)"
  if ! grep -q "push-driver" <<<"$usage_text"; then
    echo "bundlectl has no push-driver yet (P2 B05). 드라이버 팩은 $DRIVERS_OUT 에 있다" >&2
    exit 3
  fi
  key="/driver-keys/$(basename "$DRIVER_KEY")"
  pub="/trust/$(basename "${DRIVER_KEY%.key}").pub"
  [ -n "${BUNDLECTL:-}" ] && { key="$DRIVER_KEY"; pub="$TRUST_DIR/$(basename "${DRIVER_KEY%.key}").pub"; }
  for d in $DRIVERS; do
    file="/drivers/$d/driver.tar.gz"
    [ -n "${BUNDLECTL:-}" ] && file="$DRIVERS_OUT/$d/driver.tar.gz"
    # INTERFACES §1.1: 버전 태그(불변) + ring 태그(이동). 저장소 iiot/edge-driver/{name}
    bundlectl push-driver --file "$file" --registry "$REGISTRY" --key "$key" --ring "$RING" $(plain_flag)
    ver="$(sed -n 's/^version: *//p' "$DRIVERS_OUT/$d/pack/driver.yaml" | tr -d '"')"
    bundlectl verify-driver --ref "$REGISTRY/iiot/edge-driver/$d:$ver" --pub "$pub" --host-ver "$HOST_VERSION" $(plain_flag)
    log "  published $REGISTRY/iiot/edge-driver/$d:$ver (+$RING)"
  done
}

cmdlinks() {
  log "cmdlinks: 공식 명령 링크 팩 서명·게시 ($CMDLINKS, 키 $(basename "$DRIVER_KEY") (D-7), 태그 {version}·$RING)"
  [ -d "$CMDLINKS_OUT/opcua" ] || { echo "$CMDLINKS_OUT missing: run the build step first" >&2; exit 1; }
  if ! have_bundlectl; then
    echo "iiot/bundlectl:dev not found (스펙 02 시험 키트가 제공). 명령 링크 팩은 $CMDLINKS_OUT 에 있다" >&2
    exit 3
  fi
  usage_text="$(bundlectl 2>&1 || true)"
  if ! grep -q "push-cmdlink" <<<"$usage_text"; then
    echo "bundlectl has no push-cmdlink yet (P2 B16-4). 명령 링크 팩은 $CMDLINKS_OUT 에 있다" >&2
    exit 3
  fi
  key="/driver-keys/$(basename "$DRIVER_KEY")"
  pub="/trust/$(basename "${DRIVER_KEY%.key}").pub"
  [ -n "${BUNDLECTL:-}" ] && { key="$DRIVER_KEY"; pub="$TRUST_DIR/$(basename "${DRIVER_KEY%.key}").pub"; }
  for l in $CMDLINKS; do
    file="/cmdlinks/$l/cmdlink.tar.gz"
    [ -n "${BUNDLECTL:-}" ] && file="$CMDLINKS_OUT/$l/cmdlink.tar.gz"
    # INTERFACES-v2.3 §3: 저장소 iiot/edge-cmdlink/{name}, 버전 태그(불변) + ring 태그(이동). 게시 때 review.reviewers ≥ 2·스키마 검사
    bundlectl push-cmdlink --file "$file" --registry "$REGISTRY" --key "$key" --ring "$RING" $(plain_flag)
    ver="$(sed -n 's/^version: *//p' "$CMDLINKS_OUT/$l/pack/cmdlink.yaml" | tr -d '"')"
    bundlectl verify-cmdlink --ref "$REGISTRY/iiot/edge-cmdlink/$l:$ver" --pub "$pub" --cmd-ver "$CMD_VERSION" $(plain_flag)
    log "  published $REGISTRY/iiot/edge-cmdlink/$l:$ver (+$RING)"
  done
}

assemble() {
  log "assemble: $OUT"
  [ -s "$SPEC/out/digests.env" ] || { echo "out/digests.env missing: run the push step first" >&2; exit 1; }
  rm -rf "$OUT"
  mkdir -p "$OUT/config" "$OUT/trust"
  cp "$SPEC/bundle/bundle.yaml" "$OUT/bundle.yaml"
  cp -r "$SPEC/bundle/config/." "$OUT/config/"
  rm -f "$OUT/config/README.md"
  cp "$SPEC/bundle/compose.yaml" "$OUT/compose.yaml"
  while IFS='=' read -r img digest; do
    sed -i "s#/iiot/$img@sha256:[0-9a-f]\{64\}#/iiot/$img@sha256:$digest#g" "$OUT/compose.yaml" "$OUT/bundle.yaml"
  done < "$SPEC/out/digests.env"
  # 명령 서명 공개키·드라이버 서명 공개키: 각각 현재 + 다음, 최대 2개 (스펙 00 §8.1, INTERFACES §1.1)
  n=0
  for k in $(ls "$TRUST_DIR"/cmd-sign-*.pub 2>/dev/null | sort | tail -2); do cp "$k" "$OUT/trust/"; n=$((n + 1)); done
  [ "$n" -ge 1 ] || { echo "no cmd-sign-*.pub in $TRUST_DIR" >&2; exit 1; }
  n=0
  for k in $(ls "$TRUST_DIR"/driver-sign-*.pub 2>/dev/null | sort | tail -2); do cp "$k" "$OUT/trust/"; n=$((n + 1)); done
  [ "$n" -ge 1 ] || { echo "no driver-sign-*.pub in $TRUST_DIR (shared/dev-pki/dev-ca.sh)" >&2; exit 1; }
  # compose.dev.yaml은 번들에 넣지 않는다 (MUST)
  if find "$OUT" -name 'compose.dev.yaml' | grep -q .; then echo "compose.dev.yaml must not be in the bundle" >&2; exit 1; fi
  # 로컬 버스 계정 파일은 번들에 넣지 않는다 (MUST, 점검 A-02 / S3-41). 비밀번호는 C15가 엣지마다 만든다
  if find "$OUT" \( -name 'credentials' -o -path '*/config/localbus*' \) | grep -q .; then
    echo "local bus account files (credentials) must not be in the bundle" >&2; exit 1
  fi
  (cd "$OUT" && find . -type f | sort)
}

check() {
  log "check: R1–R13, 스펙 03 §2 표, bundle.yaml 3.1.0 형식(minAgentVer ≥ 2.1.0), 수집 드라이버 서비스 템플릿, 명령 링크 덧씌움 템플릿, 로컬 버스 계정 마운트(S4)·번들에 credentials 없음(D1)"
  docker run --rm -v "$OUT:/bundle:ro" iiot/edge-testkit:dev policy-check --compose /bundle/compose.yaml \
    --bundle /bundle/bundle.yaml --template /bundle/config/driver-service.tmpl.yaml \
    --cmd-template /bundle/config/cmd-links.tmpl.yaml --dir /bundle --final
  if have_bundlectl; then
    bundlectl policy --compose /bundle/compose.yaml
  else
    log "  iiot/bundlectl:dev 없음: bundlectl policy는 건너뛴다 (같은 R1–R13을 위에서 Java BundlePolicy로 검사했다)"
  fi
}

publish() {
  log "publish: 서명해서 $REGISTRY/iiot/edge-bundle 에 올리고 $RING 태그를 옮긴다"
  if ! have_bundlectl; then
    echo "iiot/bundlectl:dev not found (스펙 02 시험 키트가 제공). 조립·검사까지는 끝났다: $OUT" >&2
    exit 3
  fi
  key="/keys/$(basename "$COSIGN_KEY")"
  # 버전 태그로 한 번, 링 태그로 한 번 올린다. 링 태그를 다시 올리는 것이 "태그를 옮기는" 것이다
  bundlectl push-bundle --dir /bundle --ref "$REGISTRY/iiot/edge-bundle:v$VERSION" --key "$key" $(plain_flag)
  bundlectl push-bundle --dir /bundle --ref "$REGISTRY/iiot/edge-bundle:$RING" --key "$key" $(plain_flag)
  bundlectl verify --ref "$REGISTRY/iiot/edge-bundle:$RING" --pub "/keys/cosign.pub" $(plain_flag)
  log "published $REGISTRY/iiot/edge-bundle:$RING (v$VERSION)"
}

mkdir -p "$SPEC/out"
steps=("$@")
[ ${#steps[@]} -eq 0 ] && steps=(build push drivers cmdlinks assemble check publish)
for s in "${steps[@]}"; do
  case "$s" in
    build | push | drivers | cmdlinks | assemble | check | publish) "$s" ;;
    *) echo "unknown step $s (build push drivers cmdlinks assemble check publish)" >&2; exit 2 ;;
  esac
done
