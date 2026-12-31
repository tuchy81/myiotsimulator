#!/bin/bash
# 개발 모드 실행 도우미. 사용: dev/up.sh up -d | down -v | ps | logs -f uplink ...
# 환경 파일은 DEV_ENV_FILE(기본 dev/.env.example)이다. 스택을 올리는 시험은 규약대로 flock 안에서 돌린다.
# 수집 서비스는 collector-host 이미지에 풀린 드라이버 팩(out/drivers/{name}/pack)을 붙여 돈다 (B05). 팩이 없으면
# bundle/ci/build-bundle.sh build 로 먼저 만든다. 명령 링크 팩(out/cmdlinks/{name}/pack, DEV_CMD_LINKS)도 같다 (B16-4).
set -euo pipefail
cd "$(dirname "$0")/.."
ENV_FILE="${DEV_ENV_FILE:-dev/.env.example}"
drivers_dir="$(sed -n 's/^DEV_DRIVERS_DIR=//p' "$ENV_FILE" | tail -1)"
drivers_dir="${DEV_DRIVERS_DIR:-${drivers_dir:-../out/drivers}}"
case "$drivers_dir" in /*) abs="$drivers_dir" ;; *) abs="bundle/$drivers_dir" ;; esac
profiles="${COMPOSE_PROFILES:-$(sed -n 's/^COMPOSE_PROFILES=//p' "$ENV_FILE" | tail -1)}"
if [ "${1:-}" = "up" ]; then
  for p in $(echo "$profiles" | tr ',' ' '); do
    case "$p" in conn-*)
      d="${p#conn-}"
      if [ ! -f "$abs/$d/pack/driver.yaml" ]; then
        echo "[dev] driver pack $d not found in $abs/$d/pack — run: bundle/ci/build-bundle.sh build" >&2
        exit 1
      fi ;;
    esac
  done
  links="${DEV_CMD_LINKS:-$(sed -n 's/^DEV_CMD_LINKS=//p' "$ENV_FILE" | tail -1)}"
  links_dir="${DEV_CMDLINKS_DIR:-$(sed -n 's/^DEV_CMDLINKS_DIR=//p' "$ENV_FILE" | tail -1)}"
  links_dir="${links_dir:-../out/cmdlinks}"
  case "$links_dir" in /*) labs="$links_dir" ;; *) labs="bundle/$links_dir" ;; esac
  for l in $(echo "$links" | tr ',' ' '); do
    if [ ! -f "$labs/$l/pack/cmdlink.yaml" ]; then
      echo "[dev] command link pack $l not found in $labs/$l/pack — run: bundle/ci/build-bundle.sh build" >&2
      exit 1
    fi
  done
fi
exec docker compose --env-file "$ENV_FILE" -f bundle/compose.yaml -f dev/compose.dev.yaml "$@"
