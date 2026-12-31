#!/bin/bash
# 개발 모드 연기 시험 (가짜 PLC 또는 스펙 01 시뮬레이터 + 사이트 스텁). 올리기 → 확인 → down -v 까지 한 번에 한다.
#   flock /tmp/iiot-docker.lock dev/smoke.sh                      (이미지는 미리 빌드해 둔다: bundle/ci/build-bundle.sh build)
#   SMOKE_TARGET=sim flock /tmp/iiot-docker.lock dev/smoke.sh     (스펙 01 시뮬레이터, OPC UA)
#   SMOKE_WRITE_VIA=driver flock /tmp/iiot-docker.lock dev/smoke.sh   (가짜 PLC + 쓰기 대행: 명령을 modbus 드라이버 팩이 쓴다, S3-25)
# 같은 PC에 다른 iiot-edge 스택이 있으면 COMPOSE_PROJECT_NAME=iiot-edge-v22 처럼 다른 프로젝트 이름으로 돌린다 (그 프로젝트만 down -v).
# 수집은 collector-host + 드라이버 팩(out/drivers/{name}/pack)이다 (B05). 팩은 bundle/ci/build-bundle.sh build가 만든다.
# 확인하는 것: STATE online 전 발행 없음 → BIRTH·DATA / STATE offline → HOLD·저널 적재 / online → REPLAY(is_historical)
#             명령 수락(RECEIVED→EXECUTED→VERIFIED)과 거부 / 저널 검사기 유실 0 / 헬스·섀도
set -uo pipefail
cd "$(dirname "$0")/.."
# SMOKE_TARGET=fakeplc(기본): 시험 키트의 가짜 PLC(Modbus). SMOKE_TARGET=sim: 스펙 01 시뮬레이터(OPC UA, iiot/equipment-simulator:dev)
SMOKE_TARGET="${SMOKE_TARGET:-fakeplc}"
if [ "$SMOKE_TARGET" = "sim" ]; then
  export DEV_ENV_FILE="${DEV_ENV_FILE:-dev/.env.sim.example}"
  COLLECTOR=collector-opcua
else
  export DEV_ENV_FILE="${DEV_ENV_FILE:-dev/.env.example}"
  COLLECTOR=collector-modbus
  if [ "${SMOKE_WRITE_VIA:-}" = "driver" ]; then
    export DEV_RENDER_DIR=../dev/render-fakeplc-proxy DEV_ALLOW_WRITE=true
  fi
fi
export DEV_STATE_INITIAL=offline
DC="dev/up.sh"
STUB=http://localhost:8185
UP=http://localhost:8181
HOLD_SEC="${HOLD_SEC:-40}"
fail=0

say() { echo; echo "=== $* ==="; }
j() { python3 -c "import sys,json; d=json.load(sys.stdin); print(eval(sys.argv[1]))" "$1"; }
check() { # check <설명> <조건 결과(true/false)>
  if [ "$2" = "True" ] || [ "$2" = "true" ]; then echo "  PASS  $1"; else echo "  FAIL  $1 ($2)"; fail=1; fi
}
wait_http() { for _ in $(seq 1 90); do curl -fs "$1" >/dev/null 2>&1 && return 0; sleep 2; done; echo "timeout waiting for $1"; return 1; }
edge() { curl -fs $STUB/stats | j "d['edges'].get('WELD-EDGE-012',{}).get($1)"; }
cnt() { curl -fs $STUB/stats | j "d['edges'].get('WELD-EDGE-012',{}).get('counts',{}).get('$1',0)"; }

# 설비 쪽 장애 주입: none | reject | timeout | drift
SIM_API="localhost:8090/api"
plc_fault() {
  if [ "$SMOKE_TARGET" = "sim" ]; then
    for id in $($DC exec -T plc-sim curl -fs $SIM_API/faults | python3 -c "import sys,json; print(' '.join(str(f['id']) for f in json.load(sys.stdin)))"); do
      $DC exec -T plc-sim curl -fs -X DELETE "$SIM_API/faults/$id" >/dev/null
    done
    case "$1" in
      reject) body='{"kind":"cmdReject","plc":"PLC-03","reason":3}' ;;
      timeout) body='{"kind":"cmdTimeout","plc":"PLC-03"}' ;;
      drift) body='{"kind":"readbackDrift","plc":"PLC-03","drift":5}' ;;
      *) return 0 ;;
    esac
    $DC exec -T plc-sim curl -fs -X POST "$SIM_API/faults" -H 'Content-Type: application/json' -d "$body" >/dev/null
  else
    $DC exec -T fake-plc curl -fs -X POST "localhost:8080/fakeplc/fault/$1" >/dev/null
  fi
}
plc_down() {
  if [ "$SMOKE_TARGET" = "sim" ]; then
    $DC exec -T plc-sim curl -fs -X POST "$SIM_API/faults" -H 'Content-Type: application/json' -d '{"kind":"disconnect","plc":"PLC-03","durationSec":14}' >/dev/null
  else
    $DC stop fake-plc >/dev/null 2>&1
  fi
}
plc_up() { [ "$SMOKE_TARGET" = "sim" ] || $DC start fake-plc >/dev/null 2>&1; }
plc_prepare() { # 시뮬레이터: 인터록(운전 상태 = 1)에 걸리지 않게 Run.State를 1로 고정한다
  [ "$SMOKE_TARGET" = "sim" ] || return 0
  $DC exec -T plc-sim curl -fs -X PUT "$SIM_API/plcs/PLC-03/tags/%22DB10%22.%22Run%22.%22State%22/value" \
    -H 'Content-Type: application/json' -d '{"value":1}' >/dev/null
}

cleanup() { say "down -v"; $DC down -v --remove-orphans >/dev/null 2>&1; }
trap cleanup EXIT

say "up (STATE는 offline으로 시작)"
$DC up -d 2>&1 | tail -3
wait_http $STUB/actuator/health && wait_http $UP/actuator/health && wait_http http://localhost:8183/actuator/health \
  && wait_http http://localhost:8182/actuator/health || { $DC ps; $DC logs --tail 30; exit 1; }
$DC ps --format 'table {{.Service}}\t{{.Status}}'

say "1. STATE online 전에는 발행하지 않는다"
sleep 12
curl -fs $UP/api/uplink/status | j "{k:d[k] for k in ('state','connected','hostOnline','cursor')}"
check "journal_state HOLD" "$(curl -fs $UP/api/uplink/status | j "d['state']=='HOLD'")"
check "스텁이 받은 Sparkplug 메시지 0건" "$(curl -fs $STUB/stats | j "len(d['edges'])==0")"

say "2. STATE online → NBIRTH, DBIRTH, DDATA"
curl -fs -X POST $STUB/state/online; echo
sleep 15
curl -fs $STUB/stats | j "d['edges']['WELD-EDGE-012']['counts']"
check "NBIRTH 수신" "$( [ "$(cnt NBIRTH)" -ge 1 ] && echo true || echo false)"
check "DBIRTH 수신" "$( [ "$(cnt DBIRTH)" -ge 1 ] && echo true || echo false)"
check "DDATA 수신" "$( [ "$(cnt DDATA)" -ge 5 ] && echo true || echo false)"
check "BIRTH 전 DATA 없음" "$( [ "$(edge "'dataBeforeBirth'")" = "0" ] && echo true || echo false)"
check "seq 누락 없음" "$( [ "$(edge "'seqGaps'")" = "0" ] && echo true || echo false)"
for _ in $(seq 1 20); do [ "$(curl -fs $UP/api/uplink/status | j "d['state']")" = "LIVE" ] && break; sleep 2; done
check "밀린 분량 재전송 뒤 LIVE" "$(curl -fs $UP/api/uplink/status | j "d['state']=='LIVE'")"

say "3. STATE offline ${HOLD_SEC}초 → HOLD, 저널 적재 (S3-04)"
curl -fs -X POST $STUB/state/offline; echo
sleep 3
before="$(cnt DDATA)"
sleep "$HOLD_SEC"
after="$(cnt DDATA)"
curl -fs $UP/internal/stats; echo
check "HOLD" "$(curl -fs $UP/api/uplink/status | j "d['state']=='HOLD'")"
check "발행 중지 (DDATA $before → $after)" "$( [ "$before" = "$after" ] && echo true || echo false)"
check "offline 동안 발행 0건" "$(curl -fs $STUB/stats | j "d['publishedWhileOffline']==0")"
check "buffer_bytes 증가" "$(curl -fs $UP/internal/stats | j "d['bufferBytes']>0 and d['journalState']=='HOLD'")"
hist_before="$(edge "'historicalMetrics'")"

say "4. STATE online → REPLAY (is_historical), 끝나면 LIVE"
curl -fs -X POST $STUB/state/online; echo
sleep 3
curl -fs $UP/internal/stats; echo
check "REPLAY 진입" "$(curl -fs $UP/api/uplink/status | j "d['state'] in ('REPLAY','LIVE')")"
for _ in $(seq 1 60); do [ "$(curl -fs $UP/api/uplink/status | j "d['state']")" = "LIVE" ] && break; sleep 2; done
curl -fs $UP/api/uplink/status | j "{k:d[k] for k in ('state','cursor','replayed','pendingBytes','published')}"
hist_after="$(edge "'historicalMetrics'")"
check "LIVE 복귀" "$(curl -fs $UP/api/uplink/status | j "d['state']=='LIVE'")"
check "is_historical 재전송 ($hist_before → $hist_after)" "$( [ "$hist_after" -gt "$hist_before" ] && echo true || echo false)"
check "seq 누락 없음" "$( [ "$(edge "'seqGaps'")" = "0" ] && echo true || echo false)"

say "4b. 연결 강제 끊김 → 재접속 (S3-06): 사이트 스텁 브로커 재시작"
h1="$(edge "'historicalMetrics'")"
$DC restart site-broker >/dev/null 2>&1
sleep 20
for _ in $(seq 1 40); do [ "$(curl -fs $UP/api/uplink/status | j "d['state']")" = "LIVE" ] && break; sleep 2; done
h2="$(edge "'historicalMetrics'")"
check "재접속 뒤 직전 구간을 is_historical로 재전송 ($h1 → $h2)" "$( [ "$h2" -gt "$h1" ] && echo true || echo false)"
check "LIVE 복귀" "$(curl -fs $UP/api/uplink/status | j "d['state']=='LIVE'")"

say "4c. uplink 재기동 (S3-08): 로컬 버스 큐로 유실 없음"
$DC restart uplink >/dev/null 2>&1
wait_http $UP/actuator/health
for _ in $(seq 1 40); do [ "$(curl -fs $UP/api/uplink/status | j "d['state']")" = "LIVE" ] && break; sleep 2; done
curl -fs $UP/api/uplink/status | j "{k:d[k] for k in ('state','bdSeq','cursor','errors','replayed')}"
check "재기동 뒤 LIVE" "$(curl -fs $UP/api/uplink/status | j "d['state']=='LIVE'")"
sleep 5

say "5. 저널 검사기: 유실·중복·순서"
# 커서를 멈춘 뒤(STATE offline) 스텁이 받은 것과 저널을 맞춰 본다. 흐르는 중에 비교하면 방금 보낸 기록이 유실로 보인다
curl -fs -X POST $STUB/state/offline >/dev/null
sleep 3
curl -fs $STUB/received > /tmp/iiot-smoke-received.txt
docker run --rm -v "${COMPOSE_PROJECT_NAME:-iiot-edge}_uplink-journal":/var/lib/iiot/buffer -v /tmp/iiot-smoke-received.txt:/received.txt:ro \
  iiot/edge-testkit:dev journal-inspect --dir /var/lib/iiot/buffer --received /received.txt > /tmp/iiot-smoke-inspect.txt 2>&1
rc=$?
tail -8 /tmp/iiot-smoke-inspect.txt
check "저널 검사기 통과 (유실 0)" "$( [ "$rc" = "0" ] && echo true || echo false)"
# 처음부터 지금까지(HOLD, 브로커 재시작, uplink 재기동 포함) 1초 주기 태그의 수집 시각에 빈틈이 없는지 본다
gap="$(python3 - <<'PY'
ts = sorted(int(l.split('|')[2]) for l in open('/tmp/iiot-smoke-received.txt') if l.startswith('PLC-03|weld/current|'))
gaps = [b - a for a, b in zip(ts, ts[1:])]
print(len(ts), max(gaps) if gaps else -1)
PY
)"
echo "  weld/current 수신 점 수와 최대 간격(ms): $gap"
check "수집 시각 빈틈 없음 (최대 간격 3.5초 이하)" "$( [ "$(echo "$gap" | cut -d' ' -f2)" -le 3500 ] && [ "$(echo "$gap" | cut -d' ' -f1)" -ge 60 ] && echo true || echo false)"
curl -fs -X POST $STUB/state/online >/dev/null
for _ in $(seq 1 40); do [ "$(curl -fs $UP/api/uplink/status | j "d['state']")" = "LIVE" ] && break; sleep 2; done

say "6. 명령 수락: RECEIVED → EXECUTED → VERIFIED (S3-12)"
curl -fs -X POST $STUB/reset >/dev/null
plc_prepare
r="$(curl -fs -X POST $STUB/cmd -H 'Content-Type: application/json' \
  -d '{"deviceId":"PLC-03","commandCode":1201,"tag":"weld/current_sp","value":245.0,"ttlMs":60000,"precondition":{"tag":"weld/current_sp","equals":240.0,"tolerance":0.5}}')"
id="$(echo "$r" | j "d['commandId']")"; jws="$(echo "$r" | j "d['jws']")"
sleep 5
curl -fs $STUB/acks | j "[(a['ack']['stage'],a['ack']['reasonCode'],a['ack']['readbackValue']) for a in d]"
check "RECEIVED → EXECUTED → VERIFIED" "$(curl -fs $STUB/acks | j "[a['ack']['stage'] for a in d if a['ack']['commandId']=='$id']==['RECEIVED','EXECUTED','VERIFIED']")"

say "7. 명령 거부 (S3-13, 14, 15)"
expect_reject() { # expect_reject <설명> <사유> <본문>
  curl -fs -X POST $STUB/reset >/dev/null
  curl -fs -X POST $STUB/cmd -H 'Content-Type: application/json' -d "$3" >/dev/null
  sleep "${4:-2}"
  got="$(curl -fs $STUB/acks | j "[(a['ack']['stage'],a['ack']['reasonCode']) for a in d]")"
  check "$1 → $2  $got" "$(curl -fs $STUB/acks | j "[(a['ack']['stage'],a['ack']['reasonCode']) for a in d][-1]==('REJECTED','$2')")"
}
B='"deviceId":"PLC-03","commandCode":1201,"tag":"weld/current_sp"'
curl -fs -X POST $STUB/reset >/dev/null
curl -fs -X POST $STUB/cmd/raw/WELD-EDGE-012 -H 'Content-Type: text/plain' -d "$jws" >/dev/null; sleep 2
check "같은 commandId 재전송 → E_DUP" "$(curl -fs $STUB/acks | j "[(a['ack']['stage'],a['ack']['reasonCode']) for a in d][-1]==('REJECTED','E_DUP')")"
expect_reject "서명 변조" E_SIG "{$B,\"value\":250.0,\"mutate\":\"badSig\"}"
expect_reject "모르는 kid" E_SIG "{$B,\"value\":250.0,\"mutate\":\"unknownKid\"}"
expect_reject "다른 사이트" E_TARGET "{$B,\"value\":250.0,\"mutate\":\"wrongSite\"}"
expect_reject "모르는 장치" E_TARGET "{\"deviceId\":\"PLC-99\",\"commandCode\":1201,\"tag\":\"weld/current_sp\",\"value\":250.0}"
expect_reject "만료" E_EXPIRED "{$B,\"value\":250.0,\"mutate\":\"expired\"}"
expect_reject "화이트리스트 범위 밖" E_WHITELIST "{$B,\"value\":400.0}"
expect_reject "화이트리스트에 없는 코드" E_WHITELIST "{\"deviceId\":\"PLC-03\",\"commandCode\":9999,\"tag\":\"weld/current_sp\",\"value\":250.0}"
expect_reject "precondition 불일치" E_PRECONDITION "{$B,\"value\":250.0,\"precondition\":{\"tag\":\"weld/current_sp\",\"equals\":100.0,\"tolerance\":0.5}}"
plc_fault reject
expect_reject "PLC NAK" E_PLC_REJECT "{$B,\"value\":250.0}" 3
plc_fault timeout
expect_reject "PLC 무응답" E_PLC_TIMEOUT "{$B,\"value\":250.0}" 5
plc_fault drift
expect_reject "재읽기 불일치" E_READBACK "{$B,\"value\":250.0}" 6
plc_fault none
echo disabled > dev/local/cmd-switch
expect_reject "로컬 스위치 끔" E_LOCAL_DISABLED "{$B,\"value\":250.0}"
echo enabled > dev/local/cmd-switch
if [ "$SMOKE_TARGET" = "sim" ]; then $DC exec -T plc-sim curl -fs "$SIM_API/commands?plc=PLC-03&limit=3"; else $DC exec -T fake-plc curl -fs localhost:8080/fakeplc; fi; echo

say "7b. PLC 끊김 → DDEATH, 복귀 → DBIRTH (S3-11)"
dd="$(cnt DDEATH)"; db="$(cnt DBIRTH)"
plc_down
sleep 12
check "DDEATH 수신 ($dd → $(cnt DDEATH))" "$( [ "$(cnt DDEATH)" -gt "$dd" ] && echo true || echo false)"
plc_up
for _ in $(seq 1 30); do [ "$(cnt DBIRTH)" -gt "$db" ] && break; sleep 2; done
check "복귀 뒤 DBIRTH ($db → $(cnt DBIRTH))" "$( [ "$(cnt DBIRTH)" -gt "$db" ] && echo true || echo false)"
sleep 5

say "8. 헬스(NDATA _sys/*)와 섀도"
curl -fs -X POST $STUB/shadow/WELD-EDGE-012 -H 'Content-Type: application/json' \
  -d '{"version":1,"scanIntervalMs":{"PLC-03":500},"logLevel":"DEBUG","trustKeys":["x"]}' >/dev/null
sleep 20
curl -fs $STUB/stats | j "{k:v for k,v in d['edges']['WELD-EDGE-012']['sys'].items()}"
check "NDATA 수신" "$( [ "$(cnt NDATA)" -ge 1 ] && echo true || echo false)"
check "_sys/journal_state = LIVE" "$(curl -fs $STUB/stats | j "d['edges']['WELD-EDGE-012']['sys'].get('_sys/journal_state')=='LIVE'")"
check "_sys/cmd_local_enabled 보고" "$(curl -fs $STUB/stats | j "'_sys/cmd_local_enabled' in d['edges']['WELD-EDGE-012']['sys']")"
check "_sys/plc_conn/PLC-03 = true" "$(curl -fs $STUB/stats | j "d['edges']['WELD-EDGE-012']['sys'].get('_sys/plc_conn/PLC-03')==True")"
curl -fs $STUB/shadow; echo
check "shadow/reported: 수집 주기 적용, trustKeys 거부" "$(curl -fs $STUB/shadow | j "(lambda r: r['applied']['scanIntervalMs']=={'PLC-03':500} and r['rejected'][0]['key']=='trustKeys')(json.loads(d['WELD-EDGE-012']))")"
check "커넥터 수집 주기 500ms" "$($DC exec -T $COLLECTOR curl -fs localhost:8080/internal/stats | j "[x for x in d['devices'] if x['deviceId']=='PLC-03'][0]['scanIntervalMs']==500")"

say "9. NCMD Rebirth (S3-07)"
nb="$(cnt NBIRTH)"
curl -fs -X POST $STUB/rebirth/WELD-EDGE-012 >/dev/null; sleep 3
check "NBIRTH 재발행 ($nb → $(cnt NBIRTH))" "$( [ "$(cnt NBIRTH)" -gt "$nb" ] && echo true || echo false)"

say "9b. 드라이버 팩·상태 파일 (B05, B14 (8))"
$DC exec -T $COLLECTOR curl -fs localhost:8080/internal/stats; echo
check "수집 호스트가 드라이버 팩을 올림 (driverVer 1.0.0, hostVer 2.0.0)" "$($DC exec -T $COLLECTOR curl -fs localhost:8080/internal/stats | j "d['driverVer']=='1.0.0' and d['hostVer']=='2.0.0'")"
check "장치별 tags·tagsGood·ratePerSec" "$($DC exec -T $COLLECTOR curl -fs localhost:8080/internal/stats | j "(lambda x: x['tags']==4 and x['tagsGood']>=1 and x['ratePerSec']>0)([x for x in d['devices'] if x['deviceId']=='PLC-03'][0])")"
st="$($DC exec -T health cat /run/iiot/status/edge-status.json)"
echo "$st" | head -c 600; echo
check "edge-status.json: 5초 안 ts, 수집기·업링크·명령" "$(echo "$st" | python3 -c "import sys,json,time; d=json.load(sys.stdin); print(time.time()*1000-d['ts']<15000 and d['edgeNodeId']=='WELD-EDGE-012' and d['collectors'][0]['devices'][0]['deviceId']=='PLC-03' and d['uplink']['journalState']=='LIVE' and d['cmd'] is not None)")"
check "_sys/connector_ver = {name}@{version}" "$(curl -fs $STUB/stats | j "'@1.0.0' in str(d['edges']['WELD-EDGE-012']['sys'].get('_sys/connector_ver'))")"
if [ "${SMOKE_WRITE_VIA:-}" = "driver" ]; then
  check "쓰기 대행 장치 (writeProxy)" "$($DC exec -T $COLLECTOR curl -fs localhost:8080/internal/stats | j "d['allowWrite'] and d['devices'][0]['writeProxy']")"
  $DC logs --tail 40 $COLLECTOR 2>&1 | grep -E "write |HB_EDGE|alive" | tail -6
  say "9c. C04 강제 종료 → 3초 안에 HB_EDGE 정지 (S3-27)"
  $DC kill cmd >/dev/null 2>&1
  sleep 5
  check "HB_EDGE 정지 로그" "$($DC logs --tail 50 $COLLECTOR 2>&1 | grep -q 'HB_EDGE stopped' && echo true || echo false)"
  $DC start cmd >/dev/null 2>&1
fi

say "10. 지표·로그"
curl -fs $UP/actuator/prometheus | grep -E '^iiot_uplink_(journal_state|published_total|replayed_total|buffer_dropped_total)' | head -12
$DC logs --tail 200 uplink 2>&1 | grep -E 'HOLD|REPLAY|LIVE|identity|STATE' | tail -12

echo
[ "$fail" = "0" ] && echo "SMOKE RESULT: PASS" || echo "SMOKE RESULT: FAIL"
exit $fail
