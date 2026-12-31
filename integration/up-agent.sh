#!/usr/bin/env bash
# 엣지를 C15 배포 에이전트로 올린다 (아키텍처 §13.3 통합 순서 4): 등록 명령 1회 → 인증서 발급 → 번들 2종 적용 → ONLINE.
#   integration/up.sh 로 Kafka·DMZ가 올라와 있어야 한다. 직접 실행한 엣지 런타임(iiot-edge)은 내리고 대신 올린다.
#   integration/up-agent.sh
# 엣지 PC는 Docker-in-Docker 컨테이너(iiot/edge-host:dev, privileged, 개발 전용)로 흉내 낸다.
set -euo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$HERE/.." && pwd)"
RUN="$HERE/.run"; mkdir -p "$RUN"
EDGE=WELD-EDGE-012
step() { printf '\n== %s\n' "$*"; }
site() { docker compose -p iiot-site ps -q "$1"; }

step "1/6 직접 실행한 엣지 런타임 내리기"
docker network disconnect iiot-edge_edge-uplink "$(site site-broker)" 2>/dev/null || true
docker compose --env-file "$HERE/edge.env" -f "$ROOT/l2-edge/containers/spec03-edge-runtime/bundle/compose.yaml" \
  -f "$ROOT/l2-edge/containers/spec03-edge-runtime/dev/compose.dev.yaml" -f "$HERE/edge.override.yaml" down -v 2>&1 | tail -1

step "2/6 망 만들기: 설비 대역(edge-ot), 엣지 ↔ DMZ(F1·F3·F11)"
docker network inspect edge-ot >/dev/null 2>&1 || docker network create --subnet 10.210.5.0/24 edge-ot >/dev/null
docker network inspect iiot-edge-dmz >/dev/null 2>&1 || docker network create --subnet 10.210.6.0/24 iiot-edge-dmz >/dev/null
docker network connect --alias mqtt.p03.local   iiot-edge-dmz "$(site site-broker)" 2>/dev/null || true
docker network connect --alias est.p03.local    iiot-edge-dmz "$(site est-proxy)"   2>/dev/null || true
docker network connect --alias harbor.p03.local iiot-edge-dmz "$(site registry)"    2>/dev/null || true
EDGE_OT_EXTERNAL=true SIM_OPCUA_HOSTS=plc-sim,10.210.5.10 docker compose -f "$ROOT/l1-equipment/spec01-equipment-simulator/deploy/compose.yaml" up -d 2>&1 | tail -1
# 엣지 설정이 가리킬 고정 주소를 준다 (중첩 Docker의 컨테이너는 바깥 망의 이름을 풀지 못한다)
sim="$(docker compose -p iiot-sim ps -q simulator)"
if [[ "$(docker inspect -f '{{(index .NetworkSettings.Networks "edge-ot").IPAddress}}' "$sim")" != 10.210.5.10 ]]; then
  docker network disconnect edge-ot "$sim"
  docker network connect --ip 10.210.5.10 --alias plc-sim edge-ot "$sim"
fi

step "3/6 공통 배포 번들 게시 (스펙 03 CI → 레지스트리, ring-25)"
( cd "$ROOT/l2-edge/containers/spec03-edge-runtime" && REGISTRY=localhost:5000 RING=ring-25 bundle/ci/build-bundle.sh build push drivers assemble check publish ) 2>&1 | tail -4

step "4/6 사이트 콘솔: 엣지 설정 저장·게시, 등록 토큰 발급"
jar="$RUN/site.jar"; api=http://localhost:3001/api
curl -fsS -c "$jar" -H 'Content-Type: application/json' -d '{"username":"admin","password":"admin"}' $api/auth/login >/dev/null
curl -sS -b "$jar" -H 'Content-Type: application/json' -d "{\"edgeNodeId\":\"$EDGE\",\"ring\":\"ring-25\",\"org\":\"용접기술부\"}" -o /dev/null $api/edges || true
python3 -c 'import json,sys; print(json.dumps({"yaml": open(sys.argv[1]).read()}))' "$HERE/edge-config.yaml" > "$RUN/config-body.json"
curl -fsS -b "$jar" -X PUT -H 'Content-Type: application/json' --data-binary @"$RUN/config-body.json" $api/edges/$EDGE/config -o /dev/null
curl -fsS -b "$jar" -X POST $api/edges/$EDGE/config/publish | head -c 300; echo
TOKEN="$(curl -fsS -b "$jar" -X POST $api/edges/$EDGE/tokens | python3 -c 'import json,sys; print(json.load(sys.stdin)["token"])')"

step "5/6 엣지 호스트 기동과 등록 (iiot-agent enroll)"
docker rm -f iiot-edge-host >/dev/null 2>&1 || true
docker run -d --name iiot-edge-host --hostname edge-host --privileged --memory 2g \
  --network iiot-edge-dmz -v "$ROOT/shared/dev-pki/out/trust:/trust-src:ro" \
  -e IIOT_REGISTRY=harbor.p03.local:5000 -e IIOT_REGISTRY_PLAIN_HTTP=true -e IIOT_RA=https://est.p03.local:8443 \
  -e IIOT_EDGE_ID=$EDGE -e IIOT_HEALTH_GATE="${IIOT_HEALTH_GATE:-240s}" iiot/edge-host:dev >/dev/null
docker network connect edge-ot iiot-edge-host
until docker exec iiot-edge-host docker info >/dev/null 2>&1; do sleep 2; done
docker exec iiot-edge-host sh -c 'mkdir -p /etc/iiot/local && echo enabled > /etc/iiot/local/cmd-switch'
set +e
echo "$TOKEN" | docker exec -i iiot-edge-host iiot-agent enroll --dev --edge $EDGE \
  --registry harbor.p03.local:5000 --ra https://est.p03.local:8443 --plain-http
echo "enroll 종료 코드: $?"
set -e

step "6/6 상태"
docker exec iiot-edge-host iiot-agent status || true
docker exec iiot-edge-host docker ps --format '{{.Names}}\t{{.Status}}'
