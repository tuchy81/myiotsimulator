#!/usr/bin/env bash
# 허브 서비스 DB·REST 연기 시험 (Kafka 없이). Flyway(PostgreSQL), C13 초기 데이터·바인딩 규칙, C11 섀도, C14 upsert SQL(ON CONFLICT),
# C09 의 C13 바인딩 읽기, C12 점검 API 를 실제 PostgreSQL 과 컨테이너로 확인한다. Kafka 루프는 접속 재시도만 한다.
#   flock /tmp/iiot-docker.lock bash l4-it/hub-services/deploy/smoke-db.sh        # 이미지가 없으면 먼저 빌드 (--build)
set -uo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
P=iiot-hub-smoke
NET=iiot-hub-smoke
export IT_NETWORK=$NET KAFKA_BOOTSTRAP=127.0.0.1:1 KAFKA_AUTH=plaintext
# 인증서는 쓰지 않는다 (plaintext). 없는 PKI 경로를 Docker 가 root 로 만들지 않게 빈 임시 디렉터리를 준다
export PKI_DIR=$(mktemp -d)
for c in c09-ingest c11-registry c12-state c13-registry c14-sink; do mkdir -p "$PKI_DIR/kafka-clients/$c"; done
export C13_PORT=13004 C09_PORT=13005 C11_PORT=13006 C12_PORT=13007 C14_PORT=13008
DC="docker compose -p $P -f $HERE/compose.yaml"
PASS=0; FAIL=0
ok() { echo "  ok   $1"; PASS=$((PASS+1)); }
bad() { echo "  FAIL $1"; FAIL=$((FAIL+1)); }
expect() { if [ "$2" = "$3" ]; then ok "$1 ($2)"; else bad "$1: 기대 '$3', 실제 '$2'"; fi; }
cleanup() { $DC down -v >/dev/null 2>&1; docker network rm $NET >/dev/null 2>&1; rm -rf "$PKI_DIR"; }
trap cleanup EXIT

docker network create $NET >/dev/null 2>&1 || true
$DC up -d ${1:-} hub-db c13-registry c11-registry c12-state c14-sink c09-ingest >/dev/null 2>&1 || { $DC up -d hub-db c13-registry c11-registry c12-state c14-sink c09-ingest; }
echo "기동 대기"
for i in $(seq 1 90); do
  n=0; for p in 13004 13005 13006 13007 13008; do curl -fs localhost:$p/actuator/health >/dev/null 2>&1 && n=$((n+1)); done
  [ $n = 5 ] && break; sleep 2
done
expect "서비스 5개 헬스 UP" "$n" "5"

echo "C13 자산·태그 레지스트리"
EX=$(curl -s localhost:13004/api/bindings/export)
expect "초기 데이터 바인딩 (hub-stubs/config/bindings.yaml)" "$(echo "$EX" | jq length)" "3"
expect "UNS 경로" "$(echo "$EX" | jq -r '.[] | select(.sourceMetric=="weld/current") | .unsPath')" "hhi/ulsan-p03/hull-assembly/weld-line-2/robot-07/current"
expect "AAS 참조" "$(echo "$EX" | jq -r '.[] | select(.sourceMetric=="weld/current") | .aasShellId + " " + .aasIdShort')" "urn:hhi:aas:AST-000731 WeldingCurrent"
expect "자산 노드 5단" "$(curl -s localhost:13004/api/assets | jq length)" "5"
CODE=$(curl -s -o /dev/null -w '%{http_code}' -H 'Content-Type: application/json' -X POST localhost:13004/api/metrics -d '{"metricId":"WIRE_SPEED","name":"와이어 속도","unit":"m/min","dataType":"Double","segment":"wire-speed"}')
expect "인증 없이 변경 거부" "$CODE" "401"
CODE=$(curl -s -o /dev/null -w '%{http_code}' -u viewer:viewer -H 'Content-Type: application/json' -X POST localhost:13004/api/metrics -d '{}')
expect "viewer 변경 거부" "$CODE" "403"
CODE=$(curl -s -o /dev/null -w '%{http_code}' -u operator:operator -H 'Content-Type: application/json' -X POST localhost:13004/api/metrics -d '{"metricId":"WIRE_SPEED","name":"와이어 속도","unit":"m/min","dataType":"Double","segment":"wire-speed"}')
expect "표준 메트릭 추가" "$CODE" "200"
B='{"site":"HHI-D01-P03","edgeNodeId":"WELD-EDGE-012","deviceId":"PLC-03","sourceMetric":"weld/wire_speed","assetId":"AST-000731","metricId":"WIRE_SPEED","validFrom":0}'
R=$(curl -s -u operator:operator -H 'Content-Type: application/json' -X POST localhost:13004/api/bindings -d "$B")
BID=$(echo "$R" | jq -r .id)
[ "$BID" != "null" ] && ok "바인딩 추가 (#$BID)" || bad "바인딩 추가: $R"
CODE=$(curl -s -o /dev/null -w '%{http_code}' -u operator:operator -H 'Content-Type: application/json' -X POST localhost:13004/api/bindings -d "$B")
expect "유효기간 겹침 거부" "$CODE" "400"
expect "닫기 (validTo=5000)" "$(curl -s -u operator:operator -X POST "localhost:13004/api/bindings/$BID/close?validTo=5000" | jq -r .validTo)" "5000"
LAST=$(curl -s 'localhost:13004/api/changes?limit=1000' | jq '[.[] | select(.table=="metric_binding")] | last | .data' -r)
expect "변경 기록(아웃박스)에 원천 키" "$(echo "$LAST" | jq -r .sourceMetric)" "weld/wire_speed"
expect "Kafka 없음 → 아직 미발행" "$(curl -s 'localhost:13004/api/changes?limit=1000' | jq '[.[] | select(.publishedAt != null)] | length')" "0"

echo "C09 수집 (C13 바인딩 읽기)"
for i in $(seq 1 20); do b=$(curl -s localhost:13005/api/overview | jq .bindings); [ "$b" -ge 3 ] 2>/dev/null && break; sleep 1; done
[ "${b:-0}" -ge 3 ] && ok "C09 가 C13 바인딩을 읽음 ($b)" || bad "C09 바인딩 $b"
CODE=$(curl -s -o /dev/null -w '%{http_code}' -u operator:operator -X POST localhost:13005/api/bindings/reload)
expect "바인딩 다시 읽기" "$CODE" "200"
expect "다시 읽은 바인딩 수" "$(curl -s localhost:13005/api/overview | jq .bindings)" "4"

echo "C11 장치 레지스트리·섀도"
CODE=$(curl -s -o /dev/null -w '%{http_code}' -u operator:operator -H 'Content-Type: application/json' -X POST localhost:13006/api/edges -d '{"edgeNodeId":"WELD-EDGE-012","groupId":"HHI-D01-P03","ring":"ring-5"}')
expect "엣지 등록" "$CODE" "200"
CODE=$(curl -s -o /dev/null -w '%{http_code}' -u operator:operator -H 'Content-Type: application/json' -X POST localhost:13006/api/edges -d '{"edgeNodeId":"WELD-EDGE-012","groupId":"HHI-D01-P03","ring":"ring-5"}')
expect "중복 등록" "$CODE" "409"
TOK=$(curl -s -u operator:operator -X POST localhost:13006/api/edges/WELD-EDGE-012/tokens)
HASH=$(printf '%s' "$(echo "$TOK" | jq -r .token)" | sha256sum | cut -d' ' -f1)
expect "Registry 모양: 토큰 조회 (해시)" "$(curl -s localhost:13006/api/registry/tokens/$HASH | jq -r .edgeNodeId)" "WELD-EDGE-012"
TID=$(echo "$TOK" | jq -r .tokenId)
expect "토큰 사용 처리 (1회)" "$(curl -s -u operator:operator -X POST "localhost:13006/api/registry/tokens/$TID/claim?now=1" | jq -r .claimed)" "true"
expect "토큰 두 번째 사용 거부" "$(curl -s -u operator:operator -X POST "localhost:13006/api/registry/tokens/$TID/claim?now=2" | jq -r .claimed)" "false"
D=$(curl -s -u operator:operator -H 'Content-Type: application/json' -X PUT localhost:13006/api/edges/WELD-EDGE-012/shadow/desired -d '{"scanIntervalMs":{"PLC-03":500},"logLevel":"DEBUG"}')
expect "섀도 desired version" "$(echo "$D" | jq .desiredVersion)" "1"
CODE=$(curl -s -o /dev/null -w '%{http_code}' -u operator:operator -H 'Content-Type: application/json' -X PUT localhost:13006/api/edges/WELD-EDGE-012/shadow/desired -d '{"trustKeys":["x"]}')
expect "허용 밖 키 거부" "$CODE" "400"
expect "감사 기록" "$(curl -s localhost:13006/api/audit | jq '[.[] | .action] | index("SHADOW_DESIRED") != null')" "true"

echo "C12 장치 상태"
CODE=$(curl -s -o /dev/null -w '%{http_code}' -u operator:operator -H 'Content-Type: application/json' -X PUT localhost:13007/api/state/HHI-D01-P03/NO-EDGE/maintenance -d '{"on":true}')
expect "모르는 엣지 점검 표시" "$CODE" "404"

echo "C14 시계열 (PostgreSQL ON CONFLICT upsert)"
expect "Flyway c14.std_value" "$(docker exec $P-hub-db-1 psql -U iiot -d iiot_hub -tAc "select count(*) from information_schema.tables where table_schema='c14' and table_name='std_value'")" "1"
SQL="insert into c14.std_value (asset_id, metric_id, ts_ms, value_d, value_i, value_b, value_s, quality, unit, is_historical, site, edge_node_id, device_id, source_metric, ingested_at)
 select 'AST-000731','WELD_CURRENT', 1000 + g*100, 200 + g, null, null, null, 'GOOD', 'A', false, 'HHI-D01-P03','WELD-EDGE-012','PLC-03','weld/current', 1 from generate_series(0,99) g
 on conflict (asset_id, metric_id, ts_ms) do update set value_d = excluded.value_d, is_historical = excluded.is_historical, ingested_at = excluded.ingested_at"
docker exec $P-hub-db-1 psql -U iiot -d iiot_hub -qc "$SQL" >/dev/null && docker exec $P-hub-db-1 psql -U iiot -d iiot_hub -qc "$SQL" >/dev/null
expect "같은 구간 두 번 적재 → 행 100 (중복 0)" "$(curl -s localhost:13008/api/overview | jq .rows)" "100"
expect "시계열 조회" "$(curl -s 'localhost:13008/api/series?assetId=AST-000731&metricId=WELD_CURRENT&from=1000&to=1200' | jq length)" "2"
expect "지표 노출 (iiot_c14_rows)" "$(curl -s localhost:13008/actuator/prometheus | grep -c '^iiot_c14_rows{')" "1"
expect "지표 노출 (iiot_c09_bindings)" "$(curl -s localhost:13005/actuator/prometheus | grep -c '^iiot_c09_bindings{')" "1"

echo "결과: PASS $PASS / FAIL $FAIL"
[ $FAIL = 0 ]
