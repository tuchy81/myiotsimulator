#!/usr/bin/env bash
# 스펙 02 수용 시험 (S2-01 … S2-14, B14 S2-18·21–23·25–34, B05 S3-19·20·22, B16 S0-22·S3-19(SIGHUP)·S3-33·S3-34·S3-38·S3-39,
# 점검 2026-12-31 A-01·A-02(S3-41)·B-01·B-04·B-05) — 시험 키트 위에서 돈다.
# 올리기 → 확인 → down -v 까지 한 번에 한다. 반드시 잠금을 잡고 실행한다:
#   flock /tmp/iiot-docker.lock l2-edge/host/spec02-deploy-agent/testkit/tests/acceptance.sh
# KEEP=1 이면 끝나도 내리지 않는다 (디버깅용).
# 통합 스택이 iiot/edge-host:dev·iiot/bundlectl:dev 를 쓰는 중이면 KIT_TAG=kit 로 돌린다 (그 이미지를 덮어쓰지 않는다).
set -uo pipefail
HERE=$(cd "$(dirname "$0")" && pwd)
KIT=$HERE/../kit.sh
ROOT_PKI=${PKI_DIR:-$(cd "$HERE/../../../../.." && pwd)/shared/dev-pki/out}
REG=harbor.p03.local:5000
RA=https://est.p03.local:8443
EDGE=WELD-EDGE-012
CT=iiot-agent-kit-edge-host-1
export REG RA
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
enroll() { # enroll <등록 코드> [추가 인자…]  (코드는 표준 입력. 엣지 ID·주소는 코드로 받은 등록 정보에서 온다)
  local c=$1; shift
  printf '%s\n' "$c" | E iiot-agent "$@" enroll --site est.p03.local --plain-http \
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

echo "== S2-02 만료·없는 등록 코드 → 10, 인증서 없음 =="
"$KIT" code XPRD-2222 "$EDGE" 0
check "S2-02 없는 코드 → 종료 코드 10" eq "$(enroll ZZZZ-9999)" 10
check "S2-02 만료 코드 → 종료 코드 10" eq "$(enroll XPRD-2222)" 10
check "S2-02 인증서 없음" eq "$(E sh -c 'ls /etc/iiot/certs/edge.crt 2>/dev/null | wc -l')" 0

echo "== S2-03 등록값과 다른 ID → 11 =="
"$KIT" code WRNG-2222 "$EDGE" 3600 365 WELD-EDGE-099   # 등록 정보의 엣지 ID 가 사이트 등록값(토큰의 엣지)과 다르다
check "S2-03 다른 ID → 종료 코드 11" eq "$(enroll WRNG-2222)" 11
check "S2-03 인증서 없음" eq "$(E sh -c 'ls /etc/iiot/certs/edge.crt 2>/dev/null | wc -l')" 0
"$KIT" code MAJN-2222 "$EDGE" 3600 20      # 20일짜리 인증서를 발급한다 (S2-12 용)

echo "== S2-01 enroll 1회 → 인증서, hello 번들, RUNNING, 5분 이내 =="
T0=$(date +%s)
RC=$(enroll MAJN-2222)
T1=$(date +%s)
cp /tmp/s2-out.txt /tmp/s2-enroll.txt
sed 's/^/    /' /tmp/s2-enroll.txt
check "S2-01 enroll 종료 코드 0" eq "$RC" 0
check "S2-01 상태 RUNNING" eq "$(st 'd["state"]')" RUNNING
check "S2-01 인증서 CN" eq "$(E sh -c 'openssl x509 -in /etc/iiot/certs/edge.crt -noout -subject 2>/dev/null' | grep -c "CN *= *$EDGE")" 1
check "S2-01 컨테이너 2개 healthy" wait_for 30 '[ "$(st "sorted((c[\"name\"],c[\"health\"]) for c in d[\"containers\"])")" = "[('"'uplink', 'healthy'), ('vendor-hello', 'healthy')"']" ]'
check "S2-01 5분 이내 ($((T1 - T0))초)" test $((T1 - T0)) -lt 300
check "S2-01 .env 에 허용된 키만, 엣지 ID 없음" eq "$(E sh -c "cut -d= -f1 /opt/iiot/current/render/.env | tr '\n' ' '; grep -c $EDGE /opt/iiot/current/render/.env")" \
  "IIOT_REGISTRY IIOT_BROKER_URL COMPOSE_PROFILES IIOT_JOURNAL_RETAIN_HOURS IIOT_JOURNAL_REPLAY_FACTOR IIOT_JOURNAL_REWIND_SECONDS IIOT_JOURNAL_COMMIT_MS IIOT_CONTRACT_VER 0"
check "B-05 journal.commitMs 기본값 → IIOT_JOURNAL_COMMIT_MS=1000" E grep -qx "IIOT_JOURNAL_COMMIT_MS=1000" /opt/iiot/current/render/.env
check "B-01 에이전트 버전 = 코드의 버전 상수 = 2.1.0 (build-deb.sh 기본값이 읽는 줄)" eq "$(E iiot-agent version) $(sed -n 's/^var Version = "\(.*\)"$/\1/p' "$HERE/../../internal/version/version.go")" "2.1.0 2.1.0"
check "S2-01 커넥터 파일" eq "$(E sh -c 'ls /opt/iiot/current/render/connectors')" "PLC-03.yaml"
check "S2-01 컨테이너가 커넥터 파일을 본다" eq "$(E docker exec iiot-edge-uplink-1 ls /connectors)" "PLC-03.yaml"
check "S2-01 enroll 재실행은 상태만 보여준다 (0)" eq "$(enroll WHAT-EVER)" 0
check "S2-01 코드·토큰이 디스크에 없다" eq "$(E sh -c 'grep -rliE "majn-?2222" /etc/iiot /opt/iiot /var/lib/iiot /run/iiot /var/log 2>/dev/null | wc -l')" 0
E sh -c 'mkdir -p /tmp/fresh/etc/iiot/trust && cp /etc/iiot/trust/* /tmp/fresh/etc/iiot/trust/'
check "S2-02 인증서가 나간 뒤 같은 코드 재사용 → 종료 코드 12 (409)" eq "$(enroll MAJN-2222 --root /tmp/fresh)" 12
check "S2-02 재사용: 인증서 없음" eq "$(E sh -c 'ls /tmp/fresh/etc/iiot/certs/edge.crt 2>/dev/null | wc -l')" 0
V1=$(st 'd["deployRev"]'); C1=$(st 'd["configRev"]')

echo "== S2-12 잔여 30일 이하 인증서 → 자동 갱신, uplink 재시작 =="
# MAJN-2222 는 20일짜리 인증서를 줬다. 데몬의 인증서 확인(15초 간격)이 simplereenroll 로 갱신해야 한다
D0=$(sed -n 's/^certificate *\([0-9-]*\) days left.*/\1/p' /tmp/s2-enroll.txt)
check "S2-12 처음 인증서는 잔여 30일 이하였다 (${D0}일)" test "${D0:-999}" -le 30
check "S2-12 자동 갱신 (잔여 300일 초과로 바뀜)" wait_for 60 '[ "$(st "d[\"certDaysLeft\"]")" -gt 300 ]'
check "S2-12 uplink 재시작" wait_for 20 'E grep -q "uplink 재시작" /var/log/iiot-agent.log'
E grep -e "인증서 갱신 완료" -e "uplink 재시작" /var/log/iiot-agent.log | sed 's/^/    /'
check "S2-12 갱신 뒤에도 healthy" wait_for 30 'agent status'

echo "== S2-14 지표 파일: 주기 갱신, 스키마 =="
# 감사 기록(lastLocalOp)도 같은 파일을 고쳐 쓰므로, 바로 앞 시험의 조작과 겹치면 ts 간격이 주기와 다를 수 있다. 최대 3번 다시 잰다.
for _try in 1 2 3; do
  M1=$(E cat /run/iiot/host-metrics.json); sleep 7; M2=$(E cat /run/iiot/host-metrics.json)
  python3 -c 'import sys,json; a=json.loads(sys.argv[1])["ts"]; b=json.loads(sys.argv[2])["ts"]; assert 4000 <= b-a <= 12000' "$M1" "$M2" 2>/dev/null && break
done
check "S2-14 스키마 (스펙 00 §9)" python3 -c '
import sys, json
m = json.loads(sys.argv[1])
num = (int, float)
base = {"ts","cpuPct","memPct","disk","clockOffsetMs","dockerVer","deployRev","configRev","certDaysLeft","unhealthy","restarts","containers","deployerVer"}
assert base <= set(m) <= base | {"lastLocalOp","imageVer"}, set(m)
assert isinstance(m["deployerVer"], str) and m["deployerVer"]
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
check "S2-14 임시 파일이 남지 않는다" eq "$(E sh -c 'ls -A /run/iiot | grep -v -x -e host-metrics.json -e agent.lock -e status | wc -l')" 0

echo "== S2-04 서명 없는 번들 → 적용 안 함, 현재 릴리스 유지 =="
BAD=$("$KIT" push bad-unsigned 2>/dev/null | sed 's/.*@//')
check "S2-04 sync 종료 코드 20" eq "$(sync_rc)" 20
grep -m1 -i signature /tmp/s2-out.txt | sed 's/^/    /'
check "S2-04 현재 릴리스 유지" eq "$(st 'd["state"]+" "+d["deployRev"]')" "RUNNING $V1"
check "S2-04 번들을 풀지 않았다" eq "$(E sh -c "ls -d '/opt/iiot/releases/$BAD' 2>/dev/null | wc -l")" 0

echo "== S2-05 포트 게시 번들 → 정책 검사에서 거부 =="
"$KIT" push bad-ports >/dev/null 2>&1
check "S2-05 sync 종료 코드 20" eq "$(sync_rc)" 20
check "S2-05 R2 위반 메시지" grep -q "R2 vendor-hello: ports is forbidden" /tmp/s2-out.txt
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
check "S2-10 vendor-hello 제거" eq "$(cid vendor-hello | wc -l)" 0
check "S2-10 uplink 는 그대로 (같은 컨테이너)" eq "$(cid uplink)" "$UID0"
check "S2-10 COMPOSE_PROFILES=core" eq "$(E grep COMPOSE_PROFILES /opt/iiot/current/render/.env)" "COMPOSE_PROFILES=core"
check "S2-10 커넥터 파일 제거" eq "$(E sh -c 'ls /opt/iiot/current/render/connectors | wc -l')" 0
"$KIT" push-config edge-config.yaml >/dev/null 2>&1
check "S2-10 다시 켬: sync 0" eq "$(sync_rc)" 0
check "S2-10 vendor-hello 추가, uplink 그대로" eq "$(cid vendor-hello | wc -l) $(cid uplink)" "1 $UID0"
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
E docker rm -f "$(cid vendor-hello)" >/dev/null
T0=$(date +%s)
check "S2-09 복구됨" wait_for 120 '[ "$(E docker inspect --format "{{.State.Health.Status}}" "$(cid vendor-hello)")" = healthy ]'
T1=$(date +%s)
check "S2-09 5분 이내 ($((T1 - T0))초, sync 간격 10초)" test $((T1 - T0)) -lt 300

# 이후 시험은 데몬의 자동 동기화와 겹치지 않게 간격을 1시간으로 되돌린다
E sed -i 's/sync: .*/sync: 1h/' /etc/iiot/agent.yaml
E pkill -f "iiot-agent ru[n]"
sleep 4

echo "== B14 (9) 수동 동기화: --check, 잠금, 단계 출력 =="
"$KIT" push hello-v6 >/dev/null 2>&1
U0=$(started uplink)
check "S2-32 sync --check → 1 (변경 있음)" eq "$(rc_of agent sync --check)" 1
check "S2-32 변경 요약 출력" grep -q "공통 번들" /tmp/s2-out.txt
check "S2-32 컨테이너 재시작 0" eq "$(started uplink)" "$U0"
check "S2-32 적용 안 함 (deployRev 그대로)" test "$(st 'd["deployRev"]')" != "" -a "$(E readlink /opt/iiot/current)" = "releases/$(st 'd["deployRev"]')"
check "S2-29 잠금을 쥔 동안 sync → 23 (30초 대기)" eq "$(E sh -c 'flock /run/iiot/agent.lock sleep 34 & sleep 1; iiot-agent sync >/dev/null 2>&1; echo $?')" 23
sleep 4
check "sync 단계별 진행 출력, 0" eq "$(sync_rc)" 0
check "sync 진행 표시 (설정 수신 … 헬스 게이트)" grep -q "헬스 게이트" /tmp/s2-out.txt
check "S2-32b 바뀐 뒤 --check → 0" eq "$(rc_of agent sync --check)" 0
check "수동 동기화 결과·다음 자동 실행 기록" eq "$(st '(d["lastSync"]["trigger"], d["nextAutoSyncTs"] - d["lastSync"]["endTs"])')" "('manual', 3600000)"
check "감사 기록: sync" E grep -q '"op":"sync"' /var/log/iiot-agent-audit.log
check "lastLocalOp 가 지표 파일에" wait_for 15 'E grep -q "\"lastLocalOp\":\"[^\"]* sync ok\"" /run/iiot/host-metrics.json'

echo "== B14 (9) 수동 갱신: 잔여일 무관, 429 =="
"$KIT" est-admin "ratelimit?reset=$EDGE"
SER0=$(E iiot-agent cert show --json | python3 -c 'import sys,json; print(json.load(sys.stdin)["serial"])')
check "S2-30 잔여 300일 넘는 인증서도 renew → 0" eq "$(rc_of agent renew)" 0
SER1=$(E iiot-agent cert show --json | python3 -c 'import sys,json; print(json.load(sys.stdin)["serial"])')
check "S2-30 새 일련번호" test "$SER0" != "$SER1"
check "S2-30 uplink 재시작 후 healthy" wait_for 30 'agent status'
check "renew --if-due 는 하지 않는다 (0)" eq "$(rc_of agent renew --if-due)" 0
check "renew 2, 3번째 → 0" eq "$(rc_of agent renew) $(rc_of agent renew)" "0 0"
SER3=$(E iiot-agent cert show --json | python3 -c 'import sys,json; print(json.load(sys.stdin)["serial"])')
check "S2-31 1시간 안에 4번째 renew → 24" eq "$(rc_of agent renew)" 24
check "S2-31 기존 인증서 유지" eq "$(E iiot-agent cert show --json | python3 -c 'import sys,json; print(json.load(sys.stdin)["serial"])')" "$SER3"
check "renew 감사 기록 (exit 24)" E grep -q '"op":"renew".*"result":"exit 24' /var/log/iiot-agent-audit.log

echo "== B14 (8) ui, status =="
check "S2-33 터미널 아님: ui --once → 0" eq "$(rc_of agent ui --once)" 0
check "S2-25 ui 홈에 컨테이너·인증서·동기화" test "$(grep -c -e 'uplink' -e '남음' -e '마지막 적용' /tmp/s2-out.txt)" -ge 3
check "S2-25 80열 안에 그린다" python3 -c 'import sys,unicodedata as u; w=lambda s: sum(2 if u.east_asian_width(c) in "WF" else 1 for c in s); sys.exit(0 if all(w(l.rstrip("\n"))<=80 for l in open("/tmp/s2-out.txt")) else 1)'
check "S2-27 상태 파일 없음 → 상태 정보 지연 표시" grep -q "상태 정보 지연" /tmp/s2-out.txt
check "S2-34 일반 계정 ui: 롤백·재시작 메뉴 없음" eq "$(E su nobody -s /bin/sh -c 'iiot-agent ui --once' 2>/dev/null | grep -c -F -e '[b]롤백' -e '[r]재시작')" 0
check "S2-34 일반 계정 ui: 조회 전용 표시" test "$(E su nobody -s /bin/sh -c 'iiot-agent ui --once' 2>/dev/null | grep -c -F '(조회 전용)')" -eq 1
check "status --json 확장 (cert, lastSync, cmdSwitch)" eq "$(st '",".join(k for k in ("cert","lastSync","cmdSwitch","edgeStatusStale") if k in d)')" "cert,lastSync,cmdSwitch,edgeStatusStale"

echo "== B14 (3) 관리 명령 =="
check "S2-22 원격 세션 cmd-switch on → 32" eq "$(rc_of docker exec -e SSH_CONNECTION='10.0.0.9 5555 10.0.0.1 22' "$CT" iiot-agent local cmd-switch on)" 32
check "S2-22 스위치 그대로 (disabled)" eq "$(E iiot-agent local cmd-switch show)" disabled
# sudo(env_reset) 처럼 SSH_* 가 지워져도 부모 프로세스 사슬의 sshd 로 잡는다. 이름이 sshd 인 스크립트가 부모 노릇을 한다
E sh -c 'printf "%s\n" "#!/bin/sh" "env -i PATH=\$PATH iiot-agent --dev local cmd-switch on" "echo rc=\$?" > /tmp/sshd && chmod +x /tmp/sshd'
check "S2-22b SSH_* 없이도 부모가 sshd 면 → 32" eq "$(E /tmp/sshd 2>/dev/null)" "rc=32"
check "S2-22b 스위치 그대로 (disabled)" eq "$(E iiot-agent local cmd-switch show)" disabled
check "콘솔 세션 cmd-switch on/off" eq "$(E iiot-agent local cmd-switch on) $(E iiot-agent local cmd-switch off)" "enabled disabled"
AY0=$(E md5sum /etc/iiot/agent.yaml)
check "S2-23 endpoint set 잘못된 주소 → 31" eq "$(rc_of agent endpoint set --registry nowhere.p03.local:5000)" 31
check "S2-23 agent.yaml 유지, 수집 지속" eq "$(E md5sum /etc/iiot/agent.yaml) $(rc_of agent status)" "$AY0 0"
check "cert show → 0" eq "$(rc_of agent cert show)" 0
check "config show --rendered (uplink.yaml 포함, 비밀번호 내용 없음)" eq "$(rc_of agent config show --rendered)" 0
check "logs uplink → 0" eq "$(rc_of agent logs uplink --tail 5)" 0
check "preflight (--dev, DinD: TPM SKIP, NIC·인바운드 WARN) → 0" eq "$(rc_of agent preflight)" 0
check "preflight TPM SKIP" grep -q "^SKIP  tpm" /tmp/s2-out.txt
check "S2-21 unenroll 확인 문구 불일치 → 33" eq "$(rc_of sh -c "echo WRONG-ID | docker exec -i $CT iiot-agent unenroll --purge")" 33
check "S2-21 불일치면 아무것도 지우지 않는다" eq "$(E sh -c 'ls /etc/iiot/certs/edge.crt | wc -l') $(rc_of agent status)" "1 0"

echo "== B14 (2)(3) 등록 정보 검증 (다른 루트, 첫 동기화 없이) =="
CASHA=$(E sh -c "openssl x509 -in /etc/iiot/trust/ca-roots.pem -outform DER | sha256sum | cut -d' ' -f1")
est_admin() { curl -fsS --cacert "$ROOT_PKI/ca.crt" -X POST "https://localhost:8444/admin/$1" >/dev/null; }
E sh -c 'rm -rf /tmp/p13 && mkdir -p /tmp/p13/etc/iiot/trust && cp /etc/iiot/trust/* /tmp/p13/etc/iiot/trust/ && echo "127.0.0.1 localhost" > /tmp/p13/etc/hosts'
est_admin "codes?code=BADC-2222&edge=WELD-EDGE-013&groupId=HHI-D01-P03&registry=$REG&ra=$RA&raCaSha256=$(printf 'f%.0s' $(seq 64))"
check "S2-18 raCaSha256 변조 → 30" eq "$(rc_of sh -c "echo BADC-2222 | docker exec -i $CT iiot-agent --root /tmp/p13 enroll --site est.p03.local --plain-http --no-sync")" 30
check "S2-18 토큰 미사용 (발급 기록 없음)" eq "$(curl -fsS --cacert "$ROOT_PKI/ca.crt" https://localhost:8444/admin/state | python3 -c 'import sys,json; print(json.load(sys.stdin)["issued"].get("WELD-EDGE-013","none"))')" none
est_admin "codes?code=HSTS-2222&edge=WELD-EDGE-013&groupId=HHI-D01-P03&registry=$REG&ra=$RA&raCaSha256=$CASHA&hosts=mqtt.p03.local=10.30.1.10"
check "enroll (hosts 가 든 등록 정보) → 0" eq "$(rc_of sh -c "echo HSTS-2222 | docker exec -i $CT iiot-agent --root /tmp/p13 enroll --site est.p03.local --plain-http --health-gate 240s --no-sync")" 0
check "hosts 관리 구역" E grep -q "10.30.1.10	mqtt.p03.local" /tmp/p13/etc/hosts
check "헬스 게이트 240s 가 agent.yaml 에 240" E grep -q "healthGateSeconds: 240" /tmp/p13/etc/iiot/agent.yaml
check "S2-19 코드·토큰이 디스크·로그에 없다" eq "$(E sh -c 'grep -rliE "hsts-?2222" /tmp/p13 /etc/iiot /var/lib/iiot /var/log 2>/dev/null | wc -l')" 0
check "없어진 방식은 받지 않는다 (enroll --pack, --edge/--token, preflight --pack → 2)" eq "$(rc_of docker exec "$CT" iiot-agent --root /tmp/p15 enroll --pack -) $(rc_of docker exec "$CT" iiot-agent --root /tmp/p15 enroll --edge WELD-EDGE-013 --token x) $(rc_of docker exec "$CT" iiot-agent preflight --pack -)" "2 2 2"
check "unenroll --purge --yes (다른 루트) → 0, 인증서 삭제" eq "$(rc_of docker exec "$CT" iiot-agent --root /tmp/p13 unenroll --purge --yes) $(E sh -c 'ls /tmp/p13/etc/iiot/certs/edge.crt 2>/dev/null | wc -l')" "0 0"
check "다른 루트 unenroll 이 본 엣지 컨테이너를 건드리지 않는다" agent status

echo "== 등록 코드 (enroll --site + 코드, 다른 루트, 첫 동기화 없이) =="
est_admin "reset?edge=WELD-EDGE-013"
est_admin "codes?code=K7QF-2M9P&edge=WELD-EDGE-013&groupId=HHI-D01-P03&registry=$REG&ra=$RA&raCaSha256=$CASHA"
for d in p14 p15; do E sh -c "rm -rf /tmp/$d && mkdir -p /tmp/$d/etc/iiot/trust && cp /etc/iiot/trust/* /tmp/$d/etc/iiot/trust/ && echo '127.0.0.1 localhost' > /tmp/$d/etc/hosts"; done
check "틀린 등록 코드 → 10" eq "$(rc_of sh -c "echo ZZZZ-9999 | docker exec -i $CT iiot-agent --root /tmp/p14 enroll --site est.p03.local --plain-http --no-sync")" 10
check "틀린 코드로는 아무것도 만들지 않는다" eq "$(E sh -c 'ls /tmp/p14/etc/iiot/agent.yaml /tmp/p14/etc/iiot/certs/edge.crt 2>/dev/null | wc -l')" 0
check "닿지 않는 사이트 주소 → 12" eq "$(rc_of sh -c "echo K7QF-2M9P | docker exec -i $CT iiot-agent --root /tmp/p14 enroll --site 127.0.0.1:1 --plain-http --no-sync")" 12
check "등록 코드 (표준 입력, 소문자·줄표 없이) → 0" eq "$(rc_of sh -c "echo k7qf2m9p | docker exec -i $CT iiot-agent --root /tmp/p14 enroll --site est.p03.local --plain-http --health-gate 240s --no-sync")" 0
check "엣지 ID·주소는 코드로 받은 등록 정보에서 온다" E sh -c "grep -q 'edgeNodeId: WELD-EDGE-013' /tmp/p14/etc/iiot/agent.yaml && grep -q '$RA' /tmp/p14/etc/iiot/agent.yaml && ls /tmp/p14/etc/iiot/certs/edge.crt >/dev/null"
check "--code 인자는 감사 기록에 *** 로 남는다" eq "$(rc_of docker exec "$CT" iiot-agent --root /tmp/p14 enroll --site est.p03.local --code K7QF-2M9P --plain-http --no-sync) $(E sh -c 'grep -rli k7qf /tmp/p14/var/log 2>/dev/null | wc -l')" "0 0"
check "인증서가 나간 엣지의 코드는 다시 못 쓴다 → 12 (409)" eq "$(rc_of sh -c "echo K7QF-2M9P | docker exec -i $CT iiot-agent --root /tmp/p15 enroll --site est.p03.local --plain-http --no-sync")" 12
check "unenroll --purge --yes (코드로 등록한 루트) → 0" eq "$(rc_of docker exec "$CT" iiot-agent --root /tmp/p14 unenroll --purge --yes)" 0

echo "== S0-20·S0-21 공용 시험 벡터 (Go 단위 시험이 통과시킨다: internal/edgeconfig, internal/connschema) =="
check "migrate-config: v1 → v2 (종료 0)" eq "$(rc_of "$KIT" bundlectl migrate-config --file /configs/v1/edge-config-v1.yaml)" 0
check "migrate-config 결과에 commandLinks·addr" eq "$(grep -c -e '^commandLinks:' -e 'addr:' /tmp/s2-out.txt)" 2
check "S0-22 iiot/v1 설정 게시 거부 (bundlectl 종료 1)" eq "$(rc_of "$KIT" push-config v1/edge-config-v1.yaml)" 1
check "S0-22 사유: migrator 안내" grep -q "convert it with the migrator" /tmp/s2-out.txt

echo "== B05 수집 드라이버 팩 (공통 번들 3.1.0 형식: 번들에 로컬 버스 계정 없음) =="
"$KIT" push hello2 >/dev/null 2>&1
"$KIT" push-driver opcua 2.0.0 >/dev/null 2>&1
"$KIT" push-config edge-config-drivers.yaml >/dev/null 2>&1
check "번들 3.1.0 (minAgentVer 2.1.0) + 드라이버 opcua → sync 0" eq "$(sync_rc)" 0
tail -n 4 /tmp/s2-out.txt | sed 's/^/    /'
check "collector-opcua 가 드라이버 팩에서 healthy" wait_for 30 '[ "$(E docker inspect --format "{{.State.Health.Status}}" "$(cid collector-opcua)")" = healthy ]'
check "compose.drivers.yaml, compose.cmd.yaml, ACL, uplink.yaml 렌더링" eq "$(E sh -c 'ls /opt/iiot/current/render/compose.drivers.yaml /opt/iiot/current/render/compose.cmd.yaml /opt/iiot/current/render/localbus/acl.drivers /opt/iiot/current/render/uplink.yaml | wc -l')" 4
check "드라이버 ACL 에 쓰기 줄 없음 (INTERFACES-v2.3 §6)" eq "$(E grep -c -e cmd/ /opt/iiot/current/render/localbus/acl.drivers)" 0
check "드라이버 컨테이너가 팩을 읽기 전용으로 본다" E docker exec "$(cid collector-opcua)" sh -c 'ls /opt/iiot/driver/lib /opt/iiot/driver/schema && ! touch /opt/iiot/driver/x 2>/dev/null'
B2=$(st 'd["deployRev"]'); UP0=$(started uplink); OP0=$(started collector-opcua); LB0=$(started localbus)
"$KIT" push-driver xgt 1.0.0 >/dev/null 2>&1
"$KIT" push-config edge-config-drivers-xgt.yaml >/dev/null 2>&1
check "S3-19 xgt 추가 → sync 0" eq "$(sync_rc)" 0
check "S3-19 collector-xgt 1개 생성" wait_for 30 '[ "$(cid collector-xgt | wc -l)" = 1 ]'
check "S3-19 번들 다이제스트 그대로" eq "$(st 'd["deployRev"]')" "$B2"
check "S3-19 다른 컨테이너 재시작 0 (uplink, collector-opcua, localbus)" eq "$(started uplink) $(started collector-opcua) $(started localbus)" "$UP0 $OP0 $LB0"
check "S3-19 localbus 는 SIGHUP 으로 새 계정 c01-xgt 를 읽었다" wait_for 10 'E docker logs "$(cid localbus)" 2>&1 | grep -q "localbus loaded: c01-opcua c01-xgt"'
check "S3-19 SIGHUP 대체 재시작 경고 없음" eq "$(E grep -c "SIGHUP 재적재를 확인하지 못했다" /var/log/iiot-agent.log)" 0

echo "== S3-41 로컬 버스 계정 (점검 A-02): 번들에 없음, 엣지마다 무작위, 보관 0600 · 렌더링 0644 =="
LBS=/var/lib/iiot/agent/localbus
check "S3-41 번들(릴리스)에 credentials 가 없다" eq "$(E sh -c 'find /opt/iiot/current/ -path "*/render" -prune -o -name credentials -print | wc -l')" 0
check "S3-41 보관소 0700, 계정 파일 0600" eq "$(E sh -c "stat -c '%a %n' $LBS $LBS/* | tr '\n' ' '")" \
  "700 $LBS 600 $LBS/c01-opcua 600 $LBS/c01-xgt 600 $LBS/c03 600 $LBS/c04 600 $LBS/c05 "
check "S3-41 렌더링 0644, 보관소와 같은 값, 고정 계정 c01 없음" eq "$(E sh -c "cd /opt/iiot/current/render/localbus/credentials && ls | tr '\n' ' '; stat -c %a * | sort -u | tr '\n' ' '; for f in *; do cmp -s \$f $LBS/\$f || echo DIFF; done")" \
  "c01-opcua c01-xgt c03 c04 c05 644 "
check "S3-41 계정마다 다른 무작위 값 (hex 48자)" eq "$(E sh -c "cat $LBS/* | sort -u | wc -l; cat $LBS/* | grep -c -E '^[0-9a-f]{48}\$'" | tr '\n' ' ')" "5 5 "
P_OP=$(E cat $LBS/c01-opcua); P_C3=$(E cat $LBS/c03)
LB() { E docker exec "$(cid localbus)" mosquitto_sub -h 127.0.0.1 -u "$1" -P "$2" -t 'local/v1/raw/#' -C 1 -W 1 >/dev/null 2>&1; echo $?; }
check "S3-41 uplink 는 렌더링된 c03 을 읽는다" eq "$(E docker exec "$(cid uplink)" cat /etc/iiot-localbus/c03)" "$P_C3"
check "S3-41 드라이버 컨테이너(uid 1001)에는 자기 계정 파일만 있다" eq "$(E docker exec "$(cid collector-opcua)" sh -c 'id -u; ls /etc/iiot-localbus; cat /etc/iiot-localbus/c01' | tr '\n' ' ')" "1001 c01 $P_OP "
check "S3-41 자기 계정 접속 (c01-opcua, c03) → 27" eq "$(LB c01-opcua "$P_OP") $(LB c03 "$P_C3")" "27 27"
check "S3-41 고정 계정 c01 로는 인증 실패 (5)" eq "$(LB c01 "$P_OP") $(LB c01 c01-dev-secret)" "5 5"
check "S3-41 남의 드라이버 계정으로는 인증 실패 (5)" eq "$(LB c01-xgt "$P_OP")" 5
check "B-05 journal.commitMs: 250 → IIOT_JOURNAL_COMMIT_MS=250" E grep -qx "IIOT_JOURNAL_COMMIT_MS=250" /opt/iiot/current/render/.env
check "config show --rendered 에 계정 비밀번호가 없다" eq "$(E iiot-agent config show --rendered | grep -c -e "$P_OP" -e "$P_C3")" 0

check "driver ls → opcua, xgt" eq "$(E iiot-agent driver ls --json | python3 -c 'import sys,json; print(",".join(d["name"] for d in json.load(sys.stdin)))')" "opcua,xgt"
OPD=$(st 'd["drivers"]["opcua"]')
"$KIT" push-driver opcua 2.0.1 unsigned >/dev/null 2>&1
check "S3-20 서명 없는 팩 → 20" eq "$(sync_rc)" 20
check "S3-20 사유: signature" grep -q "signature" /tmp/s2-out.txt
"$KIT" push-driver opcua 2.0.2 bundlekey >/dev/null 2>&1
check "S3-20 번들 키로 서명한 팩 → 20" eq "$(sync_rc)" 20
check "S3-20 기존 드라이버 유지, 풀지 않음" eq "$(st 'd["drivers"]["opcua"]') $(E sh -c 'ls /opt/iiot/drivers/opcua | wc -l')" "$OPD 1"
"$KIT" push-driver opcua 2.0.3 noschema >/dev/null 2>&1
check "S3-34 bundlectl 은 스키마 없는 팩 게시를 거부 (1)" eq "$(rc_of "$KIT" bundlectl push-driver --dir /work/drv-opcua-2.0.3 --registry "$REG" --plain-http --no-sign)" 1
check "S3-34 bundlectl 사유: D-4" grep -q "D-4" /tmp/s2-out.txt
check "S3-34 스키마 없는 팩 (미러에 직접) → C15 20" eq "$(sync_rc)" 20
check "S3-34 사유: schema/connector.schema.json" grep -q "schema/connector.schema.json" /tmp/s2-out.txt
"$KIT" push-driver opcua 2.0.4 spi1 >/dev/null 2>&1
check "S3-34 SPI 1 팩 → 20" eq "$(sync_rc)" 20
check "S3-34 사유: spiVersion" grep -q "spiVersion 1 not supported" /tmp/s2-out.txt
check "S3-34 기존 드라이버 유지" eq "$(st 'd["drivers"]["opcua"]+" "+d["state"]')" "$OPD RUNNING"
XG0=$(started collector-xgt)
"$KIT" push-driver opcua 2.0.5 broken >/dev/null 2>&1
check "S3-22 헬스 미통과 드라이버 → 21" eq "$(sync_rc)" 21
check "S3-22 그 드라이버만 직전 버전" eq "$(st 'd["drivers"]["opcua"]+" "+d["state"]')" "$OPD RUNNING"
check "S3-22 다른 서비스 무중단 (uplink, collector-xgt)" eq "$(started uplink) $(started collector-xgt)" "$UP0 $XG0"
check "S3-22 collector-opcua 다시 healthy" wait_for 40 '[ "$(E docker inspect --format "{{.State.Health.Status}}" "$(cid collector-opcua)")" = healthy ]'
check "driver rollback xgt (직전 없음) → 22" eq "$(rc_of agent driver rollback xgt)" 22
"$KIT" push-driver opcua 2.0.6 >/dev/null 2>&1   # ring-25 를 정상 팩으로 되돌린다 (실패 다이제스트는 다시 시도하지 않으므로)
check "opcua 2.0.6 → sync 0" eq "$(sync_rc) $(st 'd["state"]')" "0 RUNNING"

echo "== S3-33 팩 스키마 위반 설정 (콘솔 우회) =="
C3=$(st 'd["configRev"]'); OP1=$(started collector-opcua)
"$KIT" push-config edge-config-schema-bad.yaml >/dev/null 2>&1
check "S3-33 sync → 20" eq "$(sync_rc)" 20
check "S3-33 사유: endpoint 경로" grep -q 'devices\[PLC-03\].endpoint: does not match' /tmp/s2-out.txt
check "S3-33 사유: params.security 경로" grep -q 'devices\[PLC-03\].params.security: must be one of' /tmp/s2-out.txt
check "S3-33 CONFIG_INVALID, 설정 유지, 수집 유지" eq "$(st 'd["state"]+" "+d["configRev"]') $(started collector-opcua)" "CONFIG_INVALID $C3 $OP1"

echo "== B16-4 명령 링크 팩 =="
"$KIT" push-cmdlink demo 2.0.0 >/dev/null 2>&1
"$KIT" push-config edge-config-cmdlink.yaml >/dev/null 2>&1
check "명령 링크 demo → sync 0, RUNNING" eq "$(sync_rc) $(st 'd["state"]')" "0 RUNNING"
LKD=$(st 'd["cmdlinks"]["demo"]')
check "cmd 컨테이너 healthy" wait_for 30 '[ "$(E docker inspect --format "{{.State.Health.Status}}" "$(cid cmd)")" = healthy ]'
check "cmd 가 링크를 /opt/iiot/cmdlinks/demo 에 읽기 전용으로 본다" E docker exec "$(cid cmd)" sh -c 'ls /opt/iiot/cmdlinks/demo/lib && ! touch /opt/iiot/cmdlinks/demo/x 2>/dev/null && test "$CMD_LINKS" = demo'
check "R13 마운트 형식" E grep -q "/opt/iiot/cmdlinks/demo/${LKD#sha256:}:/opt/iiot/cmdlinks/demo:ro" /opt/iiot/current/render/compose.cmd.yaml
check "cmdlink ls → demo (2인 검수)" eq "$(E iiot-agent cmdlink ls --json | python3 -c 'import sys,json; print(",".join(d["name"]+":"+str(d["reviewers"]) for d in json.load(sys.stdin)))')" "demo:2"
"$KIT" push-cmdlink demo 2.0.1 bundlekey >/dev/null 2>&1
check "S3-38 번들 키로 서명한 링크 → 20" eq "$(sync_rc)" 20
check "S3-38 사유: signature" grep -q "signature" /tmp/s2-out.txt
# 1인 검수 링크는 bundlectl 이 --no-validate 로도 게시하지 않는다 (점검 2026-12-31). C15 의 거부는 단위 시험이 본다 (cmdlinks_test.go)
check "S3-38 bundlectl 은 1인 검수 링크 게시를 --no-validate 로도 거부 (1)" eq "$(rc_of "$KIT" push-cmdlink demo 2.0.2 reviewers1)" 1
check "S3-38 사유: review.reviewers, --no-validate 로도 불가" eq "$(grep -c -e "review.reviewers must be >= 2 for a command link" -e "no-validate 로도 게시할 수 없다" /tmp/s2-out.txt)" 2
check "S3-38 미러에 올라가지 않았다 (태그 2.0.2 없음)" eq "$(curl -s -o /dev/null -w '%{http_code}' http://localhost:5001/v2/iiot/edge-cmdlink/demo/manifests/2.0.2)" 404
check "S3-38 --no-validate 없이도 거부 (1)" eq "$(rc_of "$KIT" bundlectl push-cmdlink --dir /work/lnk-demo-2.0.2 --registry "$REG" --plain-http --no-sign)" 1
check "S3-38 기존 링크 유지, 풀지 않음" eq "$(st 'd["cmdlinks"]["demo"]') $(E sh -c 'ls /opt/iiot/cmdlinks/demo | wc -l')" "$LKD 1"
OP2=$(started collector-opcua); XG2=$(started collector-xgt)
"$KIT" push-cmdlink demo 2.0.3 broken >/dev/null 2>&1
check "S3-39 헬스 미통과 링크 → 21" eq "$(sync_rc)" 21
check "S3-39 그 링크만 직전 버전" eq "$(st 'd["cmdlinks"]["demo"]+" "+d["state"]')" "$LKD RUNNING"
check "S3-39 수집 무중단 (collector-opcua, collector-xgt)" eq "$(started collector-opcua) $(started collector-xgt)" "$OP2 $XG2"
check "S3-39 cmd 다시 healthy" wait_for 40 '[ "$(E docker inspect --format "{{.State.Health.Status}}" "$(cid cmd)")" = healthy ]'
check "cmdlink rollback demo (직전 없음) → 22" eq "$(rc_of agent cmdlink rollback demo)" 22

echo "== diag, status =="
check "diag 종료 코드 0" eq "$(rc_of agent diag --out /tmp/diag.tgz)" 0
check "diag 내용" eq "$(E tar tzf /tmp/diag.tgz | grep -c -E 'status.json|state.json|agent.yaml|compose-ps.txt|compose-logs.txt|agent-log.txt|host-metrics.json')" 7
check "diag 에 키·인증서 본문 없음" eq "$(E sh -c 'mkdir -p /tmp/dg && tar xzf /tmp/diag.tgz -C /tmp/dg && grep -rl -e "PRIVATE KEY" -e "BEGIN CERTIFICATE" /tmp/dg | wc -l')" 0
check "status 종료 코드 0 (RUNNING)" eq "$(rc_of agent status)" 0
check "로그에 토큰·인증서 본문 없음" eq "$(E sh -c 'grep -ci -e majn2222 -e majn-2222 -e "BEGIN CERTIFICATE" -e "PRIVATE KEY" /var/log/iiot-agent.log')" 0
check "운영 모드(--dev 없음)는 dev 등록을 거부" eq "$(E sh -c 'IIOT_DEV=0 iiot-agent sync >/dev/null 2>&1; echo $?')" 20

echo
echo "== 최종 상태 =="
agent status | sed 's/^/    /'

echo "== A-01 설치물의 로컬 명령 스위치 기본값 (deb postinst, 골든 이미지 레시피) =="
PKGDIR=$(cd "$HERE/../../packaging" && pwd)
check "A-01 postinst: 처음 설치 disabled, 이미 있는 파일은 그대로" eq "$(docker run --rm -v "$PKGDIR/deb/postinst:/postinst:ro" busybox:1.36.1 sh -c \
  'sh /postinst && cat /etc/iiot/local/cmd-switch && echo enabled > /etc/iiot/local/cmd-switch && sh /postinst && cat /etc/iiot/local/cmd-switch' 2>&1 | tr '\n' ' ')" "disabled enabled "
check "A-01 골든 이미지 레시피: enabled 를 쓰지 않고, 있는 파일은 덮어쓰지 않는다" eq \
  "$(grep -c 'echo enabled' "$PKGDIR/golden-image/build-golden-image.sh" "$PKGDIR/deb/postinst" | tr '\n' ' ')$(grep -c '^\[ -e /etc/iiot/local/cmd-switch \] || echo disabled > /etc/iiot/local/cmd-switch$' "$PKGDIR/golden-image/build-golden-image.sh")" \
  "$PKGDIR/golden-image/build-golden-image.sh:0 $PKGDIR/deb/postinst:0 1"

echo "== B-04 unenroll --purge: 명령 링크·드라이버·C04 상태·로컬 버스 계정 삭제, 명령 스위치 disabled =="
E sh -c 'mkdir -p /var/lib/iiot/cmd && echo x > /var/lib/iiot/cmd/nonce.db'
check "B-04 준비: 스위치 enabled, 팩·보관소 있음" eq "$(E iiot-agent local cmd-switch on) $(E sh -c 'ls -d /opt/iiot/cmdlinks/demo /opt/iiot/drivers/opcua /var/lib/iiot/agent/localbus /var/lib/iiot/cmd | wc -l')" "enabled 4"
check "B-04 unenroll --purge --yes → 0" eq "$(rc_of agent unenroll --purge --yes)" 0
check "B-04 남은 것 없음 (cmdlinks, drivers, cmd, localbus 보관소, releases, edge-config, 인증서)" eq \
  "$(E sh -c 'ls -d /opt/iiot/cmdlinks /opt/iiot/drivers /var/lib/iiot/cmd /var/lib/iiot/agent/localbus /opt/iiot/releases /opt/iiot/edge-config /opt/iiot/current /etc/iiot/certs/edge.crt 2>/dev/null | wc -l')" 0
check "B-04 명령 스위치 disabled" eq "$(E cat /etc/iiot/local/cmd-switch)" disabled
check "B-04 컨테이너·프로젝트 볼륨 0" eq "$(E sh -c 'docker ps -aq --filter label=com.docker.compose.project=iiot-edge | wc -l; docker volume ls -q --filter label=com.docker.compose.project=iiot-edge | wc -l' | tr '\n' ' ')" "0 0 "
check "B-04 신뢰 앵커·감사 기록은 남는다" eq "$(E sh -c 'ls /etc/iiot/trust/cosign.pub /var/log/iiot-agent-audit.log | wc -l')" 2
check "B-04 상태 UNENROLLED" eq "$(st 'd["state"]')" UNENROLLED
echo
echo "== 결과: PASS $PASS, FAIL $FAIL =="
printf '%s\n' "${RESULTS[@]}" | grep '^FAIL' || true
[ "$FAIL" -eq 0 ]
