#!/usr/bin/env bash
# iiot-agent deb 패키지를 만든다 (운영 빌드: -tags prod, --dev 실행 거부).
# 결과: packaging/pkg/iiot-agent_<버전>_amd64.deb
# 사용: flock /tmp/iiot-docker.lock packaging/build-deb.sh [버전]
# 버전을 생략하면 코드의 버전 상수(internal/version/version.go 의 `var Version = "x.y.z"`)를 쓴다 (감사 B-01).
# 번들의 minAgentVer 보다 낮은 버전으로 만들면 엣지가 모든 번들을 거부하므로 보통은 생략한다.
set -euo pipefail
HERE=$(cd "$(dirname "$0")" && pwd)
ROOT=$(cd "$HERE/../../../.." && pwd)
VERSION=${1:-$(sed -n 's/^var Version = "\(.*\)"$/\1/p' "$HERE/../internal/version/version.go")}
[ -n "$VERSION" ] || { echo "internal/version/version.go 에서 버전을 읽지 못했다" >&2; exit 1; }
echo "iiot-agent deb 버전: $VERSION"
mkdir -p "$HERE/pkg"
docker build -f "$ROOT/l2-edge/host/spec02-deploy-agent/Dockerfile" --target deb-export \
  --build-arg VERSION="$VERSION" --output "type=local,dest=$HERE/pkg" "$ROOT"
ls -l "$HERE/pkg"
