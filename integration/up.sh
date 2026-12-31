#!/usr/bin/env bash
# 전체 구간을 Docker Compose로 한 번에 올린다: 설비 시뮬레이터 → 엣지 런타임 → DMZ 사이트 스택 → Kafka → 허브 서비스(C09·C11–C14) + stub(UNS·AAS 자리).
#   integration/up.sh [--no-build]
#   환경변수: IIOT_BRIDGE_INSTANCES=1|2 (B03 브리지 이중화. 다시 실행하면 .run/site.yaml 의 bridge.instances 만 이 값으로 맞춘다),
#             IIOT_HUB_SERVICES=0 (B09 허브 서비스를 띄우지 않고 stub만)
# 각 파트의 설치 도구를 순서대로 부르고, 파트 사이의 망을 이어 준다 (구현 사양서 §9.1 "up.sh 6단계", 아키텍처 §14 이행 순서의 통합 순서 1–3).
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
# 콘솔이 한도 변경을 이 파일에 먼저 적는다 (스펙 04 v1.1 §4.4). 이미 있으면 덮어쓰지 않는다 — 콘솔이 바꾼 한도 값을 보존한다.
[[ "$BRIDGE_INSTANCES" =~ ^[12]$ ]] || { echo "IIOT_BRIDGE_INSTANCES 는 1 또는 2 여야 합니다: $BRIDGE_INSTANCES" >&2; exit 1; }
if [[ ! -f "$RUN/site.yaml" ]]; then
  sed -e "s#__RUN_DIR__#$RUN#" -e "s#__BRIDGE_INSTANCES__#$BRIDGE_INSTANCES#" "$HERE/site.yaml" > "$RUN/site.yaml"
else
  # 이미 있는 파일은 bridge.instances 한 줄만 매번 맞춘다 (점검 B-15: 예전에는 다시 실행하면 IIOT_BRIDGE_INSTANCES 가 무시됐다).
  # bridge: 블록 안의 "instances:" 줄의 값만 바꾸고 줄 끝 주석과 나머지 줄은 그대로 둔다. 줄이 없으면 bridge: 바로 아래에 넣는다.
  # 파일을 새로 만들지 않고 그 자리에 쓴다 (콘솔 컨테이너가 이 파일을 마운트하고 있다).
  python3 - "$RUN/site.yaml" "$BRIDGE_INSTANCES" <<'PYEOF'
import re, sys
path, n = sys.argv[1], sys.argv[2]
with open(path, encoding="utf-8") as f:
    lines = f.read().split("\n")
start = next((i for i, l in enumerate(lines) if re.match(r"^bridge:\s*(#.*)?$", l)), None)
if start is None:
    sys.exit(f"{path}: bridge: 블록이 없습니다")
end = next((i for i in range(start + 1, len(lines)) if re.match(r"^[^\s#]", lines[i])), len(lines))
changed = None
for i in range(start + 1, end):
    m = re.match(r"^(\s+instances:\s*)([^\s#]+)(.*)$", lines[i])
    if m:
        if m.group(2) != n:
            lines[i] = m.group(1) + n + m.group(3)
            changed = f"bridge.instances: {m.group(2)} → {n}"
        break
else:
    lines.insert(start + 1, f"  instances: {n}")
    changed = f"bridge.instances: {n} 추가"
if changed:
    with open(path, "r+", encoding="utf-8") as f:
        f.seek(0)
        f.write("\n".join(lines))
        f.truncate()
    print(f"{changed} ({path})")
PYEOF
fi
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
# 콘솔 API의 헬스 엔드포인트(컨테이너 안 :8080/actuator/health)가 200을 줄 때까지 기다린다 (최대 120초).
# 예전에 보던 /api/auth/me 는 로그인 전에는 늘 401이라 준비돼 있어도 60초를 다 채웠다 (점검 B-16).
for i in $(seq 1 60); do
  docker compose -p iiot-site exec -T console-api curl -fs -o /dev/null http://localhost:8080/actuator/health 2>/dev/null && break || sleep 2
done
# 로그인은 화면(nginx :3001)을 거친다. nginx가 막 떴을 수 있어 몇 번 다시 해 본다
for i in $(seq 1 10); do
  curl -fsS -c "$jar" -H 'Content-Type: application/json' -d '{"username":"admin","password":"admin"}' http://localhost:3001/api/auth/login >/dev/null 2>&1 && break || sleep 1
done
curl -sS -b "$jar" -H 'Content-Type: application/json' -d "{\"edgeNodeId\":\"$EDGE\",\"ring\":\"ring-25\",\"org\":\"용접기술부\"}" \
  -o /dev/null -w '엣지 등록 HTTP %{http_code} (200 등록, 409 이미 등록됨)\n' http://localhost:3001/api/edges || true

cat <<MSG

올라왔습니다. 화면:
  설비 시뮬레이터   http://localhost:8090
  사이트 콘솔       http://localhost:3001   (admin/admin, operator/operator, viewer/viewer)
  Kafka 콘솔        http://localhost:3002   (같은 계정)
  허브 stub         http://localhost:3003   (UNS·AAS 자리. IIOT_HUB_SERVICES=0 이면 C09·C14 자리까지)
  허브 서비스       C13 :3004 · C09 :3005 · C11 :3006 · C12 :3007 · C14 :3008  (IIOT_HUB_SERVICES=1)
  EMQX 대시보드     http://localhost:18083  (개발용)
흐름 확인: integration/check.sh      내리기: integration/down.sh [-v]
C15 로 엣지 쌍 띄우기 (B15): integration/edges.sh up WELD-EDGE-013   (먼저 edges.sh stop-direct 권장, 8GB PC는 1쌍)
MSG
