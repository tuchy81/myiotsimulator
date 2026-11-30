#!/usr/bin/env bash
# 전체를 내린다. -v 를 주면 볼륨(Kafka 데이터, 저널, 콘솔 DB)까지 지운다.
set -uo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$HERE/.." && pwd)"
V=(); [[ "${1:-}" == "-v" ]] && V=(-v)
IT_NETWORK=iiot-it docker compose -f "$ROOT/l4-it/hub-stubs/deploy/compose.yaml" down "${V[@]}"
docker network disconnect iiot-edge_edge-uplink "$(docker compose -p iiot-site ps -q site-broker 2>/dev/null)" 2>/dev/null
docker compose --env-file "$HERE/edge.env" -f "$ROOT/l2-edge/containers/spec03-edge-runtime/bundle/compose.yaml" \
  -f "$ROOT/l2-edge/containers/spec03-edge-runtime/dev/compose.dev.yaml" -f "$HERE/edge.override.yaml" down "${V[@]}"
docker network disconnect iiot-it "$(docker compose -p iiot-site ps -q bridge 2>/dev/null)" 2>/dev/null
"$ROOT/l35-dmz/spec04-site-stack/install/iiot-site" down "${V[@]}"
"$ROOT/l4-it/spec05-kafka-area/install/iiot-kafka" down "${V[@]}"
