#!/usr/bin/env bash
# 스펙 05 수용 기준 연기 시험 (단일 노드 변형). 올리기 → 확인 → down -v 까지 한 번에 한다.
# 공용 잠금 아래에서 실행한다 (CONVENTIONS §2):
#   flock /tmp/iiot-docker.lock bash install/test/smoke-test.sh
# 환경변수: SMOKE_NO_UI=1 (화면 컨테이너 없이 API 만), SMOKE_KEEP=1 (끝나도 내리지 않음), SMOKE_NO_BUILD=1
set -uo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
INSTALL="$HERE/.."
REPO="$(cd "$INSTALL/../../.." && pwd)"
SITE_A="HHI-D01-P03"
SITE_B="HHI-D01-P04"
TMP="$(mktemp -d)"
chmod 755 "$TMP"
PASS=0; FAIL=0
NO_UI="${SMOKE_NO_UI:-0}"

dc() { (cd "$INSTALL/compose" && docker compose --env-file .env "$@"); }
ok()   { PASS=$((PASS+1)); echo "  [PASS] $*"; }
bad()  { FAIL=$((FAIL+1)); echo "  [FAIL] $*"; }
step() { echo; echo "=== $* ==="; }
expect() { # 설명 실제 기대
  if [ "$2" = "$3" ]; then ok "$1 ($2)"; else bad "$1: 기대 $3, 실제 $2"; fi
}

# call ROLE METHOD PATH [JSON] → BODY, CODE
call() {
  local role="$1" method="$2" path="$3" data="${4:-}" out
  if [ "$NO_UI" = "1" ]; then
    out="$(dc exec -T kafka-console-api curl -s -b "/tmp/jar-$role" -c "/tmp/jar-$role" -X "$method" -H 'Content-Type: application/json' \
      ${data:+-d "$data"} -w '\n%{http_code}' "http://localhost:8080$path")"
  else
    out="$(curl -s -b "$TMP/jar-$role" -c "$TMP/jar-$role" -X "$method" -H 'Content-Type: application/json' \
      ${data:+-d "$data"} -w '\n%{http_code}' "http://localhost:3002$path")"
  fi
  CODE="${out##*$'\n'}"
  BODY="${out%$'\n'*}"
}
testkit() { dc --profile tools run --rm -T -v "$TMP:/adhoc:ro" kafka-testkit "$@"; }
# Kafka 컨테이너 안에서 관리자 인증서로 CLI 실행 (손으로 토픽 만들기 시험용)
kafka_cli() {
  local tool="$1"; shift
  dc exec -T -e KAFKA_HEAP_OPTS=-Xmx96m kafka bash -c 'umask 077; d=/pki/kafka-clients/'"${KCLI_PRINCIPAL:-iiot-kafka-admin}"'; cat $d/client.key $d/client.crt > /tmp/cli.pem;
    printf "security.protocol=SSL\nssl.keystore.type=PEM\nssl.keystore.location=/tmp/cli.pem\nssl.truststore.type=PEM\nssl.truststore.location=/pki/ca.crt\n" > /tmp/cli.properties;
    /opt/kafka/bin/'"$tool"' "$@"' -- "$@"
}

cleanup() {
  if [ "${SMOKE_KEEP:-0}" != "1" ]; then
    step "정리 (down -v)"
    dc --profile tools down -v --remove-orphans >/dev/null 2>&1
  fi
  rm -rf "$TMP"
}
trap cleanup EXIT

step "0. 설치 (./iiot-kafka install -f kafka-area.yaml)"
T0=$(date +%s)
"$INSTALL/iiot-kafka" render -f "$INSTALL/kafka-area.yaml" || exit 1
BUILD="--build"; [ "${SMOKE_NO_BUILD:-0}" = "1" ] && BUILD=""
if [ "$NO_UI" = "1" ]; then dc up -d $BUILD kafka kafka-console-db kafka-console-api; else dc up -d $BUILD; fi || { bad "compose up"; exit 1; }
[ -z "$BUILD" ] || dc --profile tools build -q kafka-testkit
for i in $(seq 1 60); do
  [ "$(dc ps --format '{{.Health}}' kafka-console-api 2>/dev/null)" = "healthy" ] && break
  sleep 3
done
expect "kafka-console-api 상태" "$(dc ps --format '{{.Health}}' kafka-console-api)" "healthy"
for r in admin operator viewer; do
  call "$r" POST /api/auth/login "{\"username\":\"$r\",\"password\":\"$r\"}"
  expect "로그인 $r" "$CODE" "200"
done

step "1. S5-01 설치 점검 → 카탈로그 적용 → 차이 0건"
call admin GET /api/install/check
echo "$BODY" | jq -r '.items[] | "    \(if .ok then "OK " else "NO " end) [\(.level)] \(.title): \(.actual)"'
expect "적용 전 토픽 차이 있음" "$(echo "$BODY" | jq -r '[.items[] | select(.id=="topics")][0].ok')" "false"
call admin POST /api/install/apply
expect "install/apply" "$CODE" "200"
echo "    토픽 적용 $(echo "$BODY" | jq -r '.topics.applied')건, ACL 생성 $(echo "$BODY" | jq -r '.acls.createdCount')건"
call admin GET /api/catalog/diff
expect "토픽 차이" "$(echo "$BODY" | jq -r '.driftCount')" "0"
expect "공용 토픽 수" "$(echo "$BODY" | jq -r '.topics | length')" "8"
call admin GET /api/acls
expect "ACL 차이" "$(echo "$BODY" | jq -r '.driftCount')" "0"
call admin GET /api/install/check
expect "설치 점검 MUST 실패" "$(echo "$BODY" | jq -r '.mustFailed')" "0"
echo "    SHOULD 미충족: $(echo "$BODY" | jq -r '[.items[] | select(.ok|not) | .title] | join(", ")')"
echo "    설치부터 여기까지 $(( $(date +%s) - T0 ))초"
testkit catalog-check --area /etc/iiot-kafka/kafka-area.yaml --overlay acls.dev.yaml | sed 's/^/    /'
expect "검사기 종료 코드 (적용 직후)" "${PIPESTATUS[0]}" "0"

step "2. S5-02 사이트 온보딩 → 토픽 7개, 계정·ACL, 접속 패키지"
call operator POST /api/sites '{"site":"hhi-d01"}'
expect "잘못된 사이트 코드 거부" "$CODE" "400"
echo "    $(echo "$BODY" | jq -r '.message')"
call operator POST /api/sites "{\"site\":\"$SITE_A\"}"
expect "사이트 추가" "$CODE" "200"
echo "$BODY" | jq -r '.steps[] | "    \(.kind) \(.name): \(.status)"'
expect "사이트 토픽" "$(echo "$BODY" | jq -r '"\(.topicsPresent)/\(.topicsExpected)"')" "7/7"
expect "사이트 ACL (토픽 쓰기 6 + 읽기 2 + 그룹 1 + IdempotentWrite 1)" "$(echo "$BODY" | jq -r '"\(.aclsPresent)/\(.aclsExpected)"')" "10/10"
expect "사이트 상태 (첫 레코드 전)" "$(echo "$BODY" | jq -r '.statusLabel')" "대기"
call operator GET "/api/sites/$SITE_A/package"
expect "접속 패키지" "$CODE" "200"
echo "$BODY" | jq -c 'del(.caCert) + {caCert: (.caCert[0:27] + "…")}' | sed 's/^/    /'
expect "패키지 principal" "$(echo "$BODY" | jq -r '.principal')" "bridge-$SITE_A"
expect "패키지 bootstrapServers" "$(echo "$BODY" | jq -r '.bootstrapServers')" "kafka-d01.hhi.local:9093"
echo "$BODY" | jq -r '.caCert' > "$TMP/pkg-ca.crt"
expect "패키지 caCert = 개발 CA" "$(openssl x509 -in "$TMP/pkg-ca.crt" -noout -fingerprint -sha256)" "$(openssl x509 -in "$REPO/shared/dev-pki/out/ca.crt" -noout -fingerprint -sha256)"
call admin GET /api/catalog/diff
expect "온보딩 뒤 토픽 차이" "$(echo "$BODY" | jq -r '.driftCount')" "0"

step "3. S5-03(생성기로 대신) raw 생성기 → 사이트 '수신 중'"
testkit raw-gen --sites "$SITE_A" --edges 2 --devices 1 --tags 10 --period-ms 500 --duration-s 12 | sed 's/^/    /'
expect "raw 생성기 종료 코드 (bridge-$SITE_A 인증서)" "${PIPESTATUS[0]}" "0"
for i in $(seq 1 10); do
  call operator GET "/api/sites/$SITE_A"
  [ "$(echo "$BODY" | jq -r '.status')" = "RECEIVING" ] && break
  sleep 2
done
expect "사이트 상태" "$(echo "$BODY" | jq -r '.statusLabel')" "수신 중"
echo "    rawRecords=$(echo "$BODY" | jq -r '.rawRecords') lastReceivedAt=$(echo "$BODY" | jq -r '.lastReceivedAt')"

step "4. S5-04 bridge-A 계정으로 사이트 B 토픽에 쓰기 → 거부"
call operator POST /api/sites "{\"site\":\"$SITE_B\"}"
expect "사이트 B 추가" "$CODE" "200"
testkit raw-gen --sites "$SITE_B" --edges 1 --tags 5 --duration-s 3 > "$TMP/s504.log" 2>&1
RC=$?
grep -E "summary|실패" "$TMP/s504.log" | sed 's/^/    /'
expect "bridge-$SITE_A 인증서로 iiot.raw.$SITE_B 쓰기 종료 코드" "$RC" "1"
if grep -q "TopicAuthorizationException" "$TMP/s504.log"; then ok "거부 사유 TopicAuthorizationException"; else bad "TopicAuthorizationException 이 보이지 않음"; fi
# 대조: 사이트 B 의 인증서를 임시로 발급하면 쓸 수 있다 (shared/ 는 건드리지 않는다)
openssl ecparam -name prime256v1 -genkey -noout 2>/dev/null | openssl pkcs8 -topk8 -nocrypt -out "$TMP/client.key" 2>/dev/null
openssl req -new -key "$TMP/client.key" -subj "/OU=$SITE_B/CN=bridge-$SITE_B" -out "$TMP/client.csr" 2>/dev/null
printf "extendedKeyUsage=clientAuth\n" > "$TMP/ext.cnf"
openssl x509 -req -in "$TMP/client.csr" -CA "$REPO/shared/dev-pki/out/ca.crt" -CAkey "$REPO/shared/dev-pki/out/ca.key" \
  -CAserial "$TMP/ca.srl" -CAcreateserial -days 2 -extfile "$TMP/ext.cnf" -out "$TMP/client.crt" 2>/dev/null
chmod 644 "$TMP"/client.*
testkit raw-gen --sites "$SITE_B" --edges 1 --tags 5 --duration-s 3 --cert /adhoc/client.crt --key /adhoc/client.key | grep summary | sed 's/^/    /'
expect "bridge-$SITE_B 인증서로 자기 토픽 쓰기 (대조)" "${PIPESTATUS[0]}" "0"
testkit raw-gen --sites "$SITE_A" --edges 1 --tags 5 --duration-s 3 --cert /adhoc/client.crt --key /adhoc/client.key > "$TMP/s504b.log" 2>&1
expect "bridge-$SITE_B 인증서로 iiot.raw.$SITE_A 쓰기 종료 코드" "$?" "1"

step "5. S5-05 카탈로그에 없는 토픽을 손으로 생성 → 차이, 경보"
kafka_cli kafka-topics.sh --bootstrap-server kafka-d01.hhi.local:9093 --command-config /tmp/cli.properties --create --topic manual.test --partitions 1 --replication-factor 1 2>&1 | sed 's/^/    /'
call admin GET /api/catalog/diff
echo "$BODY" | jq -c '.drift[]' | sed 's/^/    /'
expect "K3 차이 (EXTRA manual.test)" "$(echo "$BODY" | jq -r '[.drift[] | select(.kind=="EXTRA" and .topic=="manual.test")] | length')" "1"
call operator POST /api/alerts/evaluate
call viewer GET "/api/alerts?state=FIRING"
echo "$BODY" | jq -r '.alerts[] | "    \(.rule) \(.target): \(.message)"'
expect "경보 CATALOG_DRIFT" "$(echo "$BODY" | jq -r '[.alerts[] | select(.rule=="CATALOG_DRIFT" and .target=="topics")] | length')" "1"
testkit catalog-check --area /etc/iiot-kafka/kafka-area.yaml --overlay acls.dev.yaml --stopped-sites none | sed 's/^/    /'
expect "검사기 종료 코드 (차이 있음)" "${PIPESTATUS[0]}" "1"
kafka_cli kafka-topics.sh --bootstrap-server kafka-d01.hhi.local:9093 --command-config /tmp/cli.properties --delete --topic manual.test >/dev/null 2>&1
call operator POST /api/alerts/evaluate
call viewer GET "/api/alerts?state=FIRING"
expect "토픽을 지우면 경보 해소" "$(echo "$BODY" | jq -r '[.alerts[] | select(.rule=="CATALOG_DRIFT")] | length')" "0"

step "6. S5-08 레코드 뷰어: alias → 이름, 수집 지연, 헤더"
call operator GET "/api/records?topic=iiot.raw.$SITE_A&limit=5"
expect "레코드 조회" "$CODE" "200"
echo "$BODY" | jq -c '.records[0] | {key, msgType, seq, brokerRecvTs, collectDelayMs, birth, metric0: .value.metrics[0]}' | sed 's/^/    /'
expect "첫 레코드 유형" "$(echo "$BODY" | jq -r '.records[0].msgType')" "DDATA"
expect "alias 1 의 이름 (BIRTH 에서)" "$(echo "$BODY" | jq -r '.records[0].value.metrics[0] | "\(.alias) \(.name) \(.nameFromBirth)"')" "1 gen/tag_0001 true"
if [ "$(echo "$BODY" | jq -r '.records[0].collectDelayMs | type')" = "number" ]; then ok "수집 지연 표시 ($(echo "$BODY" | jq -r '.records[0].collectDelayMs')ms)"; else bad "수집 지연 없음"; fi
expect "헤더 9종" "$(echo "$BODY" | jq -r '.records[0].headers | keys | join(",")')" "bridgeId,brokerRecvTs,contractVer,deviceId,edgeNodeId,groupId,msgType,seq,site"
NOW=$(( $(date +%s) * 1000 ))
call operator GET "/api/records?topic=iiot.raw.$SITE_A&from=$((NOW-600000))&to=$NOW&key=GEN-EDGE-002&limit=3"
expect "시간 범위 + key 조회" "$(echo "$BODY" | jq -r '[.records[].key] | unique | join(",")')" "GEN-EDGE-002/PLC-01"
call operator GET "/api/records/export?topic=iiot.device.health&limit=3&format=csv"
expect "내보내기 (csv)" "$CODE" "200"

step "7. S5-09 레코드 뷰어 한도 초과 → 거부"
call operator GET "/api/records?topic=iiot.raw.$SITE_A&limit=501"
expect "501건 요청" "$CODE $(echo "$BODY" | jq -r '.code')" "400 LIMIT_EXCEEDED"
echo "    $(echo "$BODY" | jq -r '.message')"
call operator GET "/api/records?topic=iiot.raw.$SITE_A&from=$((NOW-7200000))&to=$NOW"
expect "2시간 범위 요청" "$CODE $(echo "$BODY" | jq -r '.code')" "400 RANGE_EXCEEDED"
echo "    $(echo "$BODY" | jq -r '.message')"

step "8. 컨슈머 그룹과 랙 (건수·초), 대시보드, DLQ·스키마"
KCLI_PRINCIPAL=c09-ingest kafka_cli kafka-console-consumer.sh --bootstrap-server kafka-d01.hhi.local:9093 --consumer.config /tmp/cli.properties \
  --topic "iiot.raw.$SITE_A" --group c09-smoke --from-beginning --max-messages 5 --timeout-ms 15000 >/dev/null 2>"$TMP/consumer.log"
expect "c09-ingest 가 그룹 c09-smoke 로 iiot.raw 읽기" "$?" "0"
call viewer GET "/api/groups?fresh=true"
echo "$BODY" | jq -c '.[] | {groupId, state, totalLag, lagSeconds}' | sed 's/^/    /'
expect "그룹 목록에 c09-smoke" "$(echo "$BODY" | jq -r '[.[] | select(.groupId=="c09-smoke")] | length')" "1"
call viewer GET /api/groups/c09-smoke/lag
if [ "$(echo "$BODY" | jq -r '(.totalLag > 0) and (.lagSeconds != null)')" = "true" ]; then ok "랙 건수·초 ($(echo "$BODY" | jq -r '"\(.totalLag)건, \(.lagSeconds)초"'))"; else bad "랙 계산: $(echo "$BODY" | jq -c '{totalLag, lagSeconds}')"; fi
call viewer GET /api/overview
echo "$BODY" | jq -c '{cluster: (.cluster | {ok, brokers: (.brokers|length), expectedBrokers, partitions, underReplicatedPartitions}), disk: [.cluster.brokers[].diskUsedPct], inflow: .inflow.recordsPerSec, sites: (.sites | del(.list)), drift}' | sed 's/^/    /'
expect "대시보드" "$(echo "$BODY" | jq -r '.cluster.ok')" "true"
call operator GET "/api/dlq/summary?site=$SITE_A"
expect "DLQ 집계" "$CODE" "200"
call operator GET "/api/unmapped/summary"
expect "미매핑 집계" "$CODE" "200"
call viewer GET /api/schemas
expect "스키마 화면 API (묶음 스키마 수 > 0)" "$(echo "$BODY" | jq -r '(.schemas | length) > 0')" "true"

call viewer GET /api/topics
expect "S5-10 birth 토픽 정리 정책 (설정만 확인)" "$(echo "$BODY" | jq -r --arg t "iiot.device.birth.$SITE_A" '.[] | select(.name==$t) | .cleanupPolicy')" "compact"

step "9. S5-12 운영 카탈로그 검사, 명령 시험 발행기"
testkit catalog-check --offline --production | sed 's/^/    /'
expect "운영 카탈로그 (덧씌움 없음)" "${PIPESTATUS[0]}" "0"
testkit catalog-check --offline --production --overlay acls.dev.yaml | sed 's/^/    /'
expect "개발 덧씌움을 합치면 위반으로 잡힘" "${PIPESTATUS[0]}" "1"
testkit cmd-pub --dev --site "$SITE_A" --edge GEN-EDGE-001 --device PLC-01 | head -1 | sed 's/^/    /'
expect "dev-test 계정으로 명령 발행" "${PIPESTATUS[0]}" "0"
testkit cmd-pub --dev --site "$SITE_A" --cert /pki/kafka-clients/kafka-console/client.crt --key /pki/kafka-clients/kafka-console/client.key 2>&1 | tail -1 | sed 's/^/    /'
expect "kafka-console 계정으로 iiot.cmd.request 쓰기 → 거부" "${PIPESTATUS[0]}" "1"
testkit cmd-pub --dev --site "$SITE_A" --cert /pki/bridge/client.crt --key /pki/bridge/client.key 2>&1 | tail -1 | sed 's/^/    /'
expect "bridge 계정으로 iiot.cmd.request 쓰기 → 거부" "${PIPESTATUS[0]}" "1"
call operator GET "/api/records?topic=iiot.cmd.request.$SITE_A&limit=1"
echo "$BODY" | jq -c '.records[0] | {key, format, header: .value.header, target: .value.claims.target}' | sed 's/^/    /'
expect "명령 레코드 표시 (JWS)" "$(echo "$BODY" | jq -r '.records[0] | "\(.format) \(.value.header.kid)"')" "jws cmd-sign-2026q4"

step "10. S5-11 역할: viewer 는 변경 불가, 변경 동작은 감사 기록"
call viewer POST /api/sites '{"site":"HHI-D01-P05"}'
expect "viewer 사이트 추가" "$CODE" "403"
call viewer POST /api/catalog/apply '{}'
expect "viewer 카탈로그 적용" "$CODE" "403"
call viewer POST /api/alerts/1/ack
expect "viewer 경보 확인" "$CODE" "403"
call viewer GET "/api/records?topic=iiot.raw.$SITE_A"
expect "viewer 레코드 뷰어 (최소 역할 operator)" "$CODE" "403"
call operator POST /api/catalog/apply '{}'
expect "operator 카탈로그 적용 (최소 역할 admin)" "$CODE" "403"
call operator POST "/api/sites/$SITE_B/stop"
expect "사이트 중지 (operator)" "$CODE $(echo "$BODY" | jq -r '"\(.statusLabel) acl=\(.aclsPresent)"')" "200 중지 acl=0"
testkit raw-gen --sites "$SITE_B" --edges 1 --tags 5 --duration-s 2 --cert /adhoc/client.crt --key /adhoc/client.key > "$TMP/stop.log" 2>&1
expect "중지된 사이트의 브리지 인증서로 쓰기 → 거부" "$?" "1"
call admin GET /api/acls
expect "중지 뒤 ACL 차이" "$(echo "$BODY" | jq -r '.driftCount')" "0"
call unauth GET /api/overview
expect "로그인 없이 접근" "$CODE" "401"
call viewer GET "/api/audit?limit=100"
echo "$BODY" | jq -r 'reverse | .[] | "    \(.ts[11:19]) \(.actor)(\(.role)) \(.action) \(.target // "") → \(.result)"'
expect "감사 기록: 변경 동작" "$(echo "$BODY" | jq -r '[.[] | select(.result=="OK") | .action] | unique | join(",")')" "ACL_APPLY,ALERT_EVALUATE,CATALOG_APPLY,INSTALL_APPLY,PACKAGE_EXPORT,RECORDS_EXPORT,SITE_ONBOARD,SITE_STOP"
expect "감사 기록: 거부된 시도" "$(echo "$BODY" | jq -r '[.[] | select(.result=="DENIED")] | length')" "4"

step "11. 화면"
if [ "$NO_UI" = "1" ]; then
  echo "    (SMOKE_NO_UI=1 — 건너뜀)"
else
  expect "화면 index.html (호스트 3002)" "$(curl -s -o /dev/null -w '%{http_code}' http://localhost:3002/)" "200"
  expect "OpenAPI 문서 (/api/docs)" "$(curl -s -o /dev/null -w '%{http_code}' http://localhost:3002/api/docs)" "200"
  expect "화면 라우트 새로고침 (/records)" "$(curl -s -o /dev/null -w '%{http_code}' http://localhost:3002/records)" "200"
fi

step "자원 사용"
docker stats --no-stream --format '    {{.Name}}  {{.MemUsage}}' $(dc ps -q) 2>/dev/null

echo
echo "결과: PASS $PASS, FAIL $FAIL"
[ "$FAIL" = "0" ]
