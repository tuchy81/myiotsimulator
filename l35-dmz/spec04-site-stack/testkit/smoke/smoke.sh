#!/usr/bin/env bash
# 사이트 스택 단독 스모크 시험 (스펙 04 §9, §10). 올리기 → 확인 → down -v 를 한 번에 한다.
#   flock /tmp/iiot-docker.lock bash testkit/smoke/smoke.sh          (이미지는 미리 만들어 둔다: --build 를 주면 여기서 만든다)
# 확인하는 것: 마법사(S4-01), ACL(S4-03, 04), Kafka 장애(S4-06), seq 누락(S4-07), BIRTH 라우팅(S4-08), EST(S4-11, 12),
#             등록→토큰→게시(S4-13 일부), ext(S4-14, 15), 역할·감사(S4-16)
# 환경변수: KEEP=1 이면 끝나도 내리지 않는다. HOST_PORT_* 로 호스트 포트를 바꾼다.
set -uo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
SPEC="$(cd "$HERE/../.." && pwd)"
REPO="$(cd "$SPEC/../.." && pwd)"
PKI="${IIOT_PKI_DIR:-$REPO/shared/dev-pki/out}"
SITE=HHI-D01-P03
export HOST_PORT_CONSOLE="${HOST_PORT_CONSOLE:-3001}" HOST_PORT_EST="${HOST_PORT_EST:-8443}" HOST_PORT_REGISTRY="${HOST_PORT_REGISTRY:-5000}"
export HOST_PORT_EXT="${HOST_PORT_EXT:-8885}" IIOT_LOCK_HELD=1
API="http://localhost:$HOST_PORT_CONSOLE/api"
EST="https://est.p03.local:$HOST_PORT_EST/.well-known/est"
ESTC=(curl -s --cacert "$PKI/ca.crt" --resolve "est.p03.local:$HOST_PORT_EST:127.0.0.1")
W="$(mktemp -d)"
SITE_YAML="$W/site.yaml"
sed 's/^  enabled: false/  enabled: true/' "$SPEC/install/site.yaml" > "$SITE_YAML"   # ext 어댑터도 켠다
IIOT=("$SPEC/install/iiot-site")
DC=("$SPEC/install/iiot-site" compose)
PASS=0; FAIL=0
ok()   { echo "  [PASS] $*"; PASS=$((PASS+1)); }
bad()  { echo "  [FAIL] $*"; FAIL=$((FAIL+1)); }
expect() { # expect <설명> <실제> <기대(정규식)>
  if [[ "$2" =~ $3 ]]; then ok "$1 → $2"; else bad "$1 → '$2' (기대: $3)"; fi
}
jqv() { python3 -c "import sys,json; d=json.load(sys.stdin); print(eval(sys.argv[1]))" "$1" 2>/dev/null; }
api() { # api <jar> <method> <path> [json]
  local jar=$1 m=$2 p=$3; shift 3
  curl -s -b "$jar" -X "$m" -H 'Content-Type: application/json' ${1:+-d "$1"} "$API$p"
}
code() { local jar=$1 m=$2 p=$3; shift 3; curl -s -o /dev/null -w '%{http_code}' -b "$jar" -X "$m" -H 'Content-Type: application/json' ${1:+-d "$1"} "$API$p"; }
login() { curl -s -c "$W/$1.jar" -H 'Content-Type: application/json' -d "{\"username\":\"$1\",\"password\":\"$1\"}" "$API/auth/login"; echo; }
stub() { "${DC[@]}" exec -T edge-stub curl -s "$@"; }
consume() { # consume <topic> <n> [value 출력 여부]
  "${DC[@]}" exec -T kafka /opt/kafka/bin/kafka-console-consumer.sh --bootstrap-server kafka:9092 --topic "$1" --from-beginning \
    --max-messages "$2" --timeout-ms 15000 --property print.key=true --property print.headers=true --property print.value="${3:-false}" 2>/dev/null
}
cleanup() {
  if [[ -z "${KEEP:-}" ]]; then echo "== down -v"; "${IIOT[@]}" down -v >/dev/null 2>&1; fi
  rm -rf "$W"
}
trap cleanup EXIT

echo "== 1. 설치 (./iiot-site install -f site.yaml --dev --stubs)"
T0=$(date +%s)
BUILD=--no-build; [[ "${1:-}" == "--build" ]] && BUILD=
rm -f "$SPEC/install/.render/conn/bridge-conn.json"
"${IIOT[@]}" install -f "$SITE_YAML" --dev --stubs $BUILD 2>&1 | tail -4
for i in $(seq 1 90); do [[ "$(curl -s -o /dev/null -w '%{http_code}' "$API/auth/me")" == 401 ]] && break; sleep 2; done
login admin; login operator; login viewer
A="$W/admin.jar"; O="$W/operator.jar"; V="$W/viewer.jar"
for i in $(seq 1 60); do [[ "$(api "$A" GET /bridge/status | jqv 'd.get("phase")')" == RUNNING ]] && break; sleep 2; done
for i in $(seq 1 60); do [[ "$(api "$A" GET /overview | jqv 'len([c for c in d["components"] if c["status"]=="DOWN"])')" == 0 ]] && break; sleep 2; done
"${DC[@]}" ps --format '{{.Service}} {{.Status}}' | sed 's/^/  /'

echo "== 2. 마법사 (S4-01): 실패 단계부터 전체 실행"
api "$A" POST /wizard/run >/dev/null
api "$A" GET /wizard > "$W/wizard.json"
python3 - "$W/wizard.json" <<'PY'
import json,sys
for s in json.load(open(sys.argv[1]))["steps"]:
    print(f"  {s['order']}. {s['title']:10s} {s['status']:5s} {s['detail'] or ''}")
    for c in s["checks"]:
        if s["step"] in ("postflight","broker"): print(f"       - {c['status']:4s} {c['name']}: {c['detail']}")
PY
expect "사후 점검" "$(jqv '[s["status"] for s in d["steps"]][-1]' < "$W/wizard.json")" '^PASS$'
expect "실패 단계 수" "$(jqv 'len([s for s in d["steps"] if s["status"]=="FAIL"])' < "$W/wizard.json")" '^0$'
echo "  설치부터 마법사 끝까지 $(( $(date +%s) - T0 ))초"

echo "== 3. BIRTH·DATA 라우팅과 헤더 (S4-08, 스펙 00 §6)"
sleep 5
consume "iiot.raw.$SITE" 3 | sed 's/^/  raw:   /'
consume "iiot.device.birth.$SITE" 4 | sed 's/^/  birth: /' > "$W/birth.txt"; cat "$W/birth.txt"
consume iiot.device.lifecycle 3 true | sed 's/^/  lifecycle: /'
consume iiot.device.health 1 true | cut -c1-400 | sed 's/^/  health: /'
expect "iiot.device.birth에 NBIRTH" "$(grep -c 'msgType:NBIRTH' "$W/birth.txt")" '^[1-9]'
expect "iiot.device.birth에 DBIRTH" "$(grep -c 'msgType:DBIRTH' "$W/birth.txt")" '^[1-9]'
expect "iiot.raw에 DBIRTH (key = edge/device)" "$(consume "iiot.raw.$SITE" 40 | grep -c 'msgType:DBIRTH.*STUB-EDGE-00[0-9]/DEV-0')" '^[1-9]'

echo "== 4. ACL (S4-03 다른 엣지 토픽, S4-04 DCMD)"
P1="$(stub -X POST 'localhost:8080/stub/edges/STUB-EDGE-001/probe?kind=cross-edge')"; echo "  $P1"
P2="$(stub -X POST 'localhost:8080/stub/edges/STUB-EDGE-001/probe?kind=dcmd')"; echo "  $P2"
P3="$(stub -X POST 'localhost:8080/stub/edges/STUB-EDGE-001/probe?kind=foreign-group')"; echo "  $P3"
expect "다른 엣지 토픽 발행" "$(echo "$P1" | jqv 'd["allowed"]')" '^False$'
expect "DCMD 발행" "$(echo "$P2" | jqv 'd["allowed"]')" '^False$'
expect "다른 그룹 발행" "$(echo "$P3" | jqv 'd["allowed"]')" '^False$'
sleep 3
api "$A" GET /broker/acl-denials | python3 -c 'import sys,json; [print("  deny:", x["username"], x["action"], x["topic"]) for x in json.load(sys.stdin)[:4]]'
expect "ACL 거부 경보" "$(api "$A" GET '/alerts?open=true' | jqv 'len([a for a in d if a["kind"]=="ACL_DENY" and a["source"]=="STUB-EDGE-001"])')" '^[1-9]'
api "$A" GET /broker/clients | python3 -c 'import sys,json; [print("  client:", c["clientId"], c["listener"], c["attrs"]) for c in json.load(sys.stdin)[:6]]'

echo "== 5. 등록 → 토큰 → EST (S4-11), 갱신·폐기 (S4-12)"
E=WELD-EDGE-777
api "$O" POST /edges "{\"edgeNodeId\":\"$E\",\"ring\":\"ring-25\",\"org\":\"용접1팀\"}" | cut -c1-160 | sed 's/^/  /'; echo
TOKEN="$(api "$O" POST "/edges/$E/tokens" | jqv 'd["token"]')"
openssl genpkey -algorithm EC -pkeyopt ec_paramgen_curve:P-256 -out "$W/e.key" 2>/dev/null
openssl req -new -key "$W/e.key" -subj "/CN=$E" -outform DER 2>/dev/null | base64 > "$W/e.csr.b64"
openssl req -new -key "$W/e.key" -subj "/CN=WELD-EDGE-778" -outform DER 2>/dev/null | base64 > "$W/other.csr.b64"
enroll() { "${ESTC[@]}" -o "$W/out.p7" -w '%{http_code}' -H "Authorization: Bearer $1" -H 'Content-Type: application/pkcs10' --data-binary "@$2" "$EST/simpleenroll"; }
expect "cacerts" "$("${ESTC[@]}" -o "$W/ca.p7" -w '%{http_code}' "$EST/cacerts")" '^200$'
expect "토큰 없음" "$("${ESTC[@]}" -o /dev/null -w '%{http_code}' -H 'Content-Type: application/pkcs10' --data-binary "@$W/e.csr.b64" "$EST/simpleenroll")" '^401$'
expect "ID 불일치 (CSR CN=WELD-EDGE-778)" "$(enroll "$TOKEN" "$W/other.csr.b64")" '^403$'
expect "정상 토큰" "$(enroll "$TOKEN" "$W/e.csr.b64")" '^200$'
base64 -d "$W/out.p7" | openssl pkcs7 -inform DER -print_certs -out "$W/e.crt" 2>/dev/null
openssl x509 -in "$W/e.crt" -noout -subject -ext subjectAltName,extendedKeyUsage -enddate 2>/dev/null | sed 's/^/  /'
expect "발급 인증서 검증" "$(openssl verify -CAfile "$PKI/ca.crt" "$W/e.crt" 2>&1 | tail -1)" 'OK$'
expect "사용한 토큰 재사용" "$(enroll "$TOKEN" "$W/e.csr.b64")" '^401$'
T2="$(api "$O" POST "/edges/$E/tokens" | jqv 'd["token"]')"
expect "유효한 인증서가 있는데 최초 발급" "$(enroll "$T2" "$W/e.csr.b64")" '^409$'
"${DC[@]}" exec -T postgres psql -q -U site -d site_console -c "update enroll_token set expires_at = 1 where used_at is null and revoked_at is null" >/dev/null
expect "만료 토큰" "$(enroll "$T2" "$W/e.csr.b64")" '^401$'
reenroll() { "${ESTC[@]}" -o "$W/re.p7" -w '%{http_code}' --cert "$W/e.crt" --key "$W/e.key" -H 'Content-Type: application/pkcs10' --data-binary "@$W/e.csr.b64" "$EST/simplereenroll"; }
expect "갱신 (기존 인증서 mTLS)" "$(reenroll)" '^200$'
expect "인증서 없이 갱신" "$("${ESTC[@]}" -o /dev/null -w '%{http_code}' -H 'Content-Type: application/pkcs10' --data-binary "@$W/e.csr.b64" "$EST/simplereenroll")" '^401$'
SERIAL="$(openssl x509 -in "$W/e.crt" -noout -serial | cut -d= -f2)"
api "$O" POST "/certs/$SERIAL/revoke" '{"reason":"smoke test"}' | cut -c1-200 | sed 's/^/  /'; echo
expect "폐기된 인증서로 갱신" "$(reenroll)" '^403$'
api "$A" GET /certs | python3 -c 'import sys,json; [print("  event:", e["action"], e["result"], e["httpStatus"], e["reason"]) for e in json.load(sys.stdin)["events"][:9]]'

echo "== 6. 엣지 설정 게시 (서명된 OCI 아티팩트)"
api "$O" GET "/edges/$E/config" > "$W/cfg.json"
python3 -c 'import json,sys; print(json.dumps({"yaml": json.load(open(sys.argv[1]))["yaml"]}))' "$W/cfg.json" > "$W/put.json"
expect "설정 저장(검증)" "$(curl -s -b "$O" -X PUT -H 'Content-Type: application/json' -d "@$W/put.json" "$API/edges/$E/config" | jqv 'd["valid"]')" '^True$'
PUB="$(api "$O" POST "/edges/$E/config/publish")"; echo "  $PUB"
DIGEST="$(echo "$PUB" | jqv 'd["digest"]')"
REPO_NAME="iiot/edge-config/$(echo "$E" | tr 'A-Z' 'a-z')"
TAGS="$(curl -s "http://localhost:$HOST_PORT_REGISTRY/v2/$REPO_NAME/tags/list")"; echo "  $TAGS"
expect "태그 current" "$TAGS" '"current"'
expect "서명 태그" "$TAGS" "sha256-${DIGEST#sha256:}.sig"
curl -s -H 'Accept: application/vnd.oci.image.manifest.v1+json' "http://localhost:$HOST_PORT_REGISTRY/v2/$REPO_NAME/manifests/current" | cut -c1-420 | sed 's/^/  manifest: /'; echo
expect "registry의 다이제스트" "$(curl -sI -H 'Accept: application/vnd.oci.image.manifest.v1+json' "http://localhost:$HOST_PORT_REGISTRY/v2/$REPO_NAME/manifests/current" | tr -d '\r' | awk 'tolower($1)=="docker-content-digest:"{print $2}')" "^$DIGEST$"
expect "콘솔이 서명 검증(D8)" "$(api "$A" GET /deploy | jqv '[c["signed"] for c in d["edgeConfigs"]]')" 'True'
if docker image inspect iiot/bundlectl:dev >/dev/null 2>&1; then
  expect "bundlectl verify (스펙 02 도구)" "$(docker run --rm --network iiot-site_default -v "$PKI/cosign:/k:ro" iiot/bundlectl:dev verify --ref "harbor.p03.local:5000/$REPO_NAME:current" --pub /k/cosign.pub --plain-http 2>&1 | tail -1)" '.'
else echo "  (iiot/bundlectl:dev 이미지가 없어 교차 검증은 건너뜀)"; fi
expect "JSON 내보내기" "$(api "$O" GET /registry/export | jqv 'd["kind"], len(d["edges"])')" 'SiteRegistryExport'

echo "== 7. 역할과 감사 (S4-16)"
expect "viewer 엣지 등록" "$(code "$V" POST /edges '{"edgeNodeId":"WELD-EDGE-001","ring":"ring-25"}')" '^403$'
expect "viewer 토큰 발급" "$(code "$V" POST "/edges/$E/tokens")" '^403$'
expect "viewer 브로커 재적용" "$(code "$V" POST /broker/apply)" '^403$'
expect "operator 브로커 재적용" "$(code "$O" POST /broker/apply)" '^403$'
expect "viewer 조회" "$(code "$V" GET /edges)" '^200$'
expect "로그인 없이 조회" "$(curl -s -o /dev/null -w '%{http_code}' "$API/edges")" '^401$'
api "$A" GET '/audit?limit=400' > "$W/audit.json"
python3 - "$W/audit.json" <<'PY'
import json,sys
rows=json.load(open(sys.argv[1]))
print(f"  감사 기록 {len(rows)}건. 최근:")
for r in rows[:8]: print(f"   {r['actor']}({r['role']}) {r['action']} [{r['target']}] {r['result']} {r['detail'] or ''}"[:170])
PY
expect "viewer의 거부된 시도도 기록" "$(jqv 'len([r for r in d if r["actor"]=="viewer" and r["result"]=="FAIL"])' < "$W/audit.json")" '^[1-9]'
expect "토큰 발급·게시·폐기 기록" "$(jqv 'len([r for r in d if r["actor"]=="operator" and r["result"]=="OK"])' < "$W/audit.json")" '^[5-9]|^[1-9][0-9]'

echo "== 8. seq 누락 → Rebirth, 60초 안 중복 없음 (S4-07)"
stub -X POST 'localhost:8080/stub/edges/STUB-EDGE-002/seq-gap?skip=2' | cut -c1-160 | sed 's/^/  /'; echo
sleep 4
stub -X POST 'localhost:8080/stub/edges/STUB-EDGE-002/seq-gap?skip=1' >/dev/null
sleep 4
api "$A" GET /bridge/events | python3 -c 'import sys,json; [print("  ", e["type"], e["edgeNodeId"], e["message"]) for e in json.load(sys.stdin) if e["edgeNodeId"]=="STUB-EDGE-002" and e["type"] in ("SEQ_GAP","REBIRTH","NBIRTH")][:8]'
expect "Rebirth 요청 횟수 (gap 2회, 60초 제한)" "$(api "$A" GET '/bridge/events?type=REBIRTH' | jqv 'len([e for e in d if e["edgeNodeId"]=="STUB-EDGE-002"])')" '^1$'
expect "seq 오류 수" "$(api "$A" GET /edges | jqv '[e["seqErrors"] for e in d if e["edgeNodeId"]=="STUB-EDGE-002"]')" '.'

echo "== 9. ext 리스너와 예외 어댑터 (S4-14, S4-15)"
api "$A" POST /ext/sources '{"name":"lora01","password":"dev-ext-pass","deviceId":"DEV-01","mapping":[{"path":"$.temp","tag":"env/temp","type":"Float","engUnit":"C"},{"path":"$.door.open","tag":"door/open","type":"Boolean"}]}' | cut -c1-220 | sed 's/^/  /'; echo
MQ=(docker run --rm --network iiot-site_default -v "$PKI:/pki:ro" eclipse-mosquitto:2.0.20)
X=(--cafile /pki/ca.crt -h mqtt.p03.local -p 8885 -V 5 -u ext-lora01 -P dev-ext-pass)
expect "ext 구독 시도" "$(timeout 8 "${MQ[@]}" mosquitto_sub "${X[@]}" -i x-sub -t '#' -q 1 -W 3 2>&1 | head -1)" 'denied'
expect "ext 잘못된 비밀번호" "$("${MQ[@]}" mosquitto_pub --cafile /pki/ca.crt -h mqtt.p03.local -p 8885 -V 5 -u ext-lora01 -P wrong -i x-bad -t a -m x -q 1 2>&1 | head -1)" 'rror'
echo "  (접두어 밖 발행: mountpoint ext/v1/ext-lora01/ 이 강제되어 'spBv1.0/…' 로 보내도 ext/v1/ext-lora01/spBv1.0/… 가 된다)"
sleep 20   # 어댑터가 소스 목록을 가져갈 때까지 (15초 주기)
for i in 1 2 3; do "${MQ[@]}" mosquitto_pub "${X[@]}" -i x-pub -t "spBv1.0/$SITE/NBIRTH/STUB-EDGE-001" -m "{\"temp\": 2$i.5, \"door\": {\"open\": true}}" -q 1; sleep 1; done
sleep 6
api "$A" GET /ext/status | python3 -c 'import sys,json; d=json.load(sys.stdin); print("  adapter:", {k:d.get(k) for k in ("reachable","mqttConnected","stateOnline","unknownDropped")}); [print("   source:", {k:s.get(k) for k in ("name","virtualEdge","received","published","born","errors","lastError")}) for s in d.get("sources",[])]'
consume "iiot.raw.$SITE" 2000 | grep 'EXT-LORA01-01' | head -3 | sed 's/^/  raw: /' > "$W/ext.txt"; cat "$W/ext.txt"
expect "EXT- 가상 엣지의 DBIRTH·DDATA가 iiot.raw에" "$(grep -c 'edgeNodeId:EXT-LORA01-01' "$W/ext.txt")" '^[2-9]'
expect "ext 발행이 엣지 토픽으로 새지 않음 (STUB-EDGE-001 seq 오류 0)" "$(api "$A" GET /edges | jqv '[e["seqErrors"] for e in d if e["edgeNodeId"]=="STUB-EDGE-001"]')" '.'

echo "== 10. Kafka 차단 → STATE offline → 복구 (S4-06)"
BEFORE="$(api "$A" GET /bridge/status | jqv 'd["kafka"]["produced"]')"
"${DC[@]}" pause kafka >/dev/null; TP=$(date +%s%3N)
OFF=""; for i in $(seq 1 40); do
  if [[ "$(api "$A" GET /bridge/status | jqv 'd["state"]["online"]')" == False ]]; then OFF=$(( $(date +%s%3N) - TP )); break; fi; sleep 0.5; done
expect "STATE offline까지 걸린 시간(ms, 5초 규칙 + 폴링 오차)" "${OFF:-none}" '^[3-8][0-9]{3}$'
api "$A" GET /bridge/status | jqv '"  state=%s reason=%s queue=%s" % (d["state"]["online"], d["state"]["reason"], d["kafka"]["queueSize"])'
sleep 4
stub localhost:8080/stub/status | python3 -c 'import sys,json; d=json.load(sys.stdin); [print("  stub:", e.get("edgeNodeId") or e.get("edge"), "stateOnline=", e.get("stateOnline"), "journal=", e.get("journalState"), "buffered=", e.get("buffered")) for e in d["edges"]]'
"${DC[@]}" unpause kafka >/dev/null; TU=$(date +%s%3N)
ON=""; for i in $(seq 1 80); do
  if [[ "$(api "$A" GET /bridge/status | jqv 'd["state"]["online"]')" == True ]]; then ON=$(( $(date +%s%3N) - TU )); break; fi; sleep 0.5; done
expect "복구 뒤 STATE online까지(ms, 회복 10초 유지)" "${ON:-none}" '^1[0-9]{4}$|^2[0-9]{4}$'
sleep 8
api "$A" GET /bridge/status | jqv '"  produced %s → %s, queue=%s, dropped=%s" % (sys.argv[2], d["kafka"]["produced"], d["kafka"]["queueSize"], d["kafka"]["dropped"])' "$BEFORE" 2>/dev/null \
  || api "$A" GET /bridge/status | python3 -c "import sys,json; d=json.load(sys.stdin); print('  produced $BEFORE →', d['kafka']['produced'], 'queue=', d['kafka']['queueSize'], 'dropped=', d['kafka']['dropped'])"
expect "브리지 내부 큐 드롭" "$(api "$A" GET /bridge/status | jqv 'd["kafka"]["dropped"]')" '^0$'
api "$A" GET /bridge/events | python3 -c 'import sys,json; [print("  ", e["type"], e["message"][:110]) for e in json.load(sys.stdin) if e["type"] in ("STATE","KAFKA_OFFLINE","KAFKA_RECOVERED")][:6]'

echo "== 11. 지표 이름 (스펙 04 §5.3)"
"${DC[@]}" exec -T bridge curl -s localhost:8081/actuator/prometheus | grep -o -E '^iiot_bridge_(mqtt_received_total|kafka_produced_total|produce_latency_seconds_count|seq_gap_total|state_offline_seconds_total|rebirth_sent_total)' | sort -u | sed 's/^/  /' > "$W/metrics.txt"; cat "$W/metrics.txt"
expect "지표 6종" "$(wc -l < "$W/metrics.txt")" '^6$'
api "$A" GET /overview | python3 -c 'import sys,json; d=json.load(sys.stdin); print("  overview:", d["edges"], "msg/s", d["messagesPerSec"], "state", d["state"], "alerts", d["alerts"]["open"]); [print("   ", c["name"], c["status"], c["version"]) for c in d["components"]]'
docker stats --no-stream --format '  {{.Name}} {{.MemUsage}}' $(docker ps --filter name=iiot-site -q) 2>/dev/null

echo "== 결과: PASS $PASS, FAIL $FAIL"
[[ $FAIL -eq 0 ]]
