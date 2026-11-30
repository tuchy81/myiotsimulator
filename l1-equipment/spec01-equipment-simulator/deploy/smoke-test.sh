#!/usr/bin/env bash
# 단독 스택 확인: 올리기 → 확인 → down -v 를 한 번에 한다. 잠금을 잡고 부른다 (CONVENTIONS §2):
#   flock /tmp/iiot-docker.lock bash l1-equipment/spec01-equipment-simulator/deploy/smoke-test.sh
# 환경변수: SMOKE_SCENARIOS=0 이면 시나리오 7종을 건너뛴다. SMOKE_KEEP=1 이면 끝나도 내리지 않는다.
set -u
cd "$(dirname "$0")"
COMPOSE="docker compose -f compose.yaml"
API=http://localhost:8090
fail=0
note() { printf '\n== %s\n' "$*"; }
bad() { echo "FAIL: $*"; fail=1; }

cleanup() { [ "${SMOKE_KEEP:-0}" = 1 ] || $COMPOSE down -v >/dev/null 2>&1; }
trap cleanup EXIT

note "스택 올리기"
$COMPOSE up -d || { echo "compose up 실패"; exit 1; }
for i in $(seq 1 60); do
  s=$(curl -fs $API/actuator/health 2>/dev/null | python3 -c 'import sys,json;print(json.load(sys.stdin)["status"])' 2>/dev/null)
  [ "$s" = UP ] && break
  sleep 2
done
[ "${s:-}" = UP ] || { bad "헬스가 UP이 아니다"; $COMPOSE logs --tail 80 simulator; exit 1; }

note "헬스"
curl -fs $API/actuator/health | python3 -c 'import sys,json;d=json.load(sys.stdin);print(d["status"], d["components"]["simulator"]["details"])'

note "가상 PLC 목록 (GET /api/plcs)"
curl -fs $API/api/plcs | python3 -c '
import sys,json
for p in json.load(sys.stdin):
    print(p["deviceId"], p["status"], p["opcua"]["endpoint"], "ns=%d" % p["opcua"]["namespaceIndex"], "modbus", p["modbus"]["port"], "tags", p["tagCount"], "cmd", p["command"])'

note "지표 (/actuator/prometheus)"
curl -fs $API/actuator/prometheus | grep -E '^sim_(plcs|tags|tick_jitter_p95_ms) ' || bad "sim_ 지표 없음"

note "태그 읽기 · Modbus REAL 비교 · OPC UA HEL/ACK · Modbus로 명령 핸드셰이크"
python3 - <<'PY' || fail=1
import json, socket, struct, sys, time, urllib.request, urllib.parse

API = "http://localhost:8090"
CUR = '"DB10"."Weld"."Current"'
SP = '"DB10"."Weld"."CurrentSp"'
STATE = '"DB10"."Run"."State"'
ok = True

def http(method, path, body=None):
    req = urllib.request.Request(API + path, method=method,
                                 data=None if body is None else json.dumps(body).encode(),
                                 headers={"Content-Type": "application/json"})
    with urllib.request.urlopen(req, timeout=10) as r:
        raw = r.read()
        return json.loads(raw) if raw else None

def tag(plc, name):
    return http("GET", "/api/plcs/%s/tags/%s" % (plc, urllib.parse.quote(name, safe="")))

class Modbus:
    def __init__(self, port):
        self.s = socket.create_connection(("localhost", port), timeout=5)
        self.tx = 0
    def _rpc(self, pdu):
        self.tx += 1
        self.s.sendall(struct.pack(">HHHB", self.tx, 0, len(pdu) + 1, 1) + pdu)
        hdr = self._recv(7)
        _, _, ln, _ = struct.unpack(">HHHB", hdr)
        resp = self._recv(ln - 1)
        if resp[0] & 0x80:
            raise RuntimeError("modbus exception %d" % resp[1])
        return resp
    def _recv(self, n):
        buf = b""
        while len(buf) < n:
            c = self.s.recv(n - len(buf))
            if not c:
                raise RuntimeError("closed")
            buf += c
        return buf
    def read(self, addr, count):
        r = self._rpc(struct.pack(">BHH", 3, addr, count))
        return list(struct.unpack(">%dH" % count, r[2:2 + 2 * count]))
    def write(self, addr, words):
        self._rpc(struct.pack(">BHHB", 16, addr, len(words), 2 * len(words)) + struct.pack(">%dH" % len(words), *words))

def f32(hi, lo):
    return struct.unpack(">f", struct.pack(">HH", hi, lo))[0]

t = tag("PLC-03", CUR)
print("REST 태그:", t["name"], "=", t["value"], t["unit"], t["quality"], t["nodeId"], "HR", t["modbus"])

# S1-09: 값을 멈추고 REST(=OPC UA와 같은 원천)와 Modbus REAL을 비교한다
f = http("POST", "/api/faults", {"kind": "freeze", "plc": "PLC-03", "tag": CUR, "durationSec": 20})
time.sleep(0.3)
rest = tag("PLC-03", CUR)["value"]
m = Modbus(1504)
w = m.read(100, 2)
mod = f32(*w)
print("Modbus HR100-101 = 0x%04X 0x%04X → %.4f, REST %.4f" % (w[0], w[1], mod, rest))
if abs(mod - rest) > 1e-3:
    print("FAIL: Modbus REAL ≠ REST"); ok = False
http("DELETE", "/api/faults/" + f["id"])

# OPC UA: HEL → ACK (전송 계층만. 서비스 수준은 단위 테스트의 Milo 클라이언트가 본다)
url = b"opc.tcp://localhost:4842"
body = struct.pack("<IIIII", 0, 65536, 65536, 0, 0) + struct.pack("<I", len(url)) + url
s = socket.create_connection(("localhost", 4842), timeout=5)
s.sendall(b"HELF" + struct.pack("<I", 8 + len(body)) + body)
ack = s.recv(8)
s.close()
print("OPC UA 4842 HEL →", ack[:4].decode(errors="replace"))
if ack[:3] != b"ACK":
    print("FAIL: OPC UA ACK 없음"); ok = False

# S1-05: Modbus 레지스터로 명령 핸드셰이크 (베이스 HR 2000, 스펙 00 §3.3 오프셋)
http("PUT", "/api/plcs/PLC-03/tags/%s/value" % urllib.parse.quote(STATE, safe=""), {"value": 1})
BASE = 2000
seq = int(time.time()) & 0xFFFF or 1
hi, lo = struct.unpack(">HH", struct.pack(">f", 251.5))
m.write(BASE + 0, [int(time.time()) & 0xFFFF])            # HB_EDGE
m.write(BASE + 2, [seq, 1201, hi, lo])                    # CMD_SEQ, CMD_CODE, CMD_VALUE
t0 = time.time()
m.write(BASE + 6, [1])                                    # CMD_REQ
ack_ms = done_ms = None
while time.time() - t0 < 3:
    r = m.read(BASE, 13)
    ms = (time.time() - t0) * 1000
    if r[8]:
        print("FAIL: NAK reason", r[9]); ok = False; break
    if r[7] and ack_ms is None:
        ack_ms = ms
    if r[10]:
        done_ms = ms
        break
    time.sleep(0.01)
if done_ms is None:
    print("FAIL: DONE 없음"); ok = False
else:
    res = f32(r[11], r[12])
    print("명령 SEQ=%d CODE=1201 VALUE=251.5 → ACK +%.0fms, DONE +%.0fms, RESULT=%.2f, HB_PLC=%d" % (seq, ack_ms, done_ms, res, r[1]))
    if done_ms >= 1000 or abs(res - 251.5) > 1e-3:
        print("FAIL: 1초 초과 또는 RESULT 불일치"); ok = False
m.write(BASE + 6, [0])                                    # REQ=0 → ACK·DONE 0
r = m.read(BASE, 13)
print("REQ=0 뒤 ACK=%d DONE=%d, CurrentSp=%s" % (r[7], r[10], tag("PLC-03", SP)["value"]))
if r[7] or r[10]:
    print("FAIL: ACK·DONE이 남아 있다"); ok = False
http("DELETE", "/api/plcs/PLC-03/tags/%s/value" % urllib.parse.quote(STATE, safe=""))
last = http("GET", "/api/commands?plc=PLC-03")[0]
print("명령 로그:", {k: last[k] for k in ("seq", "code", "value", "verdict", "detail", "ackAt", "doneAt", "result")})
sys.exit(0 if ok else 1)
PY

if [ "${SMOKE_SCENARIOS:-1}" = 1 ]; then
  note "시나리오 7종 (S1-10). plc-outage-10min 은 speed=60"
  for sc in normal-operation plc-outage-10min:60 quality-degrade command-accept command-reject command-no-response bulk-tag-load; do
    name=${sc%%:*}; speed=1; [ "$sc" != "$name" ] && speed=${sc##*:}
    id=$(curl -fs -X POST "$API/api/scenarios/$name/run?speed=$speed" | python3 -c 'import sys,json;print(json.load(sys.stdin)["id"])')
    for i in $(seq 1 120); do
      st=$(curl -fs $API/api/scenarios/runs/$id | python3 -c 'import sys,json;print(json.load(sys.stdin)["status"])')
      [ "$st" != RUNNING ] && break
      sleep 1
    done
    curl -fs $API/api/scenarios/runs/$id | python3 -c '
import sys,json
r=json.load(sys.stdin)
okc=sum(1 for s in r["steps"] if s.get("ok"))
print("%-22s %-7s %d/%d 단계 성공" % (r["name"], r["status"], okc, len(r["steps"])))
for s in r["steps"]:
    if not s.get("ok"): print("   실패 단계 %d: %s → %s" % (s["index"]+1, json.dumps(s["spec"], ensure_ascii=False), s.get("message")))'
    [ "$st" = PASSED ] || bad "시나리오 $name: $st"
  done
fi

note "컨테이너 메모리"
docker stats --no-stream --format '{{.Name}} {{.MemUsage}}' $($COMPOSE ps -q) 2>/dev/null

echo
[ $fail = 0 ] && echo "SMOKE OK" || echo "SMOKE FAILED"
exit $fail
