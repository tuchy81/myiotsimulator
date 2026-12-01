#!/usr/bin/env bash
# 통합 스택의 흐름을 한 번 훑어본다 (아키텍처 §4.1 상향 1–9단계의 자리, §4.2 하향).
#   integration/check.sh [--cmd]     --cmd: 서명한 시험 명령을 Kafka에 넣고 ACK까지 본다
set -uo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT="$(cd "$HERE/.." && pwd)"
RUN="$HERE/.run"; mkdir -p "$RUN"
ok=0; bad=0
pass() { echo "  통과  $*"; ok=$((ok+1)); }
fail() { echo "  실패  $*"; bad=$((bad+1)); }
js() { python3 -c "import json,sys; d=json.load(sys.stdin); print($1)" 2>/dev/null; }

echo "1. 설비 시뮬레이터"
v=$(curl -fs localhost:8090/api/plcs | js 'len(d)') && pass "가상 PLC $v대" || fail "시뮬레이터 API (8090)"

echo "2. DMZ: 브리지와 엣지"
sj="$RUN/site.jar"
curl -fs -c "$sj" -H 'Content-Type: application/json' -d '{"username":"admin","password":"admin"}' localhost:3001/api/auth/login >/dev/null
e=$(curl -fs -b "$sj" localhost:3001/api/edges | js '[(x["edgeNodeId"],x["online"],x["journalState"]) for x in d if x["edgeNodeId"]=="WELD-EDGE-012"][0]')
[[ "$e" == *True* ]] && pass "엣지 온라인: $e" || fail "엣지 상태: ${e:-조회 실패}"
b=$(curl -fs -b "$sj" localhost:3001/api/bridge/status | js '("STATE online" if d["state"]["online"] else "STATE offline", "MQTT", d["mqtt"]["connected"], "Kafka", d["kafka"]["connected"], d["kafka"]["auth"])')
[[ "$b" == *"STATE online"* ]] && pass "브리지: $b" || fail "브리지 상태 조회"

echo "3. Kafka: 사이트 수신"
kj="$RUN/k.jar"
curl -fs -c "$kj" -H 'Content-Type: application/json' -d '{"username":"admin","password":"admin"}' localhost:3002/api/auth/login >/dev/null
s=$(curl -fs -b "$kj" localhost:3002/api/sites | js '[(x["site"],x["statusLabel"],x["rawRecords"]) for x in d][0]')
[[ "$s" == *"수신 중"* ]] && pass "사이트: $s" || fail "사이트 상태: ${s:-조회 실패}"
d=$(curl -fs -b "$kj" localhost:3002/api/catalog/diff | js 'd["driftCount"]')
[[ "$d" == 0 ]] && pass "카탈로그 차이 0건" || fail "카탈로그 차이: ${d:-조회 실패}"

echo "4. 허브 stub: 표준화, UNS, AAS"
o=$(curl -fs localhost:3003/api/overview | js '(d["rawConsumed"], d["stdProduced"], d["unmappedProduced"])')
[[ -n "$o" ]] && pass "raw 수신, std 발행, 미매핑: $o" || fail "허브 stub (3003)"
u=$(curl -fs localhost:3003/api/uns | js '{k.split("/")[-1]: (round(v["value"], 2) if isinstance(v["value"], (int, float)) else v["value"]) for k, v in d.items()}')
[[ "$u" == *current* ]] && pass "UNS 현재값: $u" || fail "UNS 값 없음"
a=$(curl -fs localhost:3003/api/aas/shells | js '[x["id"] for x in d["result"]]')
[[ "$a" == *AST-000731* ]] && pass "AAS Shell: $a" || fail "AAS Shell 없음"

if [[ "${1:-}" == "--cmd" ]]; then
  echo "5. 하향 명령: Kafka → 브리지 → 엣지 C04 → PLC → ACK"
  sp=$(( 200 + RANDOM % 100 ))
  "$ROOT/l4-it/spec05-kafka-area/install/iiot-kafka" testkit cmd-pub --dev --site HHI-D01-P03 --edge WELD-EDGE-012 --device PLC-03 \
    --tag weld/current_sp --value "$sp.0" --value-type Float 2>/dev/null | grep -o 'commandId=[0-9a-f-]*' > "$RUN/cmd.id"
  id=$(cut -d= -f2 "$RUN/cmd.id")
  st=""
  for i in $(seq 1 15); do
    st=$(curl -fs -b "$kj" "localhost:3002/api/records?topic=iiot.cmd.result&limit=20" | js "[r['value']['stage'] for r in d['records'] if r['key']=='$id']")
    [[ "$st" == *VERIFIED* || "$st" == *REJECTED* || "$st" == *EXPIRED* ]] && break; sleep 1
  done
  [[ "$st" == *VERIFIED* ]] && pass "명령 $id (설정값 $sp A): $st" || fail "명령 $id: ${st:-ACK 없음}"
fi

echo; echo "결과: 통과 $ok, 실패 $bad"; [[ $bad -eq 0 ]]
