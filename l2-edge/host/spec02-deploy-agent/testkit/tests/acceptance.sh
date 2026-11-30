#!/usr/bin/env bash
# 스펙 02 수용 시험 (S2-01 … S2-14) — 시험 키트(레지스트리 + 모의 EST + 엣지 호스트 DinD) 위에서 돈다.
# 올리기 → 확인 → down -v 까지 한 번에 한다. 반드시 잠금을 잡고 실행한다:
#   flock /tmp/iiot-docker.lock l2-edge/host/spec02-deploy-agent/testkit/tests/acceptance.sh
# KEEP=1 이면 끝나도 내리지 않는다 (디버깅용).
set -uo pipefail
HERE=$(cd "$(dirname "$0")" && pwd)
KIT=$HERE/../kit.sh
REG=harbor.p03.local:5000
RA=https://est.p03.local:8443
EDGE=WELD-EDGE-012
CT=iiot-agent-kit-edge-host-1
PASS=0; FAIL=0; RESULTS=()

E() { docker exec -i "$CT" "$@"; }
agent() { E iiot-agent "$@"; }
# st <jq 없이 쓰는 python 식>: status --json 을 d 로 받아 식을 평가해 출력
st() { agent status --json 2>/dev/null | python3 -c "import sys,json; d=json.load(sys.stdin); print($1)"; }
ok() { PASS=$((PASS + 1)); RESULTS+=("PASS $1"); echo "  PASS $1"; }
ng() { FAIL=$((FAIL + 1)); RESULTS+=("FAIL $1"); echo "  FAIL $1"; }
# check <이름> <조건 명령…>
check() { local n=$1; shift; if "$@"; then ok "$n"; else ng "$n"; fi; }
eq() { [ "$1" = "$2" ] || { echo "    기대 '$2', 실제 '$1'"; return 1; }; }
# wait_for <초> <bash 조건>
wait_for() { local t=$1 c=$2 i=0; while ! eval "$c" >/dev/null 2>&1; do i=$((i + 1)); [ "$i" -ge "$t" ] && return 1; sleep 1; done; }
rc_of() { "$@" >/tmp/s2-out.txt 2>&1; echo $?; }
sync_rc() { rc_of agent sync; }
cid() { E docker ps -aq --no-trunc --filter "label=com.docker.compose.project=iiot-edge" --filter "label=com.docker.compose.service=$1"; }
started() { E docker inspect --format '{{.State.StartedAt}}' "$(cid "$1")" 2>/dev/null; }
enroll() { # enroll <edge> <token> [추가 인자…]  (토큰은 표준 입력)
  local e=$1 t=$2; shift 2
  printf '%s\n' "$t" | E iiot-agent "$@" enroll --edge "$e" --registry "$REG" --ra "$RA" --plain-http \
    --sync-interval 1h --health-interval 5s --cert-check-interval 15s --health-gate 30 >/tmp/s2-out.txt 2>&1
  echo $?
}

cleanup() {
  if [ -z "${KEEP:-}" ]; then "$KIT" down >/dev/null 2>&1; fi
}
trap cleanup EXIT

echo "== 준비: 키트 기동 =="
"$KIT" down >/dev/null 2>&1
"$KIT" up || { echo "키트 기동 실패"; exit 1; }

echo "== S2-02 만료·없는 토큰 → 10, 인증서 없음 =="
"$KIT" token tok-expired "$EDGE" 0
check "S2-02 없는 토큰 → 종료 코드 10" eq "$(enroll $EDGE no-such-token)" 10
check "S2-02 만료 토큰 → 종료 코드 10" eq "$(enroll $EDGE tok-expired)" 10
check "S2-02 인증서 없음" eq "$(E sh -c 'ls /etc/iiot/certs/edge.crt 2>/dev/null | wc -l')" 0

echo "== S2-03 등록값과 다른 ID → 11 =="
"$KIT" token tok-main "$EDGE" 3600 20      # 20일짜리 인증서를 발급한다 (S2-12 용)
check "S2-03 다른 ID → 종료 코드 11" eq "$(enroll WELD-EDGE-099 tok-main)" 11
check "S2-03 인증서 없음" eq "$(E sh -c 'ls /etc/iiot/certs/edge.crt 2>/dev/null | wc -l')" 0

echo "== S2-01 enroll 1회 → 인증서, hello 번들, RUNNING, 5분 이내 =="
T0=$(date +%s)
RC=$(enroll $EDGE tok-main)
T1=$(date +%s)
cp /tmp/s2-out.txt /tmp/s2-enroll.txt
sed 's/^/    /' /tmp/s2-enroll.txt
check "S2-01 enroll 종료 코드 0" eq "$RC" 0
check "S2-01 상태 RUNNING" eq "$(st 'd["state"]')" RUNNING
check "S2-01 인증서 CN" eq "$(E sh -c 'openssl x509 -in /etc/iiot/certs/edge.crt -noout -subject 2>/dev/null' | grep -c "CN *= *$EDGE")" 1
check "S2-01 컨테이너 2개 healthy" wait_for 30 '[ "$(st "sorted((c[\"name\"],c[\"health\"]) for c in d[\"containers\"])")" = "[('"'collector-opcua', 'healthy'), ('uplink', 'healthy')"']" ]'
check "S2-01 5분 이내 ($((T1 - T0))초)" test $((T1 - T0)) -lt 300
check "S2-01 .env 에 허용된 키만, 엣지 ID 없음" eq "$(E sh -c "cut -d= -f1 /opt/iiot/current/render/.env | tr '\n' ' '; grep -c $EDGE /opt/iiot/current/render/.env")" \
  "IIOT_REGISTRY IIOT_BROKER_URL COMPOSE_PROFILES IIOT_JOURNAL_RETAIN_HOURS IIOT_JOURNAL_REPLAY_FACTOR IIOT_JOURNAL_REWIND_SECONDS IIOT_CONTRACT_VER 0"
check "S2-01 커넥터 파일" eq "$(E sh -c 'ls /opt/iiot/current/render/connectors')" "PLC-03.yaml"
check "S2-01 컨테이너가 커넥터 파일을 본다" eq "$(E docker exec iiot-edge-uplink-1 ls /connectors)" "PLC-03.yaml"
check "S2-01 enroll 재실행은 상태만 보여준다 (0)" eq "$(enroll $EDGE whatever)" 0
check "S2-01 토큰이 디스크에 없다" eq "$(E sh -c 'grep -rl tok-main /etc/iiot /opt/iiot /var/lib/iiot /run/iiot /var/log 2>/dev/null | wc -l')" 0
E sh -c 'mkdir -p /tmp/fresh/etc/iiot/trust && cp /etc/iiot/trust/* /tmp/fresh/etc/iiot/trust/'
check "S2-02 재사용 토큰 → 종료 코드 10" eq "$(enroll $EDGE tok-main --root /tmp/fresh)" 10
check "S2-02 재사용: 인증서 없음" eq "$(E sh -c 'ls /tmp/fresh/etc/iiot/certs/edge.crt 2>/dev/null | wc -l')" 0
V1=$(st 'd["deployRev"]'); C1=$(st 'd["configRev"]')

echo "== S2-12 잔여 30일 이하 인증서 → 자동 갱신, uplink 재시작 =="
# tok-main 은 20일짜리 인증서를 줬다. 데몬의 인증서 확인(15초 간격)이 simplereenroll 로 갱신해야 한다
D0=$(sed -n 's/^certificate *\([0-9-]*\) days left.*/\1/p' /tmp/s2-enroll.txt)
check "S2-12 처음 인증서는 잔여 30일 이하였다 (${D0}일)" test "${D0:-999}" -le 30
check "S2-12 자동 갱신 (잔여 300일 초과로 바뀜)" wait_for 60 '[ "$(st "d[\"certDaysLeft\"]")" -gt 300 ]'
check "S2-12 uplink 재시작" wait_for 20 'E grep -q "uplink 재시작" /var/log/iiot-agent.log'
E grep -e "인증서 갱신 완료" -e "uplink 재시작" /var/log/iiot-agent.log | sed 's/^/    /'
check "S2-12 갱신 뒤에도 healthy" wait_for 30 'agent status'

echo "== S2-14 지표 파일: 주기 갱신, 스키마 =="
M1=$(E cat /run/iiot/host-metrics.json); sleep 7; M2=$(E cat /run/iiot/host-metrics.json)
check "S2-14 스키마 (스펙 00 §9)" python3 -c '
import sys, json
m = json.loads(sys.argv[1])
num = (int, float)
assert set(m) == {"ts","cpuPct","memPct","disk","clockOffsetMs","dockerVer","deployRev","configRev","certDaysLeft","unhealthy","restarts","containers"}, set(m)
assert isinstance(m["ts"], int) and isinstance(m["cpuPct"], num) and isinstance(m["memPct"], num)
assert set(m["disk"]) == {"rootPct","bufferPct"} and all(isinstance(v, num) for v in m["disk"].values())
assert isinstance(m["clockOffsetMs"], int) and isinstance(m["dockerVer"], str) and m["dockerVer"]
assert m["deployRev"].startswith("sha256:") and m["configRev"].startswith("sha256:")
assert all(isinstance(m[k], int) for k in ("certDaysLeft","unhealthy","restarts"))
assert len(m["containers"]) == 2
for c in m["containers"]:
    assert set(c) == {"name","state","health","restarts"}, c
    assert c["state"] == "running" and c["health"] in ("healthy","starting")
' "$M2"
check "S2-14 주기 갱신 (health 간격 5초로 줄여 확인)" python3 -c 'import sys,json; a=json.loads(sys.argv[1])["ts"]; b=json.loads(sys.argv[2])["ts"]; assert 4000 <= b-a <= 12000, b-a' "$M1" "$M2"
check "S2-14 임시 파일이 남지 않는다" eq "$(E sh -c 'ls -A /run/iiot | tr "\n" " "')" "host-metrics.json "

echo "== S2-04 서명 없는 번들 → 적용 안 함, 현재 릴리스 유지 =="
BAD=$("$KIT" push bad-unsigned 2>/dev/null | sed 's/.*@//')
check "S2-04 sync 종료 코드 20" eq "$(sync_rc)" 20
grep -m1 -i signature /tmp/s2-out.txt | sed 's/^/    /'
check "S2-04 현재 릴리스 유지" eq "$(st 'd["state"]+" "+d["deployRev"]')" "RUNNING $V1"
check "S2-04 번들을 풀지 않았다" eq "$(E sh -c "ls -d '/opt/iiot/releases/$BAD' 2>/dev/null | wc -l")" 0

echo "== S2-05 포트 게시 번들 → 정책 검사에서 거부 =="
"$KIT" push bad-ports >/dev/null 2>&1
check "S2-05 sync 종료 코드 20" eq "$(sync_rc)" 20
check "S2-05 R2 위반 메시지" grep -q "R2 collector-opcua: ports is forbidden" /tmp/s2-out.txt
check "S2-05 현재 릴리스 유지" eq "$(st 'd["state"]+" "+d["deployRev"]')" "RUNNING $V1"
"$KIT" push bad-foreign >/dev/null 2>&1
check "S2-05b 다른 레지스트리 이미지 → 20" eq "$(sync_rc)" 20
check "S2-05b R1 위반 메시지" grep -q "R1 uplink: image must be" /tmp/s2-out.txt

echo "== S2-06 헬스 미통과 번들 → 직전 릴리스, ROLLED_BACK =="
BADH=$("$KIT" push bad-health 2>/dev/null | sed 's/.*@//')
T0=$(date +%s); RC=$(sync_rc); T1=$(date +%s)
tail -n 3 /tmp/s2-out.txt | sed 's/^/    /'
check "S2-06 sync 종료 코드 21 ($((T1 - T0))초, 게이트 30초로 줄임)" eq "$RC" 21
check "S2-06 상태 ROLLED_BACK, 직전 릴리스" eq "$(st 'd["state"]+" "+d["deployRev"]')" "ROLLED_BACK $V1"
check "S2-06 current 링크가 직전 릴리스" eq "$(E readlink /opt/iiot/current)" "releases/$V1"
check "S2-06 직전 릴리스 컨테이너 healthy" wait_for 30 '[ "$(st "sorted(c[\"health\"] for c in d[\"containers\"])")" = "['"'healthy', 'healthy'"']" ]'
check "S2-06 같은 다이제스트는 다시 시도하지 않는다 (20)" eq "$(sync_rc)" 20
check "S2-06 재시도 안 함 메시지" grep -q "not retried" /tmp/s2-out.txt
"$KIT" push hello-v2 >/dev/null 2>&1
check "S2-06 새 번들 → sync 0" eq "$(sync_rc)" 0
V2=$(st 'd["deployRev"]')
check "S2-06 ROLLED_BACK → RUNNING (새 다이제스트)" test "$(st 'd["state"]')" = RUNNING -a "$V2" != "$V1"
check "rollback 명령 → 0, 직전 릴리스" eq "$(rc_of agent rollback) $(st 'd["state"]+" "+d["deployRev"]')" "0 ROLLED_BACK $V1"
check "rollback 직전 릴리스 없음 → 22" eq "$(rc_of agent rollback)" 22
"$KIT" push hello-v3 >/dev/null 2>&1
check "hello-v3 적용" eq "$(sync_rc) $(st 'd["state"]')" "0 RUNNING"
V3=$(st 'd["deployRev"]')

echo "== S2-10 프로파일 변경 → 해당 서비스만 추가·제거 =="
UID0=$(cid uplink)
"$KIT" push-config edge-config-core-only.yaml >/dev/null 2>&1
check "S2-10 sync 0" eq "$(sync_rc)" 0
check "S2-10 collector-opcua 제거" eq "$(cid collector-opcua | wc -l)" 0
check "S2-10 uplink 는 그대로 (같은 컨테이너)" eq "$(cid uplink)" "$UID0"
check "S2-10 COMPOSE_PROFILES=core" eq "$(E grep COMPOSE_PROFILES /opt/iiot/current/render/.env)" "COMPOSE_PROFILES=core"
check "S2-10 커넥터 파일 제거" eq "$(E sh -c 'ls /opt/iiot/current/render/connectors | wc -l')" 0
"$KIT" push-config edge-config.yaml >/dev/null 2>&1
check "S2-10 다시 켬: sync 0" eq "$(sync_rc)" 0
check "S2-10 collector-opcua 추가, uplink 그대로" eq "$(cid collector-opcua | wc -l) $(cid uplink)" "1 $UID0"
C2=$(st 'd["configRev"]')

echo "== S2-11 다른 엣지의 설정 번들 → CONFIG_INVALID, 현재 설정 유지 =="
"$KIT" push-config edge-config-other-edge.yaml >/dev/null 2>&1
check "S2-11 sync 종료 코드 20" eq "$(sync_rc)" 20
check "S2-11 CONFIG_INVALID, 설정 유지" eq "$(st 'd["state"]+" "+d["configRev"]')" "CONFIG_INVALID $C2"
check "S2-11 사유" grep -q "edgeNodeId WELD-EDGE-013 does not match WELD-EDGE-012" /tmp/s2-out.txt
check "S2-11 컨테이너 계속 실행" eq "$(st 'len([c for c in d["containers"] if c["state"]=="running"])')" 2
# 내용이 같으면 다이제스트도 같아 이미 서명된 것으로 보인다. 내용을 바꿔 서명 없이 올린다
{ cat "$HERE/../configs/edge-config.yaml"; echo "# unsigned $(date +%s)"; } > /tmp/s2-unsigned-config.yaml
NO_SIGN=1 "$KIT" push-config /tmp/s2-unsigned-config.yaml >/dev/null 2>&1
check "S2-11b 서명 없는 설정도 거부 (20, CONFIG_INVALID)" eq "$(sync_rc) $(st 'd["state"]+" "+d["configRev"]')" "20 CONFIG_INVALID $C2"
check "S2-11b 사유: 서명" grep -q "signature verification failed" /tmp/s2-out.txt
"$KIT" push-config edge-config.yaml >/dev/null 2>&1
check "S2-11 올바른 설정 → RUNNING" eq "$(sync_rc) $(st 'd["state"]')" "0 RUNNING"

echo "== S2-13 적용 도중 강제 종료 → 재기동 뒤 일관된 상태 =="
"$KIT" push hello-v4 >/dev/null 2>&1
E sh -c 'iiot-agent sync >/dev/null 2>&1 & sleep 1.2; pkill -9 -f "iiot-agent syn[c]"; pkill -9 -f "compose -p iiot-edg[e]"; true'
MID=$(E cat /var/lib/iiot/agent/state.json | python3 -c 'import sys,json; d=json.load(sys.stdin); print(d["state"], d.get("pending") is not None)')
echo "    강제 종료 직후 state.json: $MID"
check "S2-13 적용 도중에 끊겼다 (SYNCING, pending 있음)" eq "$MID" "SYNCING True"
check "S2-13 다시 sync → 0" eq "$(sync_rc)" 0
V4=$(st 'd["deployRev"]')
check "S2-13 RUNNING, 새 릴리스, pending 없음" eq "$(st 'd["state"]') $(E cat /var/lib/iiot/agent/state.json | python3 -c 'import sys,json; print(json.load(sys.stdin).get("pending"))') $([ "$V4" != "$V3" ] && echo new)" "RUNNING None new"
check "S2-13 current 링크 일치" eq "$(E readlink /opt/iiot/current)" "releases/$V4"
check "S2-13 컨테이너 healthy" agent status

echo "== S2-07 컨테이너 hang 주입 → 90초 이내 재시작 =="
U0=$(started uplink)
# 이름이 아니라 서비스 라벨로 찾는다 (끊긴 recreate 뒤에는 compose 가 붙인 임시 이름이 남을 수 있다)
E docker exec "$(cid uplink)" touch /tmp/hang
T0=$(date +%s)
check "S2-07 재시작됨" wait_for 90 '[ "$(started uplink)" != "'"$U0"'" ]'
T1=$(date +%s)
check "S2-07 90초 이내 ($((T1 - T0))초, health 간격 5초)" test $((T1 - T0)) -le 90
check "S2-07 다시 healthy, RUNNING" wait_for 40 'agent status'
E grep "연속 unhealthy" /var/log/iiot-agent.log | tail -n 1 | sed 's/^/    /'

echo "== S2-08 레지스트리 중단 → 현재 릴리스 유지, 복구 뒤 동기화 =="
docker stop iiot-agent-kit-registry-1 >/dev/null
check "S2-08 sync 종료 코드 20 (닿지 않음)" eq "$(sync_rc)" 20
check "S2-08 unreachable 메시지" grep -q "unreachable" /tmp/s2-out.txt
check "S2-08 현재 릴리스 유지, 컨테이너 실행" eq "$(st 'd["deployRev"]+" "+str(len([c for c in d["containers"] if c["health"]=="healthy"]))')" "$V4 2"
docker start iiot-agent-kit-registry-1 >/dev/null
wait_for 30 'curl -fs http://localhost:5001/v2/'
"$KIT" push hello-v5 >/dev/null 2>&1
check "S2-08 복구 뒤 sync 0, 새 릴리스" test "$(sync_rc)" = 0 -a "$(st 'd["deployRev"]')" != "$V4"
check "keepReleases: 릴리스 3개만 남는다" eq "$(E sh -c 'ls /opt/iiot/releases | wc -l')" 3

echo "== S2-09 컨테이너를 손으로 삭제 → 주기 동기화가 복구 =="
# 동기화 간격을 10초로 줄이고 데몬을 다시 띄운다 (운영 기본은 5분)
E sed -i 's/sync: .*/sync: 10s/' /etc/iiot/agent.yaml
E pkill -f "iiot-agent ru[n]"
sleep 4
E docker rm -f "$(cid collector-opcua)" >/dev/null
T0=$(date +%s)
check "S2-09 복구됨" wait_for 120 '[ "$(E docker inspect --format "{{.State.Health.Status}}" "$(cid collector-opcua)")" = healthy ]'
T1=$(date +%s)
check "S2-09 5분 이내 ($((T1 - T0))초, sync 간격 10초)" test $((T1 - T0)) -lt 300

echo "== diag, status =="
check "diag 종료 코드 0" eq "$(rc_of agent diag --out /tmp/diag.tgz)" 0
check "diag 내용" eq "$(E tar tzf /tmp/diag.tgz | grep -c -E 'status.json|state.json|agent.yaml|compose-ps.txt|compose-logs.txt|agent-log.txt|host-metrics.json')" 7
check "diag 에 키·인증서 본문 없음" eq "$(E sh -c 'mkdir -p /tmp/dg && tar xzf /tmp/diag.tgz -C /tmp/dg && grep -rl -e "PRIVATE KEY" -e "BEGIN CERTIFICATE" /tmp/dg | wc -l')" 0
check "status 종료 코드 0 (RUNNING)" eq "$(rc_of agent status)" 0
check "로그에 토큰·인증서 본문 없음" eq "$(E sh -c 'grep -c -e tok-main -e "BEGIN CERTIFICATE" -e "PRIVATE KEY" /var/log/iiot-agent.log')" 0
check "운영 모드(--dev 없음)는 dev 등록을 거부" eq "$(E sh -c 'IIOT_DEV=0 iiot-agent sync >/dev/null 2>&1; echo $?')" 20

echo
echo "== 최종 상태 =="
agent status | sed 's/^/    /'
echo
echo "== 결과: PASS $PASS, FAIL $FAIL =="
printf '%s\n' "${RESULTS[@]}" | grep '^FAIL' || true
[ "$FAIL" -eq 0 ]
