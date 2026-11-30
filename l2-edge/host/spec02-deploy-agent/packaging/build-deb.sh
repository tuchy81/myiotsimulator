#!/usr/bin/env bash
# iiot-agent deb 패키지를 만든다 (운영 빌드: -tags prod, --dev 실행 거부).
# 결과: packaging/pkg/iiot-agent_<버전>_amd64.deb
# 사용: flock /tmp/iiot-docker.lock packaging/build-deb.sh [버전]
set -euo pipefail
HERE=$(cd "$(dirname "$0")" && pwd)
ROOT=$(cd "$HERE/../../../.." && pwd)
VERSION=${1:-1.0.0}
mkdir -p "$HERE/pkg"
docker build -f "$ROOT/l2-edge/host/spec02-deploy-agent/Dockerfile" --target deb-export \
  --build-arg VERSION="$VERSION" --output "type=local,dest=$HERE/pkg" "$ROOT"
ls -l "$HERE/pkg"
