#!/usr/bin/env bash
# S5-06 (아키텍처 F03) 브로커 1대 중단 시험 — 3노드 변형. 메모리가 2GB 이상 남아 있을 때만 돌린다.
#   flock /tmp/iiot-docker.lock bash install/test/failover-test.sh
# 올리기 → 생성기 실행 중 kafka-3 중단 → 발행 지속, 복제 부족·브로커 중단 표시 확인 → down -v
set -uo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
INSTALL="$HERE/.."
SITE="HHI-D01-P03"
TMP="$(mktemp -d)"
PASS=0; FAIL=0
dc() { (cd "$INSTALL/compose" && docker compose --env-file .env "$@"); }
ok()   { PASS=$((PASS+1)); echo "  [PASS] $*"; }
bad()  { FAIL=$((FAIL+1)); echo "  [FAIL] $*"; }
expect() { if [ "$2" = "$3" ]; then ok "$1 ($2)"; else bad "$1: 기대 $3, 실제 $2"; fi; }
call() {
  local role="$1" method="$2" path="$3" data="${4:-}" out
  out="$(dc exec -T kafka-console-api curl -s -b "/tmp/jar-$role" -c "/tmp/jar-$role" -X "$method" -H 'Content-Type: application/json' \
    ${data:+-d "$data"} -w '\n%{http_code}' "http://localhost:8080$path")"
  CODE="${out##*$'\n'}"; BODY="${out%$'\n'*}"
}
cleanup() { dc --profile tools down -v --remove-orphans >/dev/null 2>&1; "$INSTALL/iiot-kafka" render -f "$INSTALL/kafka-area.yaml" >/dev/null; rm -rf "$TMP"; }
trap cleanup EXIT

echo "=== 3노드 설치 ==="
"$INSTALL/iiot-kafka" render -f "$INSTALL/kafka-area.3node.yaml" || exit 1
dc up -d kafka-1 kafka-2 kafka-3 kafka-console-db kafka-console-api || { bad "compose up"; exit 1; }
for i in $(seq 1 60); do [ "$(dc ps --format '{{.Health}}' kafka-console-api 2>/dev/null)" = "healthy" ] && break; sleep 3; done
expect "kafka-console-api 상태" "$(dc ps --format '{{.Health}}' kafka-console-api)" "healthy"
call admin POST /api/auth/login '{"username":"admin","password":"admin"}'
call admin POST /api/install/apply
expect "카탈로그 적용" "$CODE" "200"
[ "$CODE" = "200" ] || echo "    $BODY" | cut -c1-400
echo "$BODY" | jq -r '.check.items[] | select(.group|startswith("클러스터")) | "    \(if .ok then "OK " else "NO " end) \(.title): \(.actual)"'
expect "설치 점검 MUST 실패 (RF=3, min.insync=2, 브로커 3, 컨트롤러 3)" "$(echo "$BODY" | jq -r '.check.mustFailed')" "0"
call admin POST /api/sites "{\"site\":\"$SITE\"}"
expect "사이트 온보딩" "$CODE" "200"
call admin GET "/api/topics/iiot.raw.$SITE"
expect "iiot.raw 복제 계수" "$(echo "$BODY" | jq -r '.partitions[0].replicas | length')" "3"

echo "=== 생성기 실행 중 kafka-3 중단 ==="
dc --profile tools run --rm -T kafka-testkit raw-gen --sites "$SITE" --edges 2 --tags 20 --period-ms 200 --duration-s 40 > "$TMP/gen.log" 2>&1 &
GEN=$!
sleep 12
dc stop -t 5 kafka-3 >/dev/null 2>&1
echo "    kafka-3 중단 ($(date +%T))"
sleep 20
call admin POST /api/alerts/evaluate
call admin GET /api/overview
echo "$BODY" | jq -c '.cluster | {brokers: (.brokers|length), expectedBrokers, brokersDown, underReplicatedPartitions, offlinePartitions}' | sed 's/^/    /'
expect "브로커 중단 표시" "$(echo "$BODY" | jq -r '.cluster.brokersDown')" "1"
if [ "$(echo "$BODY" | jq -r '.cluster.underReplicatedPartitions > 0')" = "true" ]; then ok "복제 부족 파티션 표시 ($(echo "$BODY" | jq -r '.cluster.underReplicatedPartitions')개)"; else bad "복제 부족 파티션이 0"; fi
expect "오프라인 파티션" "$(echo "$BODY" | jq -r '.cluster.offlinePartitions')" "0"
echo "$BODY" | jq -r '.alerts[] | "    경보 \(.rule): \(.message)"'
expect "경보 BROKER_DOWN" "$(echo "$BODY" | jq -r '[.alerts[] | select(.rule=="BROKER_DOWN")] | length')" "1"
echo "    (복제 부족 경보 UNDER_REPLICATED 는 5분 지속 조건이라 이 시험에서는 기다리지 않는다)"
wait $GEN
RC=$?
grep -E "raw-gen" "$TMP/gen.log" | tail -4 | sed 's/^/    /'
expect "브로커 1대 중단 중에도 발행 지속 (생성기 종료 코드, 유실 0)" "$RC" "0"
call admin GET "/api/records?topic=iiot.raw.$SITE&limit=1"
expect "중단 중 소비(레코드 조회) 지속" "$CODE $(echo "$BODY" | jq -r '.records | length')" "200 1"
docker stats --no-stream --format '    {{.Name}}  {{.MemUsage}}' $(dc ps -q) 2>/dev/null
echo; echo "결과: PASS $PASS, FAIL $FAIL"
[ "$FAIL" = "0" ]
