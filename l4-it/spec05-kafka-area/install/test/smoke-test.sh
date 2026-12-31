#!/usr/bin/env bash
# 스펙 05 수용 기준 연기 시험 (단일 노드 변형). 올리기 → 확인 → down -v 까지 한 번에 한다.
# 공용 잠금 아래에서 실행한다 (CONVENTIONS §2):
#   flock /tmp/iiot-docker.lock bash install/test/smoke-test.sh
# 환경변수: SMOKE_NO_UI=1 (화면 컨테이너 없이 API 만), SMOKE_KEEP=1 (끝나도 내리지 않음), SMOKE_NO_BUILD=1,
#           SMOKE_NO_RESTART=1 (S5-14 의 브로커 재시작 확인을 건너뜀), IIOT_KAFKA_SUBNET (Docker 주소 풀이 찼을 때)
# v1.1: 콘솔이 원본(카탈로그)을 고치므로 카탈로그 사본으로 돌린다. 주기·기준은 시험용으로 줄인다 (S5-13–22).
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
BS="kafka-d01.hhi.local:9093"
CAT="$TMP/catalog"
cp -r "$INSTALL/../catalog" "$CAT"; rm -f "$CAT/sites.yaml"
TUNABLES="IIOT_CATALOG_DIR_HOST DRIFT_INTERVAL_S USAGE_SAMPLE_S USAGE_MIN_SAMPLES USAGE_MIN_BYTES RETIRE_IDLE_S DECOMMISSION_QUIET_S"
export IIOT_CATALOG_DIR_HOST="$CAT" DRIFT_INTERVAL_S=10 USAGE_SAMPLE_S=10 USAGE_MIN_SAMPLES=3 USAGE_MIN_BYTES=1 RETIRE_IDLE_S=25 DECOMMISSION_QUIET_S=5

dc() { (cd "$INSTALL/compose" && docker compose --env-file .env "$@"); }
ok()   { PASS=$((PASS+1)); echo "  [PASS] $*"; }
bad()  { FAIL=$((FAIL+1)); echo "  [FAIL] $*"; }
step() { echo; echo "=== $* ==="; }
expect() { # 설명 실제 기대
  if [ "$2" = "$3" ]; then ok "$1 ($2)"; else bad "$1: 기대 $3, 실제 $2"; fi
}
# wait_alert RULE TARGET 초 → 발생할 때까지 기다린다 (손으로 평가를 부르지 않는다). 걸린 초를 WAITED 에 둔다
wait_alert() {
  local t0; t0=$(date +%s)
  while [ $(( $(date +%s) - t0 )) -lt "$3" ]; do
    call viewer GET "/api/alerts?state=FIRING"
    if [ "$(echo "$BODY" | jq -r --arg r "$1" --arg t "$2" '[.alerts[] | select(.rule==$r and .target==$t)] | length')" = "1" ]; then WAITED=$(( $(date +%s) - t0 )); return 0; fi
    sleep 2
  done
  WAITED=$(( $(date +%s) - t0 )); return 1
}
firing() { call viewer GET "/api/alerts?state=FIRING"; echo "$BODY" | jq -r --arg r "$1" '[.alerts[] | select(.rule==$r)] | length'; }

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

# 이 시험은 새 클러스터에서 시작하고 끝에 down -v 로 볼륨까지 지운다.
#   - iiot-kafka 스택이 떠 있으면 건드리지 않고 그만둔다 (통합 스택일 수 있다).
#   - 스택은 내려가 있는데 볼륨만 남아 있으면 알리고 지운 뒤 시작한다 (남은 데이터 위에서 돌리면 결과가 틀리고, 어차피 끝에 지워진다).
if [ -n "$(docker ps -q --filter label=com.docker.compose.project=iiot-kafka)" ]; then
  echo "iiot-kafka 스택이 떠 있습니다. 이 시험은 새 클러스터가 필요하고 끝에 볼륨까지 지웁니다. 먼저 내리세요 (install/iiot-kafka down)." >&2
  rm -rf "$TMP"; exit 2
fi
OLD_VOLUMES="$(docker volume ls -q --filter label=com.docker.compose.project=iiot-kafka)"
if [ -n "$OLD_VOLUMES" ]; then
  echo "이전 실행이 남긴 iiot-kafka 볼륨을 지우고 새로 시작합니다: $(echo $OLD_VOLUMES)"
  docker volume rm $OLD_VOLUMES >/dev/null || { echo "볼륨을 지우지 못했습니다" >&2; rm -rf "$TMP"; exit 2; }
fi

cleanup() {
  if [ "${SMOKE_KEEP:-0}" != "1" ]; then
    step "정리 (down -v)"
    dc --profile tools down -v --remove-orphans >/dev/null 2>&1
  fi
  # .env 가 지워질 사본을 가리키지 않게 기본값으로 다시 만든다
  for v in $TUNABLES; do unset "$v"; done
  "$INSTALL/iiot-kafka" render -f "$INSTALL/kafka-area.yaml" >/dev/null 2>&1
  rm -rf "$TMP"
}
trap cleanup EXIT

step "0. 설치 (./iiot-kafka install -f kafka-area.yaml)"
T0=$(date +%s)
"$INSTALL/iiot-kafka" render -f "$INSTALL/kafka-area.yaml" || exit 1
BUILD="--build"; [ "${SMOKE_NO_BUILD:-0}" = "1" ] && BUILD=""
up() { if [ "$NO_UI" = "1" ]; then dc up -d $BUILD kafka kafka-console-db kafka-console-api; else dc up -d $BUILD; fi; }
if ! up 2>"$TMP/up.log"; then
  cat "$TMP/up.log" >&2
  if grep -q "address pools" "$TMP/up.log" && [ -z "${IIOT_KAFKA_SUBNET:-}" ]; then
    echo "    Docker 기본 주소 풀이 찼습니다. 서브넷 10.212.5.0/24 를 직접 주고 다시 올립니다"
    export IIOT_KAFKA_SUBNET=10.212.5.0/24
    "$INSTALL/iiot-kafka" render -f "$INSTALL/kafka-area.yaml" || exit 1
    up || { bad "compose up"; exit 1; }
  else
    bad "compose up"; exit 1
  fi
fi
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

step "2. S5-02 사이트 온보딩 → 토픽 8개, 계정·ACL, 접속 패키지"
call operator POST /api/sites '{"site":"hhi-d01"}'
expect "잘못된 사이트 코드 거부" "$CODE" "400"
echo "    $(echo "$BODY" | jq -r '.message')"
call operator POST /api/sites "{\"site\":\"$SITE_A\"}"
expect "사이트 추가" "$CODE" "200"
echo "$BODY" | jq -r '.steps[] | "    \(.kind) \(.name): \(.status)"'
expect "사이트 토픽" "$(echo "$BODY" | jq -r '"\(.topicsPresent)/\(.topicsExpected)"')" "8/8"
expect "사이트 ACL (쓰기 7 + 읽기 4 + describe 4 + 그룹 2 + IdempotentWrite 1)" "$(echo "$BODY" | jq -r '"\(.aclsPresent)/\(.aclsExpected)"')" "18/18"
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
# S5-19 에서 쓸 "오래전에 끊긴 엣지" (이 뒤로 lifecycle 사건이 없다). 아래 생성기보다 먼저 돌려 가장 최근 레코드가 되지 않게 한다
testkit raw-gen --sites "$SITE_A" --edges 1 --edge-prefix OLD-EDGE- --tags 5 --duration-s 2 | grep summary | sed 's/^/    /'
OLD_EDGE_AT=$(date +%s)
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
testkit cmd-pub --dev --site "$SITE_A" --edge GEN-EDGE-001 --device PLC-01 > "$TMP/cmdpub.log" 2>&1
RC=$?       # 출력을 head 로 바로 자르면 파이프가 먼저 닫혀 종료 코드가 1 이 될 수 있다
head -1 "$TMP/cmdpub.log" | sed 's/^/    /'
expect "dev-test 계정으로 명령 발행" "$RC" "0"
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
call viewer GET "/api/audit?limit=500"
echo "$BODY" | jq -r 'reverse | .[] | "    \(.ts[11:19]) \(.actor)(\(.role)) \(.action) \(.target // "") → \(.result)\(if .reason then "  사유: " + .reason else "" end)"'
expect "감사 기록: 변경 동작" "$(echo "$BODY" | jq -r '[.[] | select(.result=="OK") | .action] | unique | join(",")')" "ACL_APPLY,ADMIN_CREDENTIAL_USE,ALERT_EVALUATE,CATALOG_APPLY,CATALOG_SOURCE_EDIT,INSTALL_APPLY,PACKAGE_EXPORT,RECORDS_EXPORT,SITE_ONBOARD,SITE_STOP"
expect "감사 기록: 거부된 시도" "$(echo "$BODY" | jq -r '[.[] | select(.result=="DENIED")] | length')" "4"

# =====================================================================================================
# v1.1 (스펙 05 §5.1, §5.2, §6.3, §6.6, §6.7) — S5-13 … S5-22
# =====================================================================================================

step "12. 콘솔의 계정: 평소 kafka-console(읽기 전용), 관리자 인증서는 동작하는 동안만 (§5, §5.2)"
call admin GET /api/install/check
expect "설치 점검: 콘솔의 평소 계정은 읽기 전용" "$(echo "$BODY" | jq -r '[.items[] | select(.id=="consolePrincipal")][0] | "\(.ok) \(.actual)"')" "true kafka-console 로 조회"
expect "설치 점검: 원본에 쓸 수 있음" "$(echo "$BODY" | jq -r '[.items[] | select(.id=="sourceWritable")][0].ok')" "true"
call admin GET /api/cluster/admin-use
echo "$BODY" | jq -r '.consoleSessions | reverse | .[] | "    \(.started_at[11:19]) \(.actor) \(.operation) \(.target) — \(.reason)"' | head -12
expect "관리자 인증서를 연 기록 = 감사 기록 ADMIN_CREDENTIAL_USE" "$(echo "$BODY" | jq -r '(.consoleSessions | length) > 0 and ([.consoleSessions[] | select(.reason == null or .ended_at == null)] | length) == 0')" "true"
KCLI_PRINCIPAL=kafka-console kafka_cli kafka-topics.sh --bootstrap-server $BS --command-config /tmp/cli.properties --create --topic console.should.fail --partitions 1 --replication-factor 1 >"$TMP/ro.log" 2>&1
if grep -q "AuthorizationException\|not authorized\|Authorization failed" "$TMP/ro.log"; then ok "kafka-console 계정으로 토픽 생성 → 브로커가 거부"; else bad "kafka-console 이 토픽을 만들 수 있음: $(tail -1 "$TMP/ro.log")"; fi
printf '{"partitions":[{"topic":"iiot.raw.%s","partition":0,"offset":1}],"version":1}\n' "$SITE_A" | dc exec -T kafka bash -c 'cat > /tmp/del-raw.json'
KCLI_PRINCIPAL=kafka-console-maint kafka_cli kafka-delete-records.sh --bootstrap-server $BS --command-config /tmp/cli.properties --offset-json-file /tmp/del-raw.json >"$TMP/maint.log" 2>&1
if grep -q "AuthorizationException\|not authorized" "$TMP/maint.log"; then ok "kafka-console-maint 계정으로 iiot.raw 레코드 삭제 → 브로커가 거부"; else bad "kafka-console-maint 이 raw 를 지울 수 있음: $(tail -2 "$TMP/maint.log")"; fi
testkit catalog-check --offline --production | tail -2 | sed 's/^/    /'
expect "운영 카탈로그 규칙 (kafka-console-maint 포함)" "${PIPESTATUS[0]}" "0"

step "13. S5-13·14·15 명령줄 도구로 직접 변경 → 어긋남 경보(주기 검사) → 화면에서 되돌리기"
T1=$(date +%s)
kafka_cli kafka-configs.sh --bootstrap-server $BS --command-config /tmp/cli.properties --alter --entity-type topics --entity-name "iiot.raw.$SITE_A" --add-config retention.ms=3600000 2>&1 | tail -1 | sed 's/^/    /'
kafka_cli kafka-acls.sh --bootstrap-server $BS --command-config /tmp/cli.properties --add --allow-principal User:c09-ingest --operation Write --topic iiot.cmd.result >/dev/null 2>&1
kafka_cli kafka-acls.sh --bootstrap-server $BS --command-config /tmp/cli.properties --add --allow-principal User:intruder --operation Read --topic "iiot.raw.$SITE_A" >/dev/null 2>&1
kafka_cli kafka-configs.sh --bootstrap-server $BS --command-config /tmp/cli.properties --alter --entity-type brokers --entity-default --add-config min.insync.replicas=2 2>&1 | tail -1 | sed 's/^/    /'
if wait_alert CATALOG_DRIFT topics 120; then ok "S5-13 토픽 보존 기간 변경 → 어긋남 경보 (주기 검사, 변경 뒤 $(( $(date +%s) - T1 ))초 — 기준 5분 이내)"; else bad "S5-13 CATALOG_DRIFT|topics 경보가 ${WAITED}초 안에 나지 않음"; fi
echo "    $(echo "$BODY" | jq -r '.alerts[] | select(.rule=="CATALOG_DRIFT" and .target=="topics") | .message')"
if wait_alert CATALOG_DRIFT acls 60; then ok "S5-15 원본에 없는 ACL → 어긋남 경보"; else bad "S5-15 CATALOG_DRIFT|acls 경보 없음"; fi
if wait_alert CLUSTER_BASELINE_DRIFT cluster 60; then ok "S5-14 클러스터 기준(min.insync.replicas) 변경 → 클러스터 기준 어긋남 경보"; else bad "S5-14 CLUSTER_BASELINE_DRIFT 경보 없음"; fi
echo "    $(echo "$BODY" | jq -r '.alerts[] | select(.rule=="CLUSTER_BASELINE_DRIFT") | .message')"
# S5-13 되돌리기
call admin GET /api/catalog/diff
expect "S5-13 K3 차이 (CONFIG_DIFF retention.ms)" "$(echo "$BODY" | jq -r '[.drift[] | "\(.kind) \(.key) \(.expected)<-\(.actual)"] | join(",")')" "CONFIG_DIFF retention.ms 604800000<-3600000"
call admin POST /api/catalog/apply "{\"topics\":[\"iiot.raw.$SITE_A\"]}"
expect "S5-13 화면에서 되돌리기" "$CODE $(echo "$BODY" | jq -r '"\(.applied) \(.results[0].before)->\(.results[0].after) 남은차이=\(.remaining|length)"')" "200 1 3600000->604800000 남은차이=0"
call admin GET "/api/topics/iiot.raw.$SITE_A"
expect "S5-13 되돌린 뒤 실제 retention.ms" "$(echo "$BODY" | jq -r '.configs["retention.ms"]')" "604800000"
# S5-15 회수
call admin GET /api/acls
echo "$BODY" | jq -r '.drift[] | "    \(.kind)/\(.category) User:\(.rule.principal) \(.rule.operation) \(.rule.resourceType):\(.rule.resourceName)"'
expect "S5-15 어긋남으로 표시 (넓어진 권한, 원본에 없는 계정)" "$(echo "$BODY" | jq -r '[.drift[] | "\(.rule.principal):\(.category)"] | sort | join(",")')" "c09-ingest:WIDENED,intruder:UNKNOWN_PRINCIPAL"
call admin POST /api/acls/apply '{"removeExtra":true}'
expect "S5-15 회수" "$CODE $(echo "$BODY" | jq -r '"삭제 \(.deletedCount) 남은차이=\(.remaining|length)"')" "200 삭제 2 남은차이=0"
call admin GET /api/acls
expect "S5-15 회수 뒤 ACL 차이" "$(echo "$BODY" | jq -r '.driftCount')" "0"
# S5-14 되돌리기 (동적 설정)
call admin GET /api/cluster/diff
echo "$BODY" | jq -c '.drift[]' | sed 's/^/    /'
expect "S5-14 K1 클러스터 기준 차이" "$(echo "$BODY" | jq -r '[.drift[] | "\(.key)=\(.actual) 기준 \(.expected) \(.scope) revertible=\(.revertible)"] | join(",")')" "min.insync.replicas=2 기준 1 CLUSTER_DEFAULT revertible=true"
call operator POST /api/cluster/diff/revert '{}'
expect "operator 는 클러스터 기준을 되돌릴 수 없음" "$CODE" "403"
call admin POST /api/cluster/diff/revert '{"reason":"smoke: 기준 복구"}'
expect "S5-14 화면에서 되돌리기" "$CODE $(echo "$BODY" | jq -r '"되돌림 \(.reverted|length) \(.reverted[0].before)->\(.reverted[0].after) 남은차이=\(.driftCount)"')" "200 되돌림 1 2->1 남은차이=0"
call operator POST /api/alerts/evaluate
expect "되돌린 뒤 어긋남 경보 해소" "$(firing CATALOG_DRIFT)/$(firing CLUSTER_BASELINE_DRIFT)" "0/0"
# 토픽 자동 생성(auto.create.topics.enable)은 브로커의 정적 설정이다. 동적으로 켤 수 있는지 먼저 본다
kafka_cli kafka-configs.sh --bootstrap-server $BS --command-config /tmp/cli.properties --alter --entity-type brokers --entity-default --add-config auto.create.topics.enable=true >"$TMP/autocreate.log" 2>&1
AUTO_DYNAMIC=$?
echo "    auto.create.topics.enable 동적 변경 시도: $(tail -1 "$TMP/autocreate.log" | cut -c1-160)"
call admin GET /api/cluster/diff
if [ "$(echo "$BODY" | jq -r '[.drift[] | select(.key=="auto.create.topics.enable")] | length')" != "0" ]; then
  call admin POST /api/cluster/diff/revert '{"keys":["auto.create.topics.enable"],"reason":"smoke"}'
  expect "S5-14 토픽 자동 생성(동적으로 켜짐) → 되돌리기" "$(echo "$BODY" | jq -r '.driftCount')" "0"
  AUTO_VIA_RESTART=0
else
  echo "    브로커가 동적 변경을 받지 않음 → 정적 설정이다. 브로커를 그 설정으로 다시 띄우는 확인은 맨 끝(22단계)에서 한다"
  AUTO_VIA_RESTART=1
fi

step "14. S5-16·17 오프셋 재설정 (admin, 멤버 0명인 그룹만, bridge-* 제외)"
NOW=$(( $(date +%s) * 1000 ))
call admin POST "/api/groups/bridge-$SITE_A/offsets/preview" "{\"toTimestamp\":$((NOW-3600000))}"
expect "S5-16 bridge-* 그룹 → 거부" "$CODE $(echo "$BODY" | jq -r '.code')" "409 BRIDGE_GROUP"
echo "    $(echo "$BODY" | jq -r '.message')"
( KCLI_PRINCIPAL=c09-ingest kafka_cli kafka-console-consumer.sh --bootstrap-server $BS --consumer.config /tmp/cli.properties \
    --topic "iiot.raw.$SITE_A" --group c09-live --timeout-ms 25000 >/dev/null 2>&1 ) &
LIVE=$!
for i in $(seq 1 15); do
  call viewer GET "/api/groups?fresh=true"
  [ "$(echo "$BODY" | jq -r '[.[] | select(.groupId=="c09-live" and .members > 0)] | length')" = "1" ] && break
  sleep 2
done
call admin POST /api/groups/c09-live/offsets/preview "{\"toTimestamp\":$((NOW-3600000))}"
expect "S5-16 멤버가 있는 그룹 → 거부 (미리 보기)" "$CODE $(echo "$BODY" | jq -r '.code')" "409 GROUP_ACTIVE"
echo "    $(echo "$BODY" | jq -r '.message')"
call admin POST /api/groups/c09-live/offsets/reset "{\"toTimestamp\":$((NOW-3600000)),\"reason\":\"smoke\"}"
expect "S5-16 멤버가 있는 그룹 → 거부 (실행)" "$CODE $(echo "$BODY" | jq -r '.code')" "409 GROUP_ACTIVE"
call operator POST /api/groups/c09-smoke/offsets/preview "{\"toTimestamp\":$((NOW-3600000))}"
expect "operator 는 오프셋 재설정 불가" "$CODE" "403"
call viewer GET /api/groups/c09-smoke/lag
BEFORE_SUM=$(echo "$BODY" | jq -r '[.partitions[].committed] | add')
expect "c09-smoke 는 정지한 그룹 (멤버 0명)" "$(echo "$BODY" | jq -r '.members')" "0"
call admin POST /api/groups/c09-smoke/offsets/preview "{\"toTimestamp\":$((NOW-3600000))}"
expect "S5-17 미리 보기" "$CODE" "200"
echo "$BODY" | jq -c '{rereadTotal, skippedTotal, lossTotal, impact}' | sed 's/^/    /'
REREAD=$(echo "$BODY" | jq -r '.rereadTotal'); TOKEN=$(echo "$BODY" | jq -r '.confirmToken')
expect "S5-17 다시 읽을 건수 표시 (= 그룹이 읽은 건수 $BEFORE_SUM), 건너뛰는 건수 0" "$REREAD/$(echo "$BODY" | jq -r '.skippedTotal')" "$BEFORE_SUM/0"
if [ "$REREAD" -gt 0 ]; then ok "S5-17 다시 읽을 건수 > 0 ($REREAD)"; else bad "다시 읽을 건수가 0"; fi
call admin POST /api/groups/c09-smoke/offsets/reset "{\"toTimestamp\":$((NOW-3600000)),\"confirmToken\":\"$TOKEN\"}"
expect "사유 없이 실행 → 거부" "$CODE $(echo "$BODY" | jq -r '.code')" "400 REASON_REQUIRED"
call admin POST /api/groups/c09-smoke/offsets/reset "{\"toTimestamp\":$((NOW-3600000)),\"reason\":\"smoke: 1시간 전부터 다시 처리\"}"
expect "확인 없이 실행 → 영향 범위와 토큰을 돌려주고 거부" "$CODE $(echo "$BODY" | jq -r '"\(.code) \(.impact.rereadTotal)"')" "409 CONFIRM_REQUIRED $REREAD"
call admin POST /api/groups/c09-smoke/offsets/reset "{\"toTimestamp\":$((NOW-3600000)),\"reason\":\"smoke: 1시간 전부터 다시 처리\",\"confirmToken\":\"$TOKEN\"}"
expect "S5-17 실행" "$CODE $(echo "$BODY" | jq -r '.applied')" "200 true"
call viewer GET /api/groups/c09-smoke/lag
expect "S5-17 실행 뒤 그룹 위치 = 옮긴 위치 (커밋 합 0, 랙 = 전체)" "$(echo "$BODY" | jq -r '"\([.partitions[].committed] | add) \(.totalLag == ([.partitions[].endOffset] | add))"')" "0 true"
KCLI_PRINCIPAL=c09-ingest kafka_cli kafka-console-consumer.sh --bootstrap-server $BS --consumer.config /tmp/cli.properties \
  --topic "iiot.raw.$SITE_A" --group c09-smoke --max-messages 3 --timeout-ms 15000 --property print.offset=true --property print.partition=true >"$TMP/resume.out" 2>/dev/null
if grep -aq "Offset:0" "$TMP/resume.out"; then ok "S5-17 그 위치에서 재개 (그룹이 오프셋 0 부터 다시 읽음)"; else bad "재개 위치 확인 실패: $(grep -ao 'Partition:[0-9]*.Offset:[0-9]*' "$TMP/resume.out" | head -3 | tr '\n' ' ')"; fi
call viewer GET /api/groups/c09-smoke/lag
call admin POST /api/groups/c09-smoke/offsets/preview "{\"toTimestamp\":$(( $(date +%s) * 1000 ))}"
expect "앞으로 건너뛰면 건너뛰는 건수를 유실로 표시" "$(echo "$BODY" | jq -r '(.skippedTotal > 0) and (.lossTotal == .skippedTotal) and (.impact | join(" ") | contains("유실"))')" "true"
echo "    $(echo "$BODY" | jq -r '.impact | join(" / ")')"
call viewer GET "/api/audit?limit=20&action=OFFSET_RESET"
expect "감사 기록 OFFSET_RESET (사유, 변경 전후)" "$(echo "$BODY" | jq -r '[.[] | select(.result=="OK")][0] | "\(.reason) \((.detail|fromjson).changes | length > 0) \((.detail|fromjson).changes[0] | has("before") and has("after"))"')" "smoke: 1시간 전부터 다시 처리 true true"
expect "감사 기록: 거부된 오프셋 재설정" "$(echo "$BODY" | jq -r '[.[] | select(.result=="DENIED") | (.detail|fromjson).code] | unique | join(",")')" "BRIDGE_GROUP,GROUP_ACTIVE"
wait $LIVE 2>/dev/null

step "15. S5-18 레코드 삭제 (DLQ 는 성공과 감사 기록, raw 는 거부)"
printf 'dlqReason:SCHEMA_INVALID,edgeNodeId:GEN-EDGE-001\tbad-1\ndlqReason:SCHEMA_INVALID,edgeNodeId:GEN-EDGE-001\tbad-2\ndlqReason:SCHEMA_INVALID,edgeNodeId:GEN-EDGE-002\tbad-3\ndlqReason:DECODE_FAILED,edgeNodeId:GEN-EDGE-001\tbad-4\ndlqReason:DECODE_FAILED,edgeNodeId:GEN-EDGE-002\tbad-5\n' \
  | KCLI_PRINCIPAL=c09-ingest kafka_cli kafka-console-producer.sh --bootstrap-server $BS --producer.config /tmp/cli.properties --topic "iiot.dlq.$SITE_A" --property parse.headers=true >/dev/null 2>"$TMP/dlqprod.log"
expect "DLQ 시험 레코드 5건 쓰기 (c09-ingest 계정)" "$?" "0"
sleep 1
NOW=$(( $(date +%s) * 1000 ))
call operator GET "/api/dlq/summary?site=$SITE_A"
expect "DLQ 집계" "$(echo "$BODY" | jq -r '"\(.total) \([.byReason[] | "\(.reason)=\(.count)"] | join(","))"')" "5 SCHEMA_INVALID=3,DECODE_FAILED=2"
call admin POST /api/dlq/purge "{\"site\":\"$SITE_A\",\"topic\":\"iiot.raw.$SITE_A\",\"before\":$NOW,\"reason\":\"smoke\"}"
expect "S5-18 raw 삭제 → 거부" "$CODE $(echo "$BODY" | jq -r '.code')" "400 PURGE_NOT_ALLOWED"
echo "    $(echo "$BODY" | jq -r '.message')"
call operator POST /api/dlq/purge "{\"site\":\"$SITE_A\",\"before\":$NOW,\"reason\":\"smoke\"}"
expect "operator 는 레코드 삭제 불가" "$CODE" "403"
call admin POST /api/dlq/purge "{\"site\":\"$SITE_A\",\"before\":$((NOW+86400000)),\"reason\":\"smoke\"}"
expect "미래 시각 → 거부 (지정 시각 이전만)" "$CODE $(echo "$BODY" | jq -r '.code')" "400 PURGE_NOT_ALLOWED"
call admin POST /api/dlq/purge "{\"site\":\"$SITE_A\",\"before\":$NOW}"
expect "사유 없음 → 거부" "$CODE $(echo "$BODY" | jq -r '.code')" "400 REASON_REQUIRED"
call admin POST /api/dlq/purge "{\"site\":\"$SITE_A\",\"before\":$NOW,\"reason\":\"smoke: 원인 수정 뒤 정리\"}"
expect "영향 범위 먼저 (삭제 건수, 사유별 건수)" "$CODE $(echo "$BODY" | jq -r '"\(.code) \(.impact.records) \(.impact.byReason | to_entries | map("\(.key)=\(.value)") | join(","))"')" "409 CONFIRM_REQUIRED 5 DECODE_FAILED=2,SCHEMA_INVALID=3"
TOKEN=$(echo "$BODY" | jq -r '.confirmToken')
call admin POST /api/dlq/purge "{\"site\":\"$SITE_A\",\"before\":$NOW,\"reason\":\"smoke: 원인 수정 뒤 정리\",\"confirmToken\":\"$TOKEN\"}"
expect "S5-18 DLQ 삭제" "$CODE $(echo "$BODY" | jq -r '.deleted')" "200 5"
call operator GET "/api/dlq/summary?site=$SITE_A"
expect "삭제 뒤 DLQ 집계" "$(echo "$BODY" | jq -r '.total')" "0"
call viewer GET "/api/audit?limit=20"
expect "S5-18 감사 기록: 사유별 건수가 삭제보다 먼저 남음" "$(echo "$BODY" | jq -r '([.[] | select(.action=="RECORDS_PURGE_COUNTS")][0]) as $c | ([.[] | select(.action=="RECORDS_PURGE" and .result=="OK")][0]) as $p | "\($c.id < $p.id) \(($c.detail|fromjson).byReason.SCHEMA_INVALID) \(($p.detail|fromjson).principal) \($p.reason)"')" "true 3 kafka-console-maint smoke: 원인 수정 뒤 정리"
call admin POST /api/unmapped/purge "{\"site\":\"$SITE_A\",\"before\":$NOW,\"reason\":\"smoke\"}"
expect "미매핑 삭제 경로 (빈 토픽 → 영향 0건)" "$CODE $(echo "$BODY" | jq -r '"\(.code) \(.impact.records)"')" "409 CONFIRM_REQUIRED 0"

step "16. S5-19 폐기 엣지의 키 정리, S5-20 키 흐름 추적"
testkit raw-gen --sites "$SITE_A" --edges 2 --devices 1 --tags 200 --period-ms 250 --duration-s 8 | grep summary | sed 's/^/    /'
call admin POST "/api/edges/$SITE_A/GEN-EDGE-001/retire" '{"reason":"smoke"}'
expect "S5-19 방금까지 살아 있던 엣지 → 거부" "$CODE $(echo "$BODY" | jq -r '.code')" "409 EDGE_ACTIVE"
echo "    $(echo "$BODY" | jq -r '.message')"
while [ $(( $(date +%s) - OLD_EDGE_AT )) -lt 27 ]; do sleep 1; done
call operator POST "/api/edges/$SITE_A/OLD-EDGE-001/retire" '{"reason":"smoke"}'
expect "operator 는 키 정리 불가" "$CODE" "403"
call admin POST "/api/edges/$SITE_A/OLD-EDGE-001/retire" '{"reason":"smoke: 엣지 철거"}'
expect "S5-19 조건 충족(시험 기준 25초, 운영 7일) → 정리할 key 를 먼저 보여줌" "$CODE $(echo "$BODY" | jq -r '"\(.code) \([.impact.keys[].key] | join(","))"')" "409 CONFIRM_REQUIRED OLD-EDGE-001,OLD-EDGE-001/PLC-01"
TOKEN=$(echo "$BODY" | jq -r '.confirmToken')
call admin POST "/api/edges/$SITE_A/OLD-EDGE-001/retire" "{\"reason\":\"smoke: 엣지 철거\",\"confirmToken\":\"$TOKEN\"}"
expect "S5-19 빈 값 기록 (kafka-console-maint)" "$CODE $(echo "$BODY" | jq -r '.tombstones | length')" "200 2"
echo "$BODY" | jq -c '.tombstones[]' | sed 's/^/    /'
call operator GET "/api/records?topic=iiot.device.birth.$SITE_A&key=OLD-EDGE-001&limit=20"
expect "birth 토픽에 그 엣지 key 의 빈 값 레코드 2건" "$(echo "$BODY" | jq -r '[.records[] | select(.format=="tombstone") | .key] | sort | join(",")')" "OLD-EDGE-001,OLD-EDGE-001/PLC-01"
call operator GET "/api/trace?site=$SITE_A&key=OLD-EDGE-001/PLC-01"
expect "정리 뒤 그 엣지의 최신 BIRTH (콘솔이 보는 값)" "$(echo "$BODY" | jq -r '.birth.present')" "false"
call admin POST "/api/edges/$SITE_A/OLD-EDGE-001/retire" '{"reason":"smoke: 다시"}'
expect "다시 부르면 정리할 key 가 없음" "$(echo "$BODY" | jq -r '.impact.keys | length')" "0"
echo "    (compact 정리가 실제로 돌아 레코드가 사라지는 것은 기다려 보지 않는다 — 세그먼트가 닫히고 delete.retention.ms 가 지나야 한다)"
call viewer GET "/api/trace?site=$SITE_A&key=GEN-EDGE-001/PLC-01"
expect "viewer 는 키 흐름 추적 불가 (K7 최소 역할 operator)" "$CODE" "403"
call operator GET "/api/trace?site=$SITE_A&key=GEN-EDGE-001/PLC-01"
expect "S5-20 키 흐름 추적" "$CODE" "200"
TRACE="$BODY"
echo "$TRACE" | jq -c '{partition: .partition.partition, of: .partition.partitions, raw: .raw.count, seqGapTotal: .raw.seqGapTotal, birth: .birth.present, lastConnect: .lifecycle.lastConnect.type, lastDisconnect: .lifecycle.lastDisconnect.type, health: (.health.lastAt != null), groups: [.groups[] | "\(.groupId)@\(.committed) lag \(.lag)"], downstream: [.downstream[] | "\(.topic | split(".")[1])=\(.arrived)"]}' | sed 's/^/    /'
echo "$TRACE" | jq -c '.raw.records[0]' | sed 's/^/    /'
call operator GET "/api/records?topic=iiot.raw.$SITE_A&key=GEN-EDGE-001/PLC-01&limit=1"
expect "S5-20 파티션 (key 해시) = 실제 레코드의 파티션" "$(echo "$TRACE" | jq -r '.partition.partition')" "$(echo "$BODY" | jq -r '.records[0].partition')"
if [ "$(echo "$TRACE" | jq -r '.raw.count > 0 and .raw.count <= 200')" = "true" ]; then ok "S5-20 최근 머리 정보 $(echo "$TRACE" | jq -r '.raw.count')건 (최대 200)"; else bad "머리 정보 없음"; fi
expect "S5-20 머리 정보의 항목" "$(echo "$TRACE" | jq -r '.raw.records[0] | keys | join(",")')" "brokerRecvTs,collectDelayMs,msgType,offset,partition,seq,seqGap,size,timestamp"
expect "S5-20 그룹별 위치와 랙 (c09-smoke)" "$(echo "$TRACE" | jq -r '[.groups[] | select(.groupId=="c09-smoke") | has("committed") and has("lag")] | join(",")')" "true"
expect "S5-20 BIRTH·접속 사건·헬스" "$(echo "$TRACE" | jq -r '"\(.birth.present) \(.lifecycle.lastConnect != null) \(.health.lastAt != null) \(.downstream | length)"')" "true true true 3"
expect "S5-20 값은 표시하지 않음 (메트릭 이름·값·alias 가 응답 어디에도 없음)" "$(echo "$TRACE" | jq -r '[.. | objects | keys[] | select(. == "metrics" or . == "value" or . == "name" or . == "alias" or . == "names")] | length')/$(echo "$TRACE" | grep -c 'gen/tag_')" "0/0"
expect "seq 건너뜀 (생성기는 유실이 없다. 같은 엣지의 헬스 메시지는 빼고 센다)" "$(echo "$TRACE" | jq -r '.raw.seqGapTotal')" "0"

step "17. S5-22 인증서 만료 30일 전, 관리자 계정 사용 → 경보 / K1 버전·인증서"
call admin GET "/api/cluster/info?fresh=true"
echo "$BODY" | jq -c '.kafka' | sed 's/^/    /'
echo "$BODY" | jq -r '.certificates[] | "    \(.kind) \(.name): \(if .notAfter then (.notAfter/1000|todate) else "-" end) \(.daysLeft // "-")일 [\(.state)] (\(.source))"'
if [ "$(echo "$BODY" | jq -r '.kafka.version != null')" = "true" ]; then ok "K1 Kafka 버전 표시 ($(echo "$BODY" | jq -r '.kafka.version'), 이미지 $(echo "$BODY" | jq -r '.kafka.image'))"; else bad "Kafka 버전 없음: $(echo "$BODY" | jq -c '.kafka')"; fi
expect "K1 브로커 리스너 인증서 만료일 (TLS 접속으로 읽음)" "$(echo "$BODY" | jq -r '[.certificates[] | select(.kind=="BROKER_LISTENER" and .notAfter != null)] | length')" "1"
expect "K1 스키마 레지스트리 (이 설치에는 없음)" "$(echo "$BODY" | jq -r '.schemaRegistry.configured')" "false"
call operator GET "/api/sites/$SITE_A"
expect "K4 브리지 인증서 만료일 (설정 경로 = 개발 PKI)" "$(echo "$BODY" | jq -r '"\(.bridgeCert.source) \(.bridgeCert.state)"')" "설정 경로 OK"
openssl ecparam -name prime256v1 -genkey -noout 2>/dev/null | openssl pkcs8 -topk8 -nocrypt -out "$TMP/soon.key" 2>/dev/null
openssl req -new -key "$TMP/soon.key" -subj "/OU=$SITE_A/CN=bridge-$SITE_A" -out "$TMP/soon.csr" 2>/dev/null
openssl x509 -req -in "$TMP/soon.csr" -CA "$REPO/shared/dev-pki/out/ca.crt" -CAkey "$REPO/shared/dev-pki/out/ca.key" -CAserial "$TMP/ca.srl" -CAcreateserial -days 10 -extfile "$TMP/ext.cnf" -out "$TMP/soon.crt" 2>/dev/null
call operator POST "/api/sites/$SITE_A/bridge-cert" "$(jq -n --rawfile pem "$TMP/client.crt" '{pem: $pem}')"
expect "다른 사이트의 인증서 등록 → 거부" "$CODE $(echo "$BODY" | jq -r '.code')" "400 CERT_CN_MISMATCH"
call operator POST "/api/sites/$SITE_A/bridge-cert" "$(jq -n --rawfile pem "$TMP/soon.crt" '{pem: $pem}')"
expect "만료 10일 남은 브리지 인증서 등록" "$CODE $(echo "$BODY" | jq -r '"\(.state) \(.daysLeft)"')" "200 WARN 9"
call operator POST /api/alerts/evaluate
call viewer GET "/api/alerts?state=FIRING"
echo "$BODY" | jq -r '.alerts[] | "    \(.rule) \(.target) [\(.severity)]: \(.message)"' | cut -c1-260
expect "S5-22 인증서 만료 경보 (30일 전부터)" "$(echo "$BODY" | jq -r --arg t "bridge-$SITE_A" '[.alerts[] | select(.rule=="CERT_EXPIRY" and .target==$t)] | length')" "1"
expect "S5-22 관리자 계정 사용 경보 (콘솔 밖에서 명령줄 도구로 쓴 것)" "$(echo "$BODY" | jq -r '[.alerts[] | select(.rule=="ADMIN_ACCOUNT_USE")] | length')" "1"
if [ "$(echo "$BODY" | jq -r --arg t "iiot.raw.$SITE_A" '[.alerts[] | select(.rule=="TOPIC_SIZE_SURGE" and .target==$t)] | length')" = "1" ]; then ok "토픽 크기 급증 경보 (iiot.raw.$SITE_A, 7일 평균의 2배 초과. 시험에서는 표본 10초 간격)"; else bad "TOPIC_SIZE_SURGE 경보 없음 (iiot.raw.$SITE_A)"; fi
CONSOLE_IP="$(dc exec -T kafka-console-api hostname -i | tr -d '\r' | awk '{print $1}')"
call admin GET /api/cluster/admin-use
echo "$BODY" | jq -r '.externalUse[] | "    \(.last_at[11:19]) \(.host) \(.request) ×\(.hits)  \(.sample)"' | head -8
echo "    감지 상태: $(echo "$BODY" | jq -r '.status'), 콘솔 주소 $CONSOLE_IP"
expect "콘솔 밖 사용만 잡힘 (콘솔이 관리자 인증서를 연 동작은 감사 기록에 있고 경보 대상이 아님)" "$(echo "$BODY" | jq -r --arg ip "$CONSOLE_IP" '"\((.externalUse | length) > 0) \([.externalUse[] | select(.host == $ip)] | length)"')" "true 0"

step "18. K3 토픽별 크기와 추세, 카탈로그 밖 토픽 삭제(승인 후), 파티션 초과 → 원본을 실제에 맞추기"
call viewer GET /api/topics/usage
echo "$BODY" | jq -r --arg t "iiot.raw.$SITE_A" '.[] | select(.topic==$t) | "    \(.topic): \(.sizeBytes)B, 7일 평균 \(.avg7dBytes)B (표본 \(.samples)), \(.ratio)배, 급증 \(.surge), 추세 \(.trend | length)점"'
expect "토픽별 크기와 추세" "$(echo "$BODY" | jq -r --arg t "iiot.raw.$SITE_A" '.[] | select(.topic==$t) | "\(.sizeBytes > 0) \(.samples > 0) \((.trend | length) > 0)"')" "true true true"
kafka_cli kafka-topics.sh --bootstrap-server $BS --command-config /tmp/cli.properties --create --topic manual.v11 --partitions 1 --replication-factor 1 >/dev/null 2>&1
kafka_cli kafka-topics.sh --bootstrap-server $BS --command-config /tmp/cli.properties --alter --topic iiot.registry.change --partitions 4 >/dev/null 2>&1
call admin POST /api/catalog/apply '{}'
expect "차이 적용은 카탈로그 밖 토픽을 지우지 않고 파티션도 줄이지 않음" "$(echo "$BODY" | jq -r '[.results[] | "\(.kind)=\(.status)"] | sort | join(",")')" "EXTRA=SKIPPED,PARTITION_EXCEEDS=SKIPPED"
call admin DELETE /api/topics/manual.v11 '{"reason":"smoke"}'
expect "승인자 없이 삭제 → 거부" "$CODE $(echo "$BODY" | jq -r '.code')" "409 TOPIC_DELETE_REFUSED"
call admin DELETE /api/topics/manual.v11 '{"reason":"smoke","approver":"admin"}'
expect "자기 승인 → 거부" "$CODE $(echo "$BODY" | jq -r '.code')" "409 TOPIC_DELETE_REFUSED"
call admin DELETE /api/topics/iiot.cmd.result '{"reason":"smoke","approver":"kim.manager"}'
expect "카탈로그 토픽 삭제 → 거부" "$CODE $(echo "$BODY" | jq -r '.code')" "409 TOPIC_DELETE_REFUSED"
call admin DELETE /api/topics/manual.v11 '{"reason":"smoke: 시험 토픽 정리","approver":"kim.manager"}'
expect "영향 범위 먼저" "$CODE $(echo "$BODY" | jq -r '"\(.code) \(.impact.topic) \(.impact.approver)"')" "409 CONFIRM_REQUIRED manual.v11 kim.manager"
TOKEN=$(echo "$BODY" | jq -r '.confirmToken')
call admin DELETE /api/topics/manual.v11 "{\"reason\":\"smoke: 시험 토픽 정리\",\"approver\":\"kim.manager\",\"confirmToken\":\"$TOKEN\"}"
expect "카탈로그 밖 토픽 삭제 (승인 후)" "$CODE $(echo "$BODY" | jq -r '.deleted')" "200 true"
call admin POST /api/catalog/partitions/accept '{"topic":"iiot.registry.change"}'
expect "사유 없이 원본 고치기 → 거부" "$CODE $(echo "$BODY" | jq -r '.code')" "400 REASON_REQUIRED"
call admin POST /api/catalog/partitions/accept '{"topic":"iiot.registry.change","reason":"smoke: 장애 대응으로 늘린 파티션을 원본에 반영"}'
expect "파티션 초과 → 원본(topics.yaml)을 실제에 맞춤" "$CODE $(echo "$BODY" | jq -r '"\(.entry) \(.before)->\(.after) 남은차이=\(.remaining|length)"')" "200 iiot.registry.change 3->4 남은차이=0"
expect "원본 파일이 실제로 바뀜" "$(grep -c 'name: iiot.registry.change, *partitions: 4,' "$CAT/topics.yaml")" "1"

step "19. S5-21 사이트 폐기 (admin): 토픽 8개와 계정·ACL 삭제, 카탈로그 차이 0건"
echo "    sites.yaml (폐기 전): $(grep -c 'code:' "$CAT/sites.yaml")개 — $(grep 'code:' "$CAT/sites.yaml" | tr -s ' ' | tr '\n' ' ')"
call admin DELETE "/api/sites/$SITE_A" '{"reason":"smoke","approver":"kim.manager"}'
expect "중지하지 않은 사이트 → 거부" "$CODE $(echo "$BODY" | jq -r '.code')" "409 SITE_NOT_STOPPED"
call operator DELETE "/api/sites/$SITE_B" '{"reason":"smoke","approver":"kim.manager"}'
expect "operator 는 사이트 폐기 불가" "$CODE" "403"
call admin DELETE "/api/sites/$SITE_B" '{"approver":"kim.manager"}'
expect "사유 없음 → 거부" "$CODE $(echo "$BODY" | jq -r '.code')" "400 REASON_REQUIRED"
call admin DELETE "/api/sites/$SITE_B" '{"reason":"smoke: 공장 이전"}'
expect "보존 기간(30일) 전인데 승인자 없음 → 거부" "$CODE $(echo "$BODY" | jq -r '.code')" "409 APPROVAL_REQUIRED"
echo "    $(echo "$BODY" | jq -r '.message')"
call admin DELETE "/api/sites/$SITE_B" '{"reason":"smoke: 공장 이전","approver":"kim.manager"}'
expect "영향 범위 먼저 (유입 0 확인 뒤)" "$CODE $(echo "$BODY" | jq -r '"\(.code) 토픽 \(.impact.topicsPresent) 보존 \(.impact.longestRetentionDays)일 전=\(.impact.beforeRetentionEnd)"')" "409 CONFIRM_REQUIRED 토픽 8 보존 30일 전=true"
echo "    레코드 $(echo "$BODY" | jq -c '.impact.records')"
TOKEN=$(echo "$BODY" | jq -r '.confirmToken')
call admin DELETE "/api/sites/$SITE_B" "{\"reason\":\"smoke: 공장 이전\",\"approver\":\"kim.manager\",\"confirmToken\":\"$TOKEN\"}"
expect "S5-21 사이트 폐기" "$CODE $(echo "$BODY" | jq -r '"\(.deletedTopics | length) \(.followUp.kind)"')" "200 8 PKI_REVOKE"
echo "    후속 조치: $(echo "$BODY" | jq -r '.followUp.note')"
call viewer GET /api/topics
expect "S5-21 사이트 토픽 8개 삭제" "$(echo "$BODY" | jq -r --arg s "$SITE_B" '[.[] | select(.name | endswith($s))] | length')" "0"
call admin GET /api/acls
expect "S5-21 bridge 계정·ACL 삭제, ACL 차이 0건" "$(echo "$BODY" | jq -r --arg p "bridge-$SITE_B" '"\([.principals[] | select(.name==$p)] | length) \(.driftCount)"')" "0 0"
call admin GET /api/catalog/diff
expect "S5-21 카탈로그 차이 0건, 사이트 목록에서 빠짐" "$(echo "$BODY" | jq -r '"\(.driftCount) \(.sites | join(","))"')" "0 $SITE_A"
expect "원본(sites.yaml)에서도 빠짐" "$(grep 'code:' "$CAT/sites.yaml" | tr -s ' ' | tr '\n' ' ')" " - { code: $SITE_A, status: active } "
call operator GET /api/sites/followups
expect "PKI 폐기 요청이 후속 조치로 남음" "$(echo "$BODY" | jq -r '[.[] | select(.kind=="PKI_REVOKE" and .done_at == null) | .target] | join(",")')" "bridge-$SITE_B"
testkit catalog-check --area /etc/iiot-kafka/kafka-area.yaml --overlay acls.dev.yaml | tail -4 | sed 's/^/    /'
expect "검사기 (읽기 전용 계정, sites.yaml 기준) 종료 코드" "${PIPESTATUS[0]}" "0"
call viewer GET "/api/audit?limit=500"
echo "$BODY" | jq -r '[.[] | select(.result=="OK") | .action] | group_by(.) | map("\(.[0])×\(length)") | join(", ")' | fold -w 150 | sed 's/^/    /'
expect "감사 기록: v1.1 동작" "$(echo "$BODY" | jq -r '[.[] | select(.result=="OK") | .action] | unique - ["ACL_APPLY","ADMIN_CREDENTIAL_USE","ALERT_EVALUATE","CATALOG_APPLY","INSTALL_APPLY","PACKAGE_EXPORT","RECORDS_EXPORT","SITE_ONBOARD","SITE_STOP"] | join(",")')" "BRIDGE_CERT_REGISTER,CATALOG_SOURCE_EDIT,CLUSTER_REVERT,EDGE_RETIRE,OFFSET_RESET,RECORDS_PURGE,RECORDS_PURGE_COUNTS,SITE_DECOMMISSION,TOPIC_DELETE"
expect "관리자 인증서를 연 동작은 모두 사유와 함께 남음" "$(echo "$BODY" | jq -r '[.[] | select(.action=="ADMIN_CREDENTIAL_USE" and (.reason == null or .reason == ""))] | length')" "0"
echo "    관리자 인증서를 연 동작: $(echo "$BODY" | jq -r '[.[] | select(.action=="ADMIN_CREDENTIAL_USE") | (.detail|fromjson).operation] | group_by(.) | map("\(.[0])×\(length)") | join(", ")')"

step "20. 화면"
if [ "$NO_UI" = "1" ]; then
  echo "    (SMOKE_NO_UI=1 — 건너뜀)"
else
  expect "화면 index.html (호스트 3002)" "$(curl -s -o /dev/null -w '%{http_code}' http://localhost:3002/)" "200"
  expect "OpenAPI 문서 (/api/docs)" "$(curl -s -o /dev/null -w '%{http_code}' http://localhost:3002/api/docs)" "200"
  expect "화면 라우트 새로고침 (/records)" "$(curl -s -o /dev/null -w '%{http_code}' http://localhost:3002/records)" "200"
fi

# 이전 판(v1.0)에서 올라오는 길도 본다: 맨 처음 설치 점검은 kafka-console 권한 적용 전이라 관리자 인증서로 했어야 한다
call viewer GET "/api/audit?limit=500&action=ADMIN_CREDENTIAL_USE"
expect "카탈로그 적용 전의 설치 점검은 관리자 인증서로 하고 기록됨" "$(echo "$BODY" | jq -r '[.[] | select((.detail|fromjson).operation=="INSTALL_CHECK")] | length > 0')" "true"

step "21. S5-14 토픽 자동 생성을 켬 (브로커 정적 설정) → 클러스터 기준 어긋남 경보"
if [ "${AUTO_VIA_RESTART:-0}" != "1" ]; then
  echo "    (13단계에서 동적 설정으로 확인함)"
elif [ "${SMOKE_NO_RESTART:-0}" = "1" ]; then
  echo "    (SMOKE_NO_RESTART=1 — 건너뜀)"
else
  wait_kafka() { for i in $(seq 1 40); do [ "$(dc ps --format '{{.Health}}' kafka 2>/dev/null)" = "healthy" ] && return 0; sleep 2; done; return 1; }
  KAFKA_AUTO_CREATE_TOPICS=true dc up -d kafka >/dev/null 2>&1; wait_kafka
  expect "브로커를 auto.create.topics.enable=true 로 다시 띄움" "$?" "0"
  for i in $(seq 1 20); do
    call admin GET /api/cluster/diff
    [ "$CODE" = "200" ] && [ "$(echo "$BODY" | jq -r '.driftCount')" != "0" ] && break
    sleep 3
  done
  expect "S5-14 K1 클러스터 기준 차이 (토픽 자동 생성 켜짐)" "$(echo "$BODY" | jq -r '[.drift[] | "\(.key)=\(.actual) \(.scope) revertible=\(.revertible)"] | join(",")')" "auto.create.topics.enable=true STATIC revertible=false"
  if wait_alert CLUSTER_BASELINE_DRIFT cluster 90; then ok "S5-14 클러스터 기준 어긋남 경보 (주기 검사, ${WAITED}초)"; else bad "S5-14 CLUSTER_BASELINE_DRIFT 경보 없음"; fi
  echo "    $(echo "$BODY" | jq -r '.alerts[] | select(.rule=="CLUSTER_BASELINE_DRIFT") | .message')"
  call admin POST /api/cluster/diff/revert '{"reason":"smoke"}'
  expect "정적 설정은 콘솔이 되돌릴 수 없다고 알림" "$CODE $(echo "$BODY" | jq -r '"\(.reverted|length) \(.notRevertible|length) \(.driftCount)"')" "200 0 1 1"
  echo "    $(echo "$BODY" | jq -r '.notRevertible[0].hint')"
  dc up -d kafka >/dev/null 2>&1; wait_kafka      # 설치 설정(kafka-area.yaml → .env)대로 다시 띄운다 = 원본으로 되돌리기
  for i in $(seq 1 20); do
    call admin GET /api/cluster/diff
    [ "$CODE" = "200" ] && [ "$(echo "$BODY" | jq -r '.driftCount')" = "0" ] && break
    sleep 3
  done
  expect "S5-14 설치 설정으로 다시 띄운 뒤 클러스터 기준 차이" "$CODE $(echo "$BODY" | jq -r '.driftCount')" "200 0"
  call operator POST /api/alerts/evaluate
  expect "경보 해소" "$(firing CLUSTER_BASELINE_DRIFT)" "0"
  call operator GET "/api/records?topic=iiot.raw.$SITE_A&limit=1"
  expect "재시작 뒤 데이터와 조회 유지" "$CODE $(echo "$BODY" | jq -r '.records | length')" "200 1"
fi

step "자원 사용"
docker stats --no-stream --format '    {{.Name}}  {{.MemUsage}}' $(dc ps -q) 2>/dev/null

echo
echo "결과: PASS $PASS, FAIL $FAIL"
[ "$FAIL" = "0" ]
