#!/usr/bin/env bash
# Kafka 영역 매뉴얼의 터미널 캡처 (iiot-kafka CLI, 시험 키트, 허브 서비스 REST). 다시 돌릴 수 있다.
#   bash capture-kafka-cli.sh [단계…]
#   단계: cli hub (기본, 읽기 전용) | cmdpub (WELD-EDGE-013 에 서명 명령 1건) | jidreal (실제 엣지 저널 ↔ raw 대조)
#         | onboard | rawgen | jidgen (시험 사이트 HHI-D01-P99. 온보딩된 뒤에만)
# 출력: ../img/kafka/cli-*.png, hub-*.png (원문은 ../img/kafka/.txt/ 에 남기지 않고 임시 디렉터리에서 지운다)
set -uo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
REPO="$(cd "$HERE/../../.." && pwd)"
OUT="$HERE/../img/kafka"
TOOLS="$HERE/../tools"
K="$REPO/l4-it/spec05-kafka-area/install/iiot-kafka"
SITE=HHI-D01-P03
TSITE="${TEST_SITE:-HHI-D01-P99}"
TMP="$HERE/.cli-tmp"; mkdir -p "$TMP" "$OUT"
# 저널 사본은 edge-testkit 컨테이너(uid 1001)가 만진 뒤라 컨테이너로 지운다
cleanup() { [ -d "$TMP/journal" ] && docker run --rm --user 0 --entrypoint sh -v "$TMP":/t iiot/edge-testkit:dev -c 'rm -rf /t/journal'; rm -rf "$TMP"; }
trap cleanup EXIT

# term <이름> <제목> <명령 문자열> [보여 줄 명령]  — 명령을 실행해 "$ 명령"과 출력을 PNG 로
term() {
  local name="$1" title="$2" cmd="$3" show="${4:-$3}" cols="${COLS:-110}"
  { printf '$ %s\n' "$show" | python3 "$HERE/wrapw.py" "$cols"; bash -c "$cmd" 2>&1 | python3 "$HERE/wrapw.py" "$cols"; echo "(종료 코드 ${PIPESTATUS[0]})"; } > "$TMP/$name.txt"
  node "$TOOLS/term2png.js" "$TMP/$name.txt" "$OUT/$name.png" --cols "$cols" --title "$title" >/dev/null && echo "PNG $name"
}
pj() { python3 -c 'import json,sys; d=json.load(sys.stdin); print(json.dumps(d, ensure_ascii=False, indent=2)[:'"${1:-2500}"'])'; }
export -f pj

cli() {
  cd "$REPO/l4-it/spec05-kafka-area/install" || exit 1
  term cli-usage 'iiot-kafka' "$K 2>&1 | head -24" './iiot-kafka'
  term cli-status 'iiot-kafka status' "$K status | cut -c1-150" './iiot-kafka status'
  COLS=120 term cli-check 'iiot-kafka check' "$K check --overlay acls.dev.yaml" './iiot-kafka check --overlay acls.dev.yaml'
  COLS=120 term cli-check-prod 'catalog-check --offline --production' "$K testkit catalog-check --offline --production" './iiot-kafka testkit catalog-check --offline --production'
  term cli-package 'iiot-kafka onboard (접속 패키지)' "$K onboard $SITE | python3 -c 'import json,sys; d=json.load(sys.stdin); d[\"caCert\"]=d[\"caCert\"][:64]+\"…(생략)\"; print(json.dumps(d, indent=2, ensure_ascii=False))'" "./iiot-kafka onboard $SITE | jq '.caCert |= .[0:64]'"
}

hub() {
  COLS=120 term hub-c13-bindings 'C13 자산·태그 레지스트리 (3004)' "curl -s localhost:3004/api/bindings | pj 1800" 'curl -s localhost:3004/api/bindings | jq'
  COLS=120 term hub-c13-changes 'C13 변경 이벤트 (아웃박스)' "curl -s 'localhost:3004/api/changes?after=0' | python3 -c 'import json,sys; d=json.load(sys.stdin); [print(x[\"id\"], x[\"table\"], x[\"op\"], x[\"pk\"], x[\"actor\"], \"published\" if x[\"publishedAt\"] else \"PENDING\") for x in d[-8:]]'" "curl -s 'localhost:3004/api/changes?after=0' | jq -r '.[-8:][] | [.id,.table,.op,.pk,.actor] | @tsv'"
  COLS=120 term hub-c09-overview 'C09 수집 (3005)' "curl -s localhost:3005/api/overview | pj; echo; curl -s localhost:3005/api/latest | pj 1200" 'curl -s localhost:3005/api/overview | jq; curl -s localhost:3005/api/latest | jq'
  COLS=120 term hub-c09-metrics 'C09 지표' "curl -s localhost:3005/actuator/prometheus | grep -E '^iiot_c09_(std|unmapped|dlq|reprocessed|bindings)'" "curl -s localhost:3005/actuator/prometheus | grep -E '^iiot_c09_(std|unmapped|dlq|reprocessed|bindings)'"
  COLS=120 term hub-c11 'C11 장치 레지스트리·섀도 (3006)' "curl -s localhost:3006/api/edges; echo; curl -s -o /dev/null -w 'PUT 인증 없이: HTTP %{http_code}\n' -X PUT -H 'Content-Type: application/json' -d '{}' localhost:3006/api/edges/WELD-EDGE-013/shadow/desired; curl -s localhost:3006/actuator/health; echo" 'curl -s localhost:3006/api/edges; curl -X PUT …/shadow/desired (인증 없음); curl -s localhost:3006/actuator/health'
  COLS=130 term hub-c12-state 'C12 장치 상태 (3007)' "curl -s localhost:3007/api/state | python3 -c 'import json,sys
for s in json.load(sys.stdin): print(\"%-6s %-12s %-14s %-8s %-10s %-8s since=%s\" % (s[\"kind\"], s[\"site\"], s[\"edgeNodeId\"], s[\"deviceId\"] or \"-\", s[\"state\"], s[\"reason\"], s[\"since\"]))'" "curl -s localhost:3007/api/state | jq -r '.[] | [.kind,.site,.edgeNodeId,.deviceId,.state,.reason,.since] | @tsv'"
  COLS=120 term hub-c14 'C14 시계열 싱크 (3008)' "curl -s localhost:3008/api/overview | pj; echo; curl -s 'localhost:3008/api/series?assetId=AST-000731&metricId=WELD_VOLTAGE&from=$(( $(date +%s%3N) - 7200000 ))&limit=3' | python3 -c \"import json,sys; [print(json.dumps(r, ensure_ascii=False)) for r in json.load(sys.stdin)]\"" "curl -s localhost:3008/api/overview | jq; curl -s 'localhost:3008/api/series?assetId=AST-000731&metricId=WELD_VOLTAGE&from=<2시간 전>&limit=3' | jq -c '.[]'"
  COLS=120 term hub-stub 'hub-stub UNS·AAS (3003)' "curl -s localhost:3003/api/overview | pj; echo; curl -s localhost:3003/api/uns | pj 1200; echo; curl -s localhost:3003/api/aas/shells/urn:hhi:aas:AST-000731/submodels/OperationalData | pj 1000" 'curl -s localhost:3003/api/overview | jq; curl -s localhost:3003/api/uns | jq; curl -s …/aas/shells/urn:hhi:aas:AST-000731/submodels/OperationalData | jq'
}

cmdpub() {
  cd "$REPO/l4-it/spec05-kafka-area/install" || exit 1
  COLS=120 term cli-cmdpub 'testkit cmd-pub' "$K testkit cmd-pub --dev --site $SITE --edge WELD-EDGE-013 --device PLC-03 --tag weld/current_sp --value 245.0 --value-type Float" "./iiot-kafka testkit cmd-pub --dev --site $SITE --edge WELD-EDGE-013 --device PLC-03 --tag weld/current_sp --value 245.0 --value-type Float"
}

# 실제 엣지(WELD-EDGE-013)의 업링크 저널을 복사해 jid 를 내보내고 iiot.raw.{site} 의 jid 헤더와 대조한다 (엣지는 읽기만)
jidreal() {
  cd "$REPO/l4-it/spec05-kafka-area/install" || exit 1
  local J="$TMP/journal"; mkdir -p "$J"
  docker exec iiot-edge-host-weld-edge-013 tar -C /var/lib/iiot/buffer -cf - . | tar -C "$J" -xf -
  COLS=120 term cli-journal-export 'edge-testkit journal-inspect --export-jids' \
    "docker run --rm -v $J:/var/lib/iiot/buffer iiot/edge-testkit:dev journal-inspect --dir /var/lib/iiot/buffer --export-jids - 2>$TMP/ranges.txt > $TMP/jids.csv; head -5 $TMP/jids.csv; echo …; wc -l < $TMP/jids.csv; cat $TMP/ranges.txt" \
    'docker run --rm -v <저널 사본>:/var/lib/iiot/buffer iiot/edge-testkit:dev journal-inspect --export-jids - > jids.csv'
  # 브리지가 Kafka 적재를 확인(ack)한 행(state=2)만 대조한다. 송신 대기·미확인 행은 아직 Kafka 에 없을 수 있다
  COLS=120 term cli-jidcheck-real 'testkit jid-check (실제 엣지)' \
    "$K testkit jid-check --site $SITE --edge WELD-EDGE-013 --jids - < <(awk -F, 'NR>1 && \$5==2' $TMP/jids.csv)" \
    "./iiot-kafka testkit jid-check --site $SITE --edge WELD-EDGE-013 --jids - < jids.csv"
}

onboard() {
  cd "$REPO/l4-it/spec05-kafka-area/install" || exit 1
  term cli-onboard "iiot-kafka onboard $TSITE" "$K onboard $TSITE -o $TMP/kafka-connection-$TSITE.json; python3 -c 'import json; d=json.load(open(\"$TMP/kafka-connection-$TSITE.json\")); print(d[\"site\"], d[\"principal\"], \"contractVer\", d[\"contractVer\"]); print(\"write:\", *d[\"topics\"][\"write\"], sep=\"\n  \"); print(\"read:\", *d[\"topics\"][\"read\"], sep=\"\n  \")'" "./iiot-kafka onboard $TSITE -o kafka-connection-$TSITE.json   # 멱등: 이미 있으면 패키지만"
}

rawgen() {
  cd "$REPO/l4-it/spec05-kafka-area/install" || exit 1
  COLS=120 term cli-rawgen 'testkit raw-gen --jid' "$K testkit raw-gen --sites $TSITE --cert /pki/kafka-clients/dev-test/client.crt --key /pki/kafka-clients/dev-test/client.key --edges 1 --tags 5 --duration-s 10 --jid" "./iiot-kafka testkit raw-gen --sites $TSITE --cert /pki/kafka-clients/dev-test/client.crt --key /pki/kafka-clients/dev-test/client.key --edges 1 --tags 5 --duration-s 10 --jid"
}

jidgen() {
  cd "$REPO/l4-it/spec05-kafka-area/install" || exit 1
  COLS=120 term cli-jidcheck-ok 'testkit jid-check (유실 없음)' "echo '1-10' | $K testkit jid-check --site $TSITE --edge GEN-EDGE-001 --jids -" "echo '1-10' | ./iiot-kafka testkit jid-check --site $TSITE --edge GEN-EDGE-001 --jids -"
  COLS=120 term cli-jidcheck-loss 'testkit jid-check (유실 판정 예)' "echo '1-15' | $K testkit jid-check --site $TSITE --edge GEN-EDGE-001 --jids -" "echo '1-15' | ./iiot-kafka testkit jid-check --site $TSITE --edge GEN-EDGE-001 --jids -   # 엣지가 15건을 기록했다고 가정"
}

steps=("$@"); [ ${#steps[@]} -eq 0 ] && steps=(cli hub)
for s in "${steps[@]}"; do "$s"; done
