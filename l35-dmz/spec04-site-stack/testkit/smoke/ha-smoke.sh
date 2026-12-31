#!/usr/bin/env bash
# 브리지 이중화(B03)·업링크 ack(B02) 스모크 시험. 올리기 → 확인 → 정리(띄운 서비스만 rm -sfv)를 한 번에 한다.
#   flock /tmp/iiot-docker.lock bash testkit/smoke/ha-smoke.sh [--build]
# 띄우는 것: 브로커, 스텁 Kafka(+ 리더 토픽), bridge + bridge-b (bridge.instances: 2), 엣지 스텁 2대(jid 모드). 콘솔은 띄우지 않는다.
# 확인하는 것: 액티브 1개, DDATA의 jid·tier가 iiot.raw 헤더로, 엣지가 data/ack를 받음, 스탠바이 BIRTH 캐시,
#             액티브 강제 종료(docker kill) 뒤 30초 이내 다른 인스턴스가 STATE online (S4-05), POST /admin/failover, 이중 액티브 0.
set -uo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
SPEC="$(cd "$HERE/../.." && pwd)"
SITE=HHI-D01-P03
export IIOT_LOCK_HELD=1
W="$(mktemp -d)"
SITE_YAML="$W/site.yaml"
sed -e 's/^  instances: 1/  instances: 2/' "$SPEC/install/site.yaml" > "$SITE_YAML"
IIOT=("$SPEC/install/iiot-site")
DC=("$SPEC/install/iiot-site" compose)
TOKEN="${BRIDGE_ADMIN_TOKEN:-dev-bridge-token}"
PASS=0; FAIL=0; DUAL=0
ok()   { echo "  [PASS] $*"; PASS=$((PASS+1)); }
bad()  { echo "  [FAIL] $*"; FAIL=$((FAIL+1)); }
expect() { if [[ "$2" =~ $3 ]]; then ok "$1 → $2"; else bad "$1 → '$2' (기대: $3)"; fi; }
jqv() { python3 -c "import sys,json; d=json.load(sys.stdin); print(eval(sys.argv[1]))" "$1" 2>/dev/null; }
adm() { # adm <서비스> <method> <path>
  "${DC[@]}" exec -T "$1" curl -s -m 5 -X "$2" -H "X-Admin-Token: $TOKEN" "localhost:8081$3" 2>/dev/null; }
role() { adm "$1" GET /admin/status | jqv 'd["role"] + ("/online" if d["state"]["online"] else "/offline")' || echo down; }
# 두 인스턴스의 역할을 보고, 동시에 active면 이중 액티브로 센다
roles() {
  local a b; a="$(role bridge)"; b="$(role bridge-b)"
  [[ "$a" == active/* && "$b" == active/* ]] && DUAL=$((DUAL+1))
  echo "$a $b"
}
active_of() { local r; r="$(roles)"; set -- $r; [[ "$1" == active/online ]] && echo bridge && return; [[ "$2" == active/online ]] && echo bridge-b && return; echo none; }
SERVICES=(site-broker kafka kafka-init bridge bridge-b edge-stub)
cleanup() {
  # 이 시험이 띄운 서비스만 지운다 (같은 프로젝트 이름 iiot-site로 떠 있는 다른 스택을 건드리지 않게 down -v 대신)
  if [[ -z "${KEEP:-}" ]]; then echo "== 정리 (${SERVICES[*]})"; "${DC[@]}" rm -sfv "${SERVICES[@]}" >/dev/null 2>&1; fi
  rm -rf "$W"
}
trap cleanup EXIT

echo "== 1. 설정 (bridge.instances: 2) 과 기동"
T0=$(date +%s)
rm -f "$SPEC/install/.render/conn/bridge-conn.json"
"${IIOT[@]}" render -f "$SITE_YAML" --dev --stubs | tail -2
expect "렌더링: HA 모드" "$(grep -E '^BRIDGE_(INSTANCES|HA_MODE)=' "$SPEC/install/.render/.env" | tr '\n' ' ')" 'BRIDGE_INSTANCES=2 BRIDGE_HA_MODE=kafka'
if [[ "${1:-}" == "--build" ]]; then "${DC[@]}" build bridge edge-stub 2>&1 | tail -2; fi
"${DC[@]}" up -d "${SERVICES[@]}" 2>&1 | tail -3
for i in $(seq 1 90); do [[ "$(active_of)" != none ]] && break; sleep 2; done
"${DC[@]}" ps --format '{{.Service}} {{.Status}}' | sed 's/^/  /'
R="$(roles)"; echo "  역할: bridge=${R% *} bridge-b=${R#* }"
expect "액티브 1개 + 스탠바이 1개" "$(echo "$R" | tr ' ' '\n' | sed 's|/.*||' | sort | tr '\n' ' ')" '^active standby $'
ACT="$(active_of)"; STB=bridge-b; [[ "$ACT" == bridge-b ]] && STB=bridge
expect "스탠바이는 MQTT에 붙지 않음" "$(adm "$STB" GET /admin/status | jqv 'd["mqtt"]["connected"]')" '^False$'

echo "== 2. B02: jid·tier 헤더, data/ack"
for i in $(seq 1 40); do
  n="$("${DC[@]}" exec -T edge-stub curl -s localhost:8080/stub/status | jqv 'min(e["uplink"]["acksReceived"] for e in d["edges"])')"
  [[ "${n:-0}" =~ ^[0-9]+$ && "$n" -gt 0 ]] && break; sleep 2; done
"${DC[@]}" exec -T edge-stub curl -s localhost:8080/stub/status > "$W/stub.json"
python3 -c 'import sys,json; [print("  ", e["edge"], e["uplink"]) for e in json.load(open(sys.argv[1]))["edges"]]' "$W/stub.json"
expect "엣지 전부 data/ack 수신" "$(jqv 'all(e["uplink"]["acksReceived"] > 0 for e in d["edges"])' < "$W/stub.json")" '^True$'
expect "확인된 jid > 0" "$(jqv 'sum(e["uplink"]["jidAcked"] for e in d["edges"]) > 0' < "$W/stub.json")" '^True$'
"${DC[@]}" exec -T kafka /opt/kafka/bin/kafka-console-consumer.sh --bootstrap-server kafka:9092 --topic "iiot.raw.$SITE" --from-beginning \
  --max-messages 40 --timeout-ms 15000 --property print.headers=true --property print.value=false 2>/dev/null > "$W/raw.txt"
expect "iiot.raw DDATA 헤더에 jid·tier" "$(grep 'msgType:DDATA' "$W/raw.txt" | grep -c 'jid:[0-9].*tier:live\|tier:live.*jid:[0-9]')" '^[1-9][0-9]*$'
expect "DBIRTH에는 jid 없음" "$(grep 'msgType:DBIRTH' "$W/raw.txt" | grep -c 'jid:')" '^0$'
adm "$ACT" GET /admin/status > "$W/st.json"
expect "브리지 ack 발행 수 > 0" "$(jqv 'd["dataAck"]["acksSent"] > 0' < "$W/st.json")" '^True$'
"${DC[@]}" exec -T "$ACT" curl -s localhost:8081/actuator/prometheus | grep -o -E '^iiot_bridge_(data_ack_sent_total|backfill_granted_edges|ddata_without_birth_total|leader)' | sort -u > "$W/m.txt"
expect "B02 지표 3종 + leader" "$(wc -l < "$W/m.txt" | tr -d ' ')" '^4$'
expect "스탠바이 BIRTH 캐시 (엣지 수)" "$(adm "$STB" GET /admin/status | jqv 'd["ha"]["birthCache"]["edgesWarmed"]')" '^[1-9]'

echo "== 3. S4-05: 액티브($ACT) 강제 종료"
TK=$(date +%s%3N)
docker kill -s KILL "$("${DC[@]}" ps -q "$ACT")" >/dev/null
NEW=none
for i in $(seq 1 60); do
  r="$(role "$STB")"; [[ "$r" == active/online ]] && NEW=$STB && break; sleep 0.5; done
TT=$(( $(date +%s%3N) - TK ))
expect "다른 인스턴스($STB)가 액티브·STATE online" "$NEW" "^$STB\$"
expect "전환 시간 30초 이내 (ms)" "$TT" '^([0-9]{1,4}|[12][0-9]{4})$'
sleep 5
"${DC[@]}" exec -T edge-stub curl -s localhost:8080/stub/status > "$W/stub2.json"
expect "엣지는 계속 ack를 받는다" "$(python3 -c 'import sys,json; a={e["edge"]:e["uplink"]["acksReceived"] for e in json.load(open(sys.argv[1]))["edges"]}; b={e["edge"]:e["uplink"]["acksReceived"] for e in json.load(open(sys.argv[2]))["edges"]}; print(all(b[k]>a[k] for k in a))' "$W/stub.json" "$W/stub2.json")" '^True$'

echo "== 4. 죽은 쪽($ACT) 재시작 → 스탠바이로 합류, POST /admin/failover"
"${DC[@]}" start "$ACT" >/dev/null 2>&1
for i in $(seq 1 60); do [[ "$(role "$ACT")" == standby/* ]] && break; sleep 2; done
expect "재시작한 쪽은 스탠바이" "$(role "$ACT")" '^standby/'
expect "스탠바이에 failover 요청은 409" "$("${DC[@]}" exec -T "$ACT" curl -s -o /dev/null -w '%{http_code}' -X POST -H "X-Admin-Token: $TOKEN" localhost:8081/admin/failover)" '^409$'
TF=$(date +%s%3N)
expect "액티브($STB)에 failover 요청은 202" "$("${DC[@]}" exec -T "$STB" curl -s -o /dev/null -w '%{http_code}' -X POST -H "X-Admin-Token: $TOKEN" localhost:8081/admin/failover)" '^202$'
NEW=none
for i in $(seq 1 60); do roles >/dev/null; [[ "$(role "$ACT")" == active/online ]] && NEW=$ACT && break; sleep 0.5; done
expect "failover 뒤 $ACT 가 액티브 ($(( $(date +%s%3N) - TF )) ms)" "$NEW" "^$ACT\$"
sleep 20
R="$(roles)"
expect "대기 시간 뒤 $STB 는 스탠바이로 재합류, 리더는 유지" "$R" "^(active/online standby/[a-z]+|standby/[a-z]+ active/online)\$"
expect "이중 액티브 관측 0회" "$DUAL" '^0$'
adm "$ACT" GET '/admin/events?limit=200' | python3 -c 'import sys,json; [print("  ", e["type"], e["message"][:100]) for e in json.load(sys.stdin) if e["type"] in ("LEADER_ACQUIRED","LEADER_LOST","ACTIVE","STANDBY","FAILOVER","STATE")][:8]'

echo "== 결과: PASS $PASS / FAIL $FAIL ($(( $(date +%s) - T0 ))초)"
[[ $FAIL -eq 0 ]]
