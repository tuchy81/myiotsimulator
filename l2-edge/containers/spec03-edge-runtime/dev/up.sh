#!/bin/bash
# 개발 모드 실행 도우미. 사용: dev/up.sh up -d | down -v | ps | logs -f uplink ...
# 환경 파일은 DEV_ENV_FILE(기본 dev/.env.example)이다. 스택을 올리는 시험은 규약대로 flock 안에서 돌린다.
set -euo pipefail
cd "$(dirname "$0")/.."
exec docker compose --env-file "${DEV_ENV_FILE:-dev/.env.example}" -f bundle/compose.yaml -f dev/compose.dev.yaml "$@"
