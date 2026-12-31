#!/usr/bin/env bash
# 전체를 내린다. -v 를 주면 볼륨(Kafka 데이터, 저널, 콘솔 DB)까지 지운다.
set -uo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$HERE/.." && pwd)"
V=(); [[ "${1:-}" == "-v" ]] && V=(-v)
IT_NETWORK=iiot-it docker compose -f "$ROOT/l4-it/hub-stubs/deploy/compose.yaml" down "${V[@]}"
IT_NETWORK=iiot-it docker compose -f "$ROOT/l4-it/hub-services/deploy/compose.yaml" down "${V[@]}"
# B15 엣지 쌍은 따로 내린다: integration/edges.sh ls / edges.sh down EDGE [-v]
docker network disconnect iiot-edge_edge-uplink "$(docker compose -p iiot-site ps -q site-broker 2>/dev/null)" 2>/dev/null
docker compose --env-file "$HERE/edge.env" -f "$ROOT/l2-edge/containers/spec03-edge-runtime/bundle/compose.yaml" \
  -f "$ROOT/l2-edge/containers/spec03-edge-runtime/dev/compose.dev.yaml" -f "$HERE/edge.override.yaml" down "${V[@]}"
for svc in bridge bridge-b; do
  docker network disconnect iiot-it "$(docker compose -p iiot-site ps -q "$svc" 2>/dev/null)" 2>/dev/null
done
"$ROOT/l35-dmz/spec04-site-stack/install/iiot-site" down "${V[@]}"
"$ROOT/l4-it/spec05-kafka-area/install/iiot-kafka" down "${V[@]}"
