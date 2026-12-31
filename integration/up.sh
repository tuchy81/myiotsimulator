#!/usr/bin/env bash
# 전체 구간을 Docker Compose로 한 번에 올린다: 설비 시뮬레이터 → 엣지 런타임 → DMZ 사이트 스택 → Kafka → 허브 stub.
#   integration/up.sh [--no-build]
#   환경변수: IIOT_BRIDGE_INSTANCES=2 (B03 브리지 이중화), IIOT_HUB_SERVICES=0 (B09 허브 서비스를 띄우지 않고 stub만)
# 각 파트의 설치 도구를 순서대로 부르고, 파트 사이의 망을 이어 준다 (아키텍처 §13.3 통합 순서 1–3, 5).
# 엣지 런타임은 C15 없이 개발 모드로 직접 올린다. C15(배포 에이전트) 경로는 integration/README.md 의 "C15로 올리기" 참고.
set -euo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$HERE/.." && pwd)"
RUN="$HERE/.run"
SITE=HHI-D01-P03
EDGE=WELD-EDGE-012
BUILD=(); EDGE_BUILD=(--build)
if [[ "${1:-}" == "--no-build" ]]; then BUILD=(--no-build); EDGE_BUILD=(); fi
BRIDGE_INSTANCES="${IIOT_BRIDGE_INSTANCES:-1}"
HUB_SERVICES="${IIOT_HUB_SERVICES:-1}"
mkdir -p "$RUN"
step() { printf '\n== %s\n' "$*"; }

step "1/6 개발 PKI"
docker compose -f "$ROOT/shared/dev-pki/compose.yaml" run --rm --build pki-init | tail -1

step "2/6 사업부 Kafka 영역 (스펙 05): 설치, 카탈로그 적용, 사이트 온보딩"
"$ROOT/l4-it/spec05-kafka-area/install/iiot-kafka" install -f "$ROOT/l4-it/spec05-kafka-area/install/kafka-area.yaml" --apply "${BUILD[@]}"
"$ROOT/l4-it/spec05-kafka-area/install/iiot-kafka" onboard "$SITE" -o "$RUN/bridge-conn.json"
echo "접속 패키지: $RUN/bridge-conn.json"

step "3/6 DMZ 사이트 스택 (스펙 04)"
# 콘솔이 한도 변경을 이 파일에 먼저 적는다 (스펙 04 v1.1 §4.4). 이미 있으면 덮어쓰지 않는다.
[[ -f "$RUN/site.yaml" ]] || sed -e "s#__RUN_DIR__#$RUN#" -e "s#__BRIDGE_INSTANCES__#$BRIDGE_INSTANCES#" "$HERE/site.yaml" > "$RUN/site.yaml"
"$ROOT/l35-dmz/spec04-site-stack/install/iiot-site" install -f "$RUN/site.yaml" --dev "${BUILD[@]}"
# F4: 브리지만 IT망(Kafka)에 붙인다
for svc in bridge bridge-b; do
  b="$(docker compose -p iiot-site ps -q "$svc" 2>/dev/null)"
  [[ -n "$b" ]] && docker network connect iiot-it "$b" 2>/dev/null || true
done

step "4/6 설비 시뮬레이터 (스펙 01) + 엣지 런타임 (스펙 03, 개발 모드)"
if [[ ${#EDGE_BUILD[@]} -gt 0 ]]; then
  docker build -q -f "$ROOT/l1-equipment/spec01-equipment-simulator/Dockerfile" -t iiot/equipment-simulator:dev "$ROOT"
fi
edge=(docker compose --env-file "$HERE/edge.env" -f "$ROOT/l2-edge/containers/spec03-edge-runtime/bundle/compose.yaml"
      -f "$ROOT/l2-edge/containers/spec03-edge-runtime/dev/compose.dev.yaml" -f "$HERE/edge.override.yaml")
"${edge[@]}" up -d "${EDGE_BUILD[@]}"
# F1: 사이트 브로커를 엣지의 업링크 망에 접속 주소 이름으로 붙인다 (서버 인증서 SAN = mqtt.p03.local)
broker="$(docker compose -p iiot-site ps -q site-broker)"
docker network connect --alias mqtt.p03.local iiot-edge_edge-uplink "$broker" 2>/dev/null || true
mkdir -p "$ROOT/l2-edge/containers/spec03-edge-runtime/dev/local"
[[ -f "$ROOT/l2-edge/containers/spec03-edge-runtime/dev/local/cmd-switch" ]] || echo enabled > "$ROOT/l2-edge/containers/spec03-edge-runtime/dev/local/cmd-switch"

step "5/6 허브: 서비스 C09·C11·C12·C13·C14 (B09) + stub (UNS·AAS 자리)"
if [[ "$HUB_SERVICES" == 1 ]]; then
  IT_NETWORK=iiot-it docker compose -f "$ROOT/l4-it/hub-services/deploy/compose.yaml" up -d --wait "${EDGE_BUILD[@]}"
  # stub 의 C09·C14 는 끄고, UNS·AAS 참조는 C13 에서 읽는다
  STUB_HUB_SERVICES=true STUB_C13_URL=http://c13-registry:8080 IT_NETWORK=iiot-it \
    docker compose -f "$ROOT/l4-it/hub-stubs/deploy/compose.yaml" up -d "${EDGE_BUILD[@]}"
else
  IT_NETWORK=iiot-it docker compose -f "$ROOT/l4-it/hub-stubs/deploy/compose.yaml" up -d "${EDGE_BUILD[@]}"
fi

step "6/6 사이트 콘솔에 엣지 등록 (간이 레지스트리)"
jar="$RUN/site.jar"
for i in $(seq 1 30); do curl -fs -o /dev/null http://localhost:3001/api/auth/me -c "$jar" && break || sleep 2; done
curl -fsS -c "$jar" -H 'Content-Type: application/json' -d '{"username":"admin","password":"admin"}' http://localhost:3001/api/auth/login >/dev/null || true
curl -sS -b "$jar" -H 'Content-Type: application/json' -d "{\"edgeNodeId\":\"$EDGE\",\"ring\":\"ring-25\",\"org\":\"용접기술부\"}" \
  -o /dev/null -w '엣지 등록 HTTP %{http_code} (400·409는 이미 등록됨)\n' http://localhost:3001/api/edges || true

cat <<MSG

올라왔습니다. 화면:
  설비 시뮬레이터   http://localhost:8090
  사이트 콘솔       http://localhost:3001   (admin/admin, operator/operator, viewer/viewer)
  Kafka 콘솔        http://localhost:3002   (같은 계정)
  허브 stub         http://localhost:3003   (UNS·AAS 자리)
  허브 서비스       C13 :3004 · C09 :3005 · C11 :3006 · C12 :3007 · C14 :3008  (IIOT_HUB_SERVICES=1)
  EMQX 대시보드     http://localhost:18083  (개발용)
흐름 확인: integration/check.sh      내리기: integration/down.sh [-v]
C15 로 엣지 쌍 띄우기 (B15): integration/edges.sh up WELD-EDGE-013   (먼저 edges.sh stop-direct 권장, 8GB PC는 1쌍)
MSG
