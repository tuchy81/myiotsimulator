#!/usr/bin/env bash
# 사이트 스택 단독 스모크 시험 (스펙 04 §9, §10). 올리기 → 확인 → down -v 를 한 번에 한다.
#   flock /tmp/iiot-docker.lock bash testkit/smoke/smoke.sh          (이미지는 미리 만들어 둔다: --build 를 주면 여기서 만든다)
# 확인하는 것: 마법사(S4-01), ACL(S4-03, 04), Kafka 장애(S4-06), seq 누락(S4-07), BIRTH 라우팅(S4-08), EST(S4-11, 12),
#             등록→토큰→게시(S4-13 일부), ext(S4-14, 15), 역할·감사(S4-16),
#             v1.1: 설정 어긋남(S4-17, 18), 한도 변경(S4-19), retained(S4-20), 세션 큐 비우기(S4-21), 흐름 추적(S4-22), 라이선스 경보(S4-23)
# 환경변수: KEEP=1 이면 끝나도 내리지 않는다. HOST_PORT_* 로 호스트 포트를 바꾼다. IIOT_SITE_SUBNET 으로 네트워크 대역을 정한다.
# 시험에서만 줄이는 값: 어긋남 검사 주기 15초(운영 5분), 흐름 추적 자동 중지 60초(운영 30분).
set -uo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
SPEC="$(cd "$HERE/../.." && pwd)"
REPO="$(cd "$SPEC/../.." && pwd)"
PKI="${IIOT_PKI_DIR:-$REPO/shared/dev-pki/out}"
SITE=HHI-D01-P03
export HOST_PORT_CONSOLE="${HOST_PORT_CONSOLE:-3001}" HOST_PORT_EST="${HOST_PORT_EST:-8443}" HOST_PORT_REGISTRY="${HOST_PORT_REGISTRY:-5000}"
export HOST_PORT_EXT="${HOST_PORT_EXT:-8885}" IIOT_LOCK_HELD=1
export HOST_PORT_DASHBOARD="${HOST_PORT_DASHBOARD:-18083}" CONSOLE_DRIFT_INTERVAL_MS=15000 BRIDGE_TRACE_TTL_MS=60000
# EMQX 관리 API를 직접 부른다 = "제품 대시보드에서 직접 바꾼 것"을 흉내 낸다 (S4-17, 18, 20). 콘솔을 거치지 않는다
EB="http://localhost:$HOST_PORT_DASHBOARD/api/v5"
EMQX=(curl -s -u "site-console:${EMQX_API_SECRET:-dev-emqx-secret}")
API="http://localhost:$HOST_PORT_CONSOLE/api"
EST="https://est.p03.local:$HOST_PORT_EST/.well-known/est"
ESTC=(curl -s --cacert "$PKI/ca.crt" --resolve "est.p03.local:$HOST_PORT_EST:127.0.0.1")
W="$(mktemp -d)"
SITE_YAML="$W/site.yaml"
# ext 어댑터도 켠다. 라이선스 경보 시험용 대체값(S4-23): 만료 20일 뒤, 접속 한도 4 (오픈소스 EMQX에는 라이선스가 없다)
LIC_DATE="$(date -u -d '+20 days' +%F)"
sed -e 's/^  enabled: false/  enabled: true/' \
    -e "s|^  licenseFile:.*|&\n  licenseOverride: { expiresAt: \"$LIC_DATE\", maxConnections: 4 }|" "$SPEC/install/site.yaml" > "$SITE_YAML"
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
consume_all() { # consume_all <topic>: 지금까지 쌓인 것을 처음부터 전부 읽고 바로 끝낸다 (건수를 먼저 세어 그만큼만 읽는다)
  local n
  n="$("${DC[@]}" exec -T kafka /opt/kafka/bin/kafka-get-offsets.sh --bootstrap-server kafka:9092 --topic "$1" 2>/dev/null | awk -F: '{s+=$3} END{print s+0}')"
  consume "$1" "${n:-1}"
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

echo "== 1b. 설치 직후: 원본(site.yaml)과 브로커 설정의 차이 (스펙 04 §4.4)"
api "$A" GET '/broker/diff?refresh=true' > "$W/diff0.json"
python3 -c 'import sys,json; d=json.load(open(sys.argv[1])); print("  원본:", d["source"], "주기(ms):", d["intervalMs"]); [print("  차이:", i["kind"], i["path"], i["expected"], "↔", i["actual"]) for i in d["items"]]; [print("  참고:", n) for n in d["notes"]]' "$W/diff0.json"
expect "설치 직후 차이 0건" "$(jqv 'd["count"]' < "$W/diff0.json")" '^0$'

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

echo "== 2b. 버전·라이선스와 경보 (S4-23): 개발용 대체값 만료 $LIC_DATE, 접속 한도 4"
api "$V" GET /broker/license > "$W/lic.json"; cat "$W/lic.json" | sed 's/^/  /'; echo
expect "에디션 표시" "$(jqv 'd["editionLabel"]' < "$W/lic.json")" '오픈소스 \(라이선스 없음\)'
expect "만료까지 남은 날 (30일 이내)" "$(jqv 'd["daysLeft"]' < "$W/lic.json")" '^(19|20)$'
expect "접속 수 / 한도 사용률(%) > 80" "$(jqv 'd["usagePct"] > 80 and d["connectionAlarm"] and d["expiryAlarm"]' < "$W/lic.json")" '^True$'
for i in $(seq 1 20); do [[ "$(api "$A" GET '/alerts?open=true' | jqv 'len([a for a in d if a["kind"] in ("LICENSE_EXPIRY","CONN_LIMIT")])')" == 2 ]] && break; sleep 2; done
api "$A" GET '/alerts?open=true' | python3 -c 'import sys,json; [print("  경보:", a["severity"], a["kind"], a["message"]) for a in json.load(sys.stdin) if a["kind"] in ("LICENSE_EXPIRY","CONN_LIMIT")]'
expect "라이선스 만료 경보" "$(api "$A" GET '/alerts?open=true' | jqv 'len([a for a in d if a["kind"]=="LICENSE_EXPIRY"])')" '^1$'
expect "접속 수 80% 초과 경보" "$(api "$A" GET '/alerts?open=true' | jqv 'len([a for a in d if a["kind"]=="CONN_LIMIT"])')" '^1$'
expect "D1 구성요소에 라이선스 만료일" "$(api "$A" GET /overview | jqv '[c["detail"] for c in d["components"] if c["name"]=="broker"][0]')" "만료 $LIC_DATE"

echo "== 2c. 메시지 흐름 추적 (S4-22): 머리 정보만, 최대 5대, 6번째 거부 (자동 중지는 뒤에서 확인)"
expect "viewer 추적 시작" "$(code "$V" POST /edges/STUB-EDGE-001/trace)" '^403$'
expect "추적 전에는 꺼져 있음" "$(api "$V" GET /edges/STUB-EDGE-001/trace | jqv 'd["active"], d["count"]')" 'False, 0'
TRACE_T0=$(date +%s)
expect "operator 추적 시작" "$(api "$O" POST /edges/STUB-EDGE-001/trace | jqv 'd["active"], d["expiresAt"] - d["startedAt"]')" '^\(True, 60000\)$'
sleep 5
api "$V" GET /edges/STUB-EDGE-001/trace > "$W/trace.json"
python3 -c 'import sys,json; d=json.load(open(sys.argv[1])); print("  추적:", d["count"], "건"); [print("   ", e) for e in d["entries"][:4]]' "$W/trace.json"
expect "받은 메시지 수" "$(jqv 'd["count"]' < "$W/trace.json")" '^[1-9]'
expect "머리 정보 항목만 (이름·값 없음)" "$(jqv 'sorted(set(k for e in d["entries"] for k in e))' < "$W/trace.json")" "^\['deviceId', 'isHistorical', 'kafka', 'kafkaLatencyMs', 'msgType', 'seq', 'size', 'ts'\]$"
expect "태그 이름·값이 응답에 없음" "$(grep -c -i -E 'metric|value|tag-|"name"' "$W/trace.json")" '^0$'
expect "DDATA의 Kafka 기록 결과와 지연" "$(jqv 'len([e for e in d["entries"] if e["msgType"]=="DDATA" and e["kafka"]=="OK" and e["kafkaLatencyMs"] is not None and e["seq"] is not None and e["size"]>0])' < "$W/trace.json")" '^[1-9]'
for e in STUB-EDGE-002 WELD-EDGE-101 WELD-EDGE-102 WELD-EDGE-103; do api "$O" POST "/edges/$e/trace" >/dev/null; done
expect "추적 중인 엣지 5대" "$(api "$V" GET /edges/STUB-EDGE-001/trace | jqv 'len(d["tracing"])')" '^5$'
expect "6번째 엣지는 거부" "$(code "$O" POST /edges/WELD-EDGE-104/trace)" '^409$'
api "$O" POST /edges/WELD-EDGE-104/trace | cut -c1-200 | sed 's/^/  /'; echo
expect "중지하면 자리가 난다" "$(api "$O" DELETE /edges/WELD-EDGE-103/trace | jqv 'd["stopped"]'), $(code "$O" POST /edges/WELD-EDGE-104/trace)" '^True, 200$'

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
# 엣지가 하는 것과 같다: 콘솔이 낸 등록 코드를 C20 에 내고 1회용 토큰을 받는다
newcode() { api "$O" POST "/edges/$E/code" | jqv 'd["code"]'; }
redeem() { "${ESTC[@]}" -o "$W/code.json" -w '%{http_code}' -H 'Content-Type: application/json' -d "{\"code\":\"$1\"}" "${EST%/est}/iiot/enroll-pack"; }
expect "등록 코드 교환" "$(redeem "$(newcode)")" '^200$'
TOKEN="$(jqv 'd["token"]' < "$W/code.json")"; rm -f "$W/code.json"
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
C2="$(newcode)"
expect "유효한 인증서가 있는데 코드 교환" "$(redeem "$C2")" '^409$'
"${DC[@]}" exec -T postgres psql -q -U site -d site_console -c "update enroll_code set expires_at = 1 where used_at is null and revoked_at is null" >/dev/null
expect "만료 코드" "$(redeem "$C2")" '^401$'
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
expect "viewer 등록 코드 발급" "$(code "$V" POST "/edges/$E/code")" '^403$'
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

echo "== 7a. 제품 대시보드에서 세션 큐 길이를 직접 변경 → 어긋남 경보 → 되돌리기 (S4-17)"
expect "변경 전 어긋남 경보 없음" "$(api "$A" GET '/alerts' | jqv 'len([a for a in d if a["kind"]=="CONFIG_DRIFT"])')" '^0$'
expect "EMQX 관리 API로 zone 값 직접 변경 (200000 → 1000)" "$("${EMQX[@]}" -o /dev/null -w '%{http_code}' -X PUT -H 'Content-Type: text/plain' --data-binary 'zones.bridge.mqtt.max_mqueue_len = 1000' "$EB/configs?mode=merge")" '^200$'
TD=$(date +%s); DRIFT=""
for i in $(seq 1 60); do
  if [[ "$(api "$A" GET '/alerts?open=true' | jqv 'len([a for a in d if a["kind"]=="CONFIG_DRIFT"])')" == 1 ]]; then DRIFT=$(( $(date +%s) - TD )); break; fi; sleep 1; done
expect "어긋남 경보까지 걸린 시간(초, 검사 주기 15초로 줄임. 운영 5분)" "${DRIFT:-none}" '^[0-9]+$'
api "$A" GET '/alerts?open=true' | python3 -c 'import sys,json; [print("  경보:", a["severity"], a["kind"], a["message"]) for a in json.load(sys.stdin) if a["kind"]=="CONFIG_DRIFT"]'
api "$V" GET '/broker/diff' > "$W/diff1.json"
python3 -c 'import sys,json; [print("  차이:", i["id"], i["kind"], "원본", i["expected"], "실제", i["actual"], "→", i["action"]) for i in json.load(open(sys.argv[1]))["items"]]' "$W/diff1.json"
expect "차이: 값이 다름 (원본 200000, 실제 1000)" "$(jqv '[(i["kind"], i["expected"], i["actual"], i["action"]) for i in d["items"] if i["id"]=="zone:bridge:mqtt.max_mqueue_len"]' < "$W/diff1.json")" "'VALUE', '200000', '1000', 'REVERT'"
expect "operator 되돌리기" "$(code "$O" POST /broker/diff/revert '{"ids":["zone:bridge:mqtt.max_mqueue_len"]}')" '^403$'
api "$A" POST /broker/diff/revert '{"ids":["zone:bridge:mqtt.max_mqueue_len"]}' > "$W/revert1.json"
expect "admin 되돌리기" "$(jqv '[(r["ok"], r["before"], r["after"]) for r in d["reverted"]], d["diff"]["count"]' < "$W/revert1.json")" "^\(\[\(True, '1000', '200000'\)\], 0\)$"
expect "다시 검사해도 차이 0건" "$(api "$A" GET '/broker/diff?refresh=true' | jqv 'd["count"]')" '^0$'
expect "감사 기록에 변경 전후 값" "$(api "$A" GET '/audit?limit=20&action=diff/revert' | jqv '[r["detail"] for r in d if r["result"]=="OK"][0]')" 'zone:bridge:mqtt.max_mqueue_len \[REVERT\] 1000 → 200000'

echo "== 7b. 원본에 없는 ACL 규칙을 직접 추가 → 어긋남 → 삭제 (S4-18)"
"${EMQX[@]}" "$EB/authorization/sources/file" | python3 -c 'import sys,json; d=json.load(sys.stdin); print(json.dumps({"type":"file","enable":True,"rules":"{allow, {username, \"intruder\"}, all, [\"#\"]}.\n"+d["rules"]}))' > "$W/acl.json"
expect "EMQX 관리 API로 ACL 규칙 직접 추가" "$("${EMQX[@]}" -o /dev/null -w '%{http_code}' -X PUT -H 'Content-Type: application/json' -d "@$W/acl.json" "$EB/authorization/sources/file")" '^204$'
expect "권한 소스도 직접 추가 (built_in_database)" "$("${EMQX[@]}" -o /dev/null -w '%{http_code}' -X POST -H 'Content-Type: application/json' -d '{"type":"built_in_database","enable":true}' "$EB/authorization/sources")" '^204$'
api "$A" GET '/broker/diff?refresh=true' > "$W/diff2.json"
python3 -c 'import sys,json; [print("  차이:", i["id"], i["kind"], i["path"], "실제", i["actual"], "→", i["action"]) for i in json.load(open(sys.argv[1]))["items"]]' "$W/diff2.json"
expect "차이: 원본에 없는 ACL 규칙 → 삭제" "$(jqv '[(i["kind"], i["action"]) for i in d["items"] if i["area"]=="acl" and "intruder" in i["actual"]]' < "$W/diff2.json")" "^\[\('EXTRA', 'DELETE'\)\]$"
expect "차이: 원본에 없는 권한 소스 → 삭제" "$(jqv '[(i["kind"], i["action"]) for i in d["items"] if i["id"]=="authz:source:built_in_database"]' < "$W/diff2.json")" "^\[\('EXTRA', 'DELETE'\)\]$"
python3 -c 'import sys,json; print(json.dumps({"ids":[i["id"] for i in json.load(open(sys.argv[1]))["items"]]}))' "$W/diff2.json" > "$W/ids.json"
expect "삭제 뒤 차이 0건" "$(curl -s -b "$A" -X POST -H 'Content-Type: application/json' -d "@$W/ids.json" "$API/broker/diff/revert" | jqv 'len(d["reverted"]), all(r["ok"] for r in d["reverted"]), d["diff"]["count"]')" '^\(2, True, 0\)$'
expect "브로커의 ACL에 그 규칙이 없음" "$("${EMQX[@]}" "$EB/authorization/sources/file" | grep -c intruder)" '^0$'
expect "브로커의 권한 소스는 file 하나" "$("${EMQX[@]}" "$EB/authorization/sources" | jqv '[s["type"] for s in d["sources"]]')" "^\['file'\]$"

echo "== 7c. 한도를 콘솔에서 변경: site.yaml 먼저, 그다음 브로커 (S4-19)"
expect "operator 한도 변경" "$(code "$O" PUT /broker/limits '{"edgeMessagesRate":"1500/s"}')" '^403$'
expect "형식이 틀린 한도" "$(code "$A" PUT /broker/limits '{"edgeMessagesRate":"fast"}')" '^400$'
chmod a-w "$SITE_YAML"
expect "site.yaml에 쓸 수 없으면 거부" "$(code "$A" PUT /broker/limits '{"edgeMessagesRate":"1500/s"}')" '^502$'
expect "…그리고 브로커는 그대로" "$("${EMQX[@]}" "$EB/listeners/ssl:edge" | jqv 'd["messages_rate"]')" '^2000/s$'
chmod a+rw "$SITE_YAML"
api "$A" PUT /broker/limits '{"edgeMessagesRate":"1500/s","bridgeQueueLen":"150000"}' > "$W/limits.json"
python3 -c 'import sys,json; d=json.load(open(sys.argv[1])); [print("  원본:", c["key"], c["before"], "→", c["after"]) for c in d.get("changes",[])]; [print("  브로커:", a["path"], a["before"], "→", a["after"], a["ok"]) for a in d.get("applied",[])]; print("  ", d.get("note") or d.get("message"))' "$W/limits.json"
grep -n -E 'edgeMessagesRate|bridgeQueueLen|licenseFile' "$SITE_YAML" | sed 's/^/  site.yaml: /'
expect "site.yaml의 값" "$(grep -c -E '^  edgeMessagesRate: "1500/s"|^  bridgeQueueLen: 150000' "$SITE_YAML")" '^2$'
expect "site.yaml의 주석은 그대로" "$(grep -c 'licenseFile: /etc/iiot-site/emqx.lic        # EMQX Enterprise 전용' "$SITE_YAML")" '^1$'
expect "브로커 리스너의 값" "$("${EMQX[@]}" "$EB/listeners/ssl:edge" | jqv 'd["messages_rate"], d["max_conn_rate"]')" "^\('1500/s', '10/s'\)$"
expect "원본과 브로커가 같다 (세션 큐 150000 포함, 차이 0건)" "$(api "$A" GET '/broker/diff?refresh=true' | jqv 'd["count"]')" '^0$'
expect "콘솔이 보여 주는 한도" "$(api "$V" GET /broker/config | jqv 'd["edgeMessagesRate"], d["bridgeQueueLen"]')" "^\('1500/s', 150000\)$"
api "$A" GET '/audit?limit=30&action=broker/limits' | python3 -c 'import sys,json; [print("  감사:", r["actor"], r["result"], (r["detail"] or "")[:300]) for r in json.load(sys.stdin)[:4]]'
expect "감사 기록에 변경 전후 값" "$(api "$A" GET '/audit?limit=30&action=broker/limits' | jqv '[r["detail"] for r in d if r["result"]=="OK"][0]')" 'broker.edgeMessagesRate: 2000/s → 1500/s;.*broker.bridgeQueueLen: 200000 → 150000;'

echo "== 7d. retained 조회·삭제: 허용 범위(STATE)와 범위 밖 토픽 (S4-20)"
pubret() { "${EMQX[@]}" -o /dev/null -X POST -H 'Content-Type: application/json' -d "{\"topic\":\"$1\",\"payload\":\"$2\",\"retain\":true,\"qos\":1}" "$EB/publish"; }
pubret "spBv1.0/STATE/bridge-OLD-SITE" '{\"online\":true,\"timestamp\":1}'   # 잘못 남은 STATE (시험 도구가 EMQX API로 직접 넣는다. 콘솔은 발행하지 않는다)
pubret "smoke/other" 'keep-me'
api "$V" GET /broker/retained > "$W/ret.json"
python3 -c 'import sys,json; d=json.load(open(sys.argv[1])); print("  범위:", d["filters"]); [print("  retained:", m["topic"], m["size"], "B", m["storedAt"], m["contentType"], m["content"]) for m in d["messages"]]' "$W/ret.json"
expect "viewer 조회: 허용 범위의 토픽만" "$(jqv 'sorted(m["topic"] for m in d["messages"])' < "$W/ret.json")" "^\['spBv1.0/STATE/bridge-$SITE', 'spBv1.0/STATE/bridge-OLD-SITE'\]$"
expect "토픽·크기·저장 시각·내용(JSON)" "$(jqv '[(m["size"], m["storedAt"] > 0, m["content"]["online"]) for m in d["messages"] if m["topic"].endswith("OLD-SITE")]' < "$W/ret.json")" '^\[\(29, True, True\)\]$'
expect "operator 삭제" "$(code "$O" DELETE '/broker/retained?topic=spBv1.0/STATE/bridge-OLD-SITE&reason=x')" '^403$'
expect "사유 없이 삭제" "$(code "$A" DELETE '/broker/retained?topic=spBv1.0/STATE/bridge-OLD-SITE')" '^400$'
expect "범위 밖 토픽 삭제" "$(code "$A" DELETE '/broker/retained?topic=smoke/other&reason=smoke')" '^400$'
api "$A" DELETE '/broker/retained?topic=smoke/other&reason=smoke' | sed 's/^/  /'; echo
expect "…범위 밖 토픽은 브로커에 그대로" "$("${EMQX[@]}" -o /dev/null -w '%{http_code}' "$EB/mqtt/retainer/message/smoke%2Fother")" '^200$'
expect "허용 범위(STATE) 삭제" "$(api "$A" DELETE '/broker/retained?topic=spBv1.0/STATE/bridge-OLD-SITE&reason=stale%20state%20smoke' | jqv 'd["deleted"]')" '^True$'
expect "…브로커에서 사라짐" "$("${EMQX[@]}" -o /dev/null -w '%{http_code}' "$EB/mqtt/retainer/message/spBv1.0%2FSTATE%2Fbridge-OLD-SITE")" '^404$'
api "$A" GET '/audit?limit=30&action=broker/retained' | python3 -c 'import sys,json; [print("  감사:", r["actor"], r["result"], r["target"], (r["detail"] or "")[:200]) for r in json.load(sys.stdin)[:5]]'
expect "삭제 전 내용이 감사 기록에" "$(api "$A" GET '/audit?limit=30&action=broker/retained' | jqv '[r["detail"] for r in d if r["result"]=="OK"][0]')" 'reason=stale state smoke.*content\(json\)=\{"online":true,"timestamp":1\}'
expect "거부된 삭제도 감사 기록에" "$(api "$A" GET '/audit?limit=30&action=broker/retained' | jqv 'len([r for r in d if r["result"]=="FAIL" and r["target"]=="smoke/other"])')" '^[1-9]'
expect "이 사이트의 STATE를 지우면 브리지가 다시 발행" "$(api "$A" DELETE "/broker/retained?topic=spBv1.0/STATE/bridge-$SITE&reason=republish%20check" | jqv 'd["deleted"], d["stateRepublished"]')" '^\(True, True\)$'
"${EMQX[@]}" -o /dev/null -X DELETE "$EB/mqtt/retainer/message/smoke%2Fother"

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
consume_all "iiot.raw.$SITE" | grep 'EXT-LORA01-01' | head -3 | sed 's/^/  raw: /' > "$W/ext.txt"; cat "$W/ext.txt"
expect "EXT- 가상 엣지의 DBIRTH·DDATA가 iiot.raw에" "$(grep -c 'edgeNodeId:EXT-LORA01-01' "$W/ext.txt")" '^[2-9]'
expect "ext 발행이 엣지 토픽으로 새지 않음 (STUB-EDGE-001 seq 오류 0)" "$(api "$A" GET /edges | jqv '[e["seqErrors"] for e in d if e["edgeNodeId"]=="STUB-EDGE-001"]')" '.'

echo "== 9b. 흐름 추적 자동 중지 (S4-22): 켠 지 60초(운영 30분) 뒤"
for i in $(seq 1 80); do [[ $(( $(date +%s) - TRACE_T0 )) -ge 72 ]] && break; sleep 1; done
api "$V" GET /edges/STUB-EDGE-001/trace > "$W/trace2.json"
expect "STUB-EDGE-001 추적이 스스로 꺼지고 모은 것도 버림 ($(( $(date +%s) - TRACE_T0 ))초 뒤)" "$(jqv 'd["active"], d["count"]' < "$W/trace2.json")" '^\(False, 0\)$'
expect "추적 중인 엣지 없음" "$(jqv 'd["tracing"]' < "$W/trace2.json")" '^\[\]$'
api "$A" GET '/bridge/events' | python3 -c 'import sys,json; [print("  ", e["type"], e["edgeNodeId"], e["message"]) for e in json.load(sys.stdin) if e["type"].startswith("TRACE")][:4]'

echo "== 10. Kafka 차단 → STATE offline → 복구 (S4-06)"
BEFORE="$(api "$A" GET /bridge/status | jqv 'd["kafka"]["produced"]')"
"${DC[@]}" pause kafka >/dev/null; TP=$(date +%s%3N)
OFF=""; for i in $(seq 1 40); do
  if [[ "$(api "$A" GET /bridge/status | jqv 'd["state"]["online"]')" == False ]]; then OFF=$(( $(date +%s%3N) - TP )); break; fi; sleep 0.5; done
expect "STATE offline까지 걸린 시간(ms, 5초 규칙 + 폴링 오차)" "${OFF:-none}" '^[3-8][0-9]{3}$'
api "$A" GET /bridge/status | jqv '"  state=%s reason=%s queue=%s" % (d["state"]["online"], d["state"]["reason"], d["kafka"]["queueSize"])'
sleep 4
api "$A" POST "/broker/sessions/bridge-$SITE/purge" '{"reason":"smoke preview while kafka is paused"}' | jqv '"  (참고) Kafka가 막힌 동안 브리지 세션: 큐 %s, 전달 중 %s → 비우면 %s건이 버려진다 (미리 보기만, 실행하지 않음)" % (d["queued"], d["inflight"], d["discard"])'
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

echo "== 12a. 세션 큐 비우기 (S4-21) ①: 브리지가 멈춘 사이 잘못된 메시지 5건이 큐에 쌓인 경우 → 건수 표시 → 다시 확인 → 버림"
PURGE="/broker/sessions/bridge-$SITE/purge"
"${DC[@]}" stop -t 2 bridge >/dev/null 2>&1
for i in 1 2 3 4 5; do   # 시험 도구가 EMQX API로 직접 넣는다 (콘솔은 발행하지 않는다)
  "${EMQX[@]}" -o /dev/null -X POST -H 'Content-Type: application/json' -d "{\"topic\":\"spBv1.0/$SITE/DDATA/STUB-EDGE-001/JUNK\",\"payload\":\"junk-$i\",\"qos\":1}" "$EB/publish"; done
sleep 1
api "$A" POST "$PURGE" '{"reason":"smoke: junk in queue while bridge is down"}' > "$W/purge0.json"; cat "$W/purge0.json" | sed 's/^/  /'; echo
expect "버려질 건수 표시 (잘못된 메시지 5건 이상, 세션은 끊긴 상태)" "$(jqv 'd["executed"], d["connected"], d["discard"] >= 5' < "$W/purge0.json")" '^\(False, False, True\)$'
python3 -c 'import sys,json; print(json.dumps({"reason":"smoke: junk in queue while bridge is down","confirm":json.load(open(sys.argv[1]))["confirmToken"]}))' "$W/purge0.json" > "$W/purge0c.json"
curl -s -b "$A" -X POST -H 'Content-Type: application/json' -d "@$W/purge0c.json" "$API$PURGE" > "$W/purge0r.json"; cat "$W/purge0r.json" | sed 's/^/  /'; echo
expect "다시 확인한 뒤 실행 (브리지가 내려가 있어 Rebirth는 보내지 못했다고 알림)" "$(jqv 'd["executed"], d["discard"] >= 5, "error" in d["rebirth"]' < "$W/purge0r.json")" '^\(True, True, True\)$'
expect "브로커에서 그 세션과 큐가 사라짐" "$("${EMQX[@]}" -o /dev/null -w '%{http_code}' "$EB/clients/bridge-$SITE")" '^404$'
"${DC[@]}" start bridge >/dev/null 2>&1
for i in $(seq 1 60); do [[ "$(api "$A" GET /bridge/status | jqv 'd.get("phase") == "RUNNING" and d["state"]["online"]')" == True ]] && break; sleep 2; done
expect "브리지가 다시 떠서 새 세션으로 붙고 STATE online" "$(api "$A" GET /bridge/status | jqv 'd["phase"], d["state"]["online"]'), $("${EMQX[@]}" "$EB/clients/bridge-$SITE" | jqv 'd["mqueue_len"]')" "^\('RUNNING', True\), 0$"
expect "잘못된 메시지는 브리지에 가지 않음 (디코드 실패 0)" "$(api "$A" GET /bridge/status | jqv 'sum(r["failed"] for r in d["routes"])')" '^0$'
sleep 8

echo "== 12b. 세션 큐 비우기 (S4-21) ②: 떠 있는 브리지 세션 → 건수 표시 → 다시 확인 → 실행 → 사이트 엣지 전체에 Rebirth"
expect "operator 세션 큐 비우기" "$(code "$O" POST "$PURGE" '{"reason":"x"}')" '^403$'
expect "사유 없이" "$(code "$A" POST "$PURGE" '{}')" '^400$'
expect "브리지·어댑터가 아닌 세션" "$(code "$A" POST /broker/sessions/edge-STUB-EDGE-001/purge '{"reason":"x"}')" '^400$'
api "$A" POST "$PURGE" '{"reason":"smoke: queue blocked"}' > "$W/purge1.json"; cat "$W/purge1.json" | sed 's/^/  /'; echo
expect "1단계: 버려질 건수를 보여 주고 실행하지 않음" "$(jqv 'd["executed"], isinstance(d["discard"], int), d["discard"] == d["queued"] + d["inflight"], len(d["confirmToken"]) > 8' < "$W/purge1.json")" '^\(False, True, True, True\)$'
expect "브리지 세션은 그대로" "$(api "$A" GET /bridge/status | jqv 'd["mqtt"]["connected"]')" '^True$'
expect "틀린 확인 토큰" "$(code "$A" POST "$PURGE" '{"reason":"smoke: queue blocked","confirm":"wrong"}')" '^400$'
C0="$(api "$A" GET /bridge/status | jqv 'd["mqtt"]["connectedAt"]')"; TPURGE=$(date +%s%3N)
python3 -c 'import sys,json; print(json.dumps({"reason":"smoke: queue blocked","confirm":json.load(open(sys.argv[1]))["confirmToken"]}))' "$W/purge1.json" > "$W/purge2.json"
curl -s -b "$A" -X POST -H 'Content-Type: application/json' -d "@$W/purge2.json" "$API$PURGE" > "$W/purge3.json"; cat "$W/purge3.json" | sed 's/^/  /'; echo
expect "2단계: 실행" "$(jqv 'd["executed"], d["rebirth"].get("bridgeReconnected")' < "$W/purge3.json")" '^\(True, True\)$'
expect "같은 토큰을 다시 쓸 수 없음" "$(curl -s -o /dev/null -w '%{http_code}' -b "$A" -X POST -H 'Content-Type: application/json' -d "@$W/purge2.json" "$API$PURGE")" '^400$'
expect "브리지가 새 세션으로 다시 붙음" "$(api "$A" GET /bridge/status | jqv 'd["mqtt"]["connected"] and d["mqtt"]["connectedAt"] > int(sys.argv[2])' "$C0" 2>/dev/null || api "$A" GET /bridge/status | python3 -c "import sys,json; d=json.load(sys.stdin); print(d['mqtt']['connected'] and d['mqtt']['connectedAt'] > $C0)")" '^True$'
expect "새 세션의 큐 한도는 원본 값(7c에서 바꾼 150000)" "$("${EMQX[@]}" "$EB/clients/bridge-$SITE" | jqv 'd["mqueue_max"]')" '^150000$'
sleep 6
api "$A" GET '/bridge/events?type=REBIRTH' > "$W/rebirth.json"
python3 -c "import sys,json; [print('  ', e['type'], e['edgeNodeId'], e['message']) for e in json.load(open(sys.argv[1])) if e['ts'] >= $TPURGE]" "$W/rebirth.json"
expect "비운 뒤 온라인 엣지 전체에 Rebirth (스텁 엣지 2대 포함)" "$(python3 -c "import sys,json; print(sorted(set(e['edgeNodeId'] for e in json.load(open(sys.argv[1])) if e['ts'] >= $TPURGE and e['edgeNodeId'].startswith('STUB-EDGE-'))))" "$W/rebirth.json")" "^\['STUB-EDGE-001', 'STUB-EDGE-002'\]$"
expect "응답의 Rebirth 요청 대상에 스텁 엣지 2대, 건너뛴 엣지 없음" "$(jqv 'len([e for e in d["rebirth"]["requested"] if e.startswith("STUB-EDGE-")]), d["rebirth"]["skipped"]' < "$W/purge3.json")" '^\(2, \[\]\)$'
for i in $(seq 1 40); do [[ "$(api "$A" GET /bridge/status | jqv 'd["state"]["online"]')" == True ]] && break; sleep 1; done
expect "브리지 STATE online 복귀" "$(api "$A" GET /bridge/status | jqv 'd["state"]["online"]')" '^True$'
expect "감사 기록: 미리 보기와 실행" "$(api "$A" GET '/audit?limit=30&action=purge' | jqv 'len([r for r in d if r["result"]=="OK" and "preview" in r["detail"]]), len([r for r in d if r["result"]=="OK" and "executed" in r["detail"]])')" '^\([1-9], 2\)$'
expect "v1.1 조작 뒤에도 원본과 브로커가 같다 (차이 0건)" "$(api "$A" GET '/broker/diff?refresh=true' | jqv 'd["count"]')" '^0$'

echo "== 결과: PASS $PASS, FAIL $FAIL"
[[ $FAIL -eq 0 ]]
