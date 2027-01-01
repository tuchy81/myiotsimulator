#!/usr/bin/env bash
# P4 v2.2/B16 e2e: iiot-site edge 명령만으로 등록 → 게시(S4-25, 계약 2.0 팩 스키마 S4-26) → 명령 링크 카탈로그(D11)
#   → iiot/v1 설정 변환(S4-27) → 꾸러미 → EST 등록 → 갱신 제한 → 접속 금지 중 갱신 거부(점검 A-03) → 폐기·재발급·삭제 (S4-24)
#   + 점검 B-19(중복 등록 409)·B-20(로그아웃 감사 기록)
# 잠금 안에서 실행: flock /tmp/iiot-docker.lock bash l35-dmz/spec04-site-stack/testkit/edge-v22/e2e.sh
# 필요: 이미지 iiot/site-console-api:p4e2e, iiot/est-proxy:p4e2e (java.Dockerfile --target runtime -t …), iiot/mosquitto:dev, openssl, curl, python3
# 격리 프로젝트 iiot-p4e2e, 호스트 포트 13081(콘솔 API)·18443(C20)·15000(레지스트리)·28083(EMQX API). 끝나면 down -v
set -u
HERE="$(cd "$(dirname "$0")" && pwd)"
REPO="$(cd "$HERE/../../../.." && pwd)"
export S="${E2E_WORK:-$(mktemp -d)}"
export INSTALL=$REPO/l35-dmz/spec04-site-stack/install
DC=(docker compose -f "$HERE/compose.yaml")
export IIOT_SITE_CLI_DIR="$S/cli"
CLI=(python3 "$INSTALL/lib/edge_cli.py" --console http://localhost:13081)
E=WELD-EDGE-031
PASS=0; FAIL=0
ok() { echo "PASS $*"; PASS=$((PASS+1)); }
bad() { echo "FAIL $*"; FAIL=$((FAIL+1)); }
chk() { local d="$1"; shift; if "$@"; then ok "$d"; else bad "$d"; fi; }
psql() { "${DC[@]}" exec -T postgres psql -U site -d site_console -tAc "$1"; }
api_get() { python3 - "$1" "$S/cli/session.cookies" <<'PY'
import http.cookiejar, sys, urllib.request
j = http.cookiejar.MozillaCookieJar(sys.argv[2]); j.load(ignore_discard=True)
print(urllib.request.build_opener(urllib.request.HTTPCookieProcessor(j)).open("http://localhost:13081" + sys.argv[1]).read().decode())
PY
}
api_post() { # $1 = 경로, $2 = JSON 본문(선택) → HTTP 코드 (CLI가 로그인해 둔 세션으로)
  python3 - "$1" "$S/cli/session.cookies" "${2:-}" <<'PY'
import http.cookiejar, sys, urllib.error, urllib.request
j = http.cookiejar.MozillaCookieJar(sys.argv[2]); j.load(ignore_discard=True)
req = urllib.request.Request("http://localhost:13081" + sys.argv[1], data=(sys.argv[3] or "{}").encode(), headers={"Content-Type": "application/json"}, method="POST")
try:
    print(urllib.request.build_opener(urllib.request.HTTPCookieProcessor(j)).open(req).status)
except urllib.error.HTTPError as e:
    print(e.code)
PY
}
emqx_api() { curl -s -u site-console:dev-emqx-secret "http://localhost:28083/api/v5$1"; }
cleanup() { "${DC[@]}" down -v >/dev/null 2>&1; }
trap cleanup EXIT

rm -rf "$S/pki" "$S/render" "$S/cli" "$S/w"; mkdir -p "$S/pki" "$S/render" "$S/w"
docker build -q -t iiot/dev-pki:p4e2e "$REPO/shared/dev-pki" >/dev/null
docker run --rm -e OWNER="$(id -u):$(id -g)" -e SITE=HHI-D01-P03 -e EDGES=WELD-EDGE-012 -v "$S/pki:/pki/out" iiot/dev-pki:p4e2e >/dev/null
cp "$INSTALL/site.yaml" "$S/site.yaml"; chmod a+rw "$S/site.yaml"
python3 "$INSTALL/lib/render.py" "$S/site.yaml" "$INSTALL/templates" "$S/render" IIOT_INSTALL_PROFILE=dev >/dev/null || { echo "render 실패"; exit 1; }
echo "site-console:dev-emqx-secret:administrator" > "$S/render/api_keys"
chmod -R a+rX "$S/pki" "$S/render"
t0=$(date +%s)
"${DC[@]}" up -d --wait >/dev/null 2>&1 || { echo "기동 실패"; "${DC[@]}" ps; "${DC[@]}" logs --tail=60 console-api est-proxy; exit 1; }
echo "기동 $(( $(date +%s) - t0 ))초"

mqtt() { # $1 = 인증서 디렉터리 (c.crt, k.pem) → 0이면 접속·발행 성공
  docker run --rm --network iiot-p4e2e_default -v "$1:/c:ro" -v "$S/pki/ca.crt:/ca.crt:ro" --entrypoint mosquitto_pub iiot/mosquitto:dev \
    -h mqtt.p03.local -p 8883 --cafile /ca.crt --cert /c/c.crt --key /c/k.pem -i "edge-$E" -V mqttv5 \
    -t "spBv1.0/HHI-D01-P03/NDATA/$E" -m x -q 1 >"$S/w/mqtt.out" 2>&1
}
newkey() { mkdir -p "$1"; openssl ecparam -name prime256v1 -genkey -noout 2>/dev/null | openssl pkcs8 -topk8 -nocrypt -out "$1/k.pem"; chmod 644 "$1/k.pem"
  openssl req -new -key "$1/k.pem" -subj "/CN=$E" -outform DER 2>/dev/null | base64 -w0 > "$1/csr.b64"; }
enroll() { # $1 dir, $2 token → HTTP 코드
  curl -s -o "$1/resp.b64" -w '%{http_code}' --cacert "$S/pki/ca.crt" -H "Authorization: Bearer $2" -H 'Content-Type: application/pkcs10' \
    --data-binary @"$1/csr.b64" https://localhost:18443/.well-known/est/simpleenroll
}
reenroll() { # $1 old dir, $2 new dir → HTTP 코드 (헤더는 $2/h)
  curl -s -D "$2/h" -o "$2/resp.b64" -w '%{http_code}' --cacert "$S/pki/ca.crt" --cert "$1/c.crt" --key "$1/k.pem" -H 'Content-Type: application/pkcs10' \
    --data-binary @"$2/csr.b64" https://localhost:18443/.well-known/est/simplereenroll
}
tocert() { base64 -d "$1/resp.b64" | openssl pkcs7 -inform DER -print_certs 2>/dev/null | sed -n '/BEGIN/,/END/p' > "$1/c.crt"; }

# ---- 등록·설정 (operator) ----
IIOT_SITE_USER=operator IIOT_SITE_PASSWORD=operator "${CLI[@]}" login >/dev/null
chk "edge add" "${CLI[@]}" add $E --ring ring-25 --org 용접
out=$("${CLI[@]}" add $E --ring ring-25 --org 용접 2>&1); rc=$?
chk "점검 B-19 같은 엣지를 다시 등록 → 409 (rc=$rc)" bash -c "[ $rc != 0 ] && grep -q 'HTTP 409' <<<'$out'"
cat > "$S/w/cfg-xgt.yaml" <<YAML
apiVersion: iiot/v2
kind: EdgeConfig
edgeNodeId: $E
groupId: HHI-D01-P03
ring: ring-25
brokerUrl: mqtts://mqtt.p03.local:8883
profiles: [core]
drivers: [{ name: xgt }]
devices:
  - deviceId: PLC-07
    connector: xgt
    endpoint: 10.20.3.17:2004
    params: { unitId: 3 }
    tags:
      - { tag: weld/current, addr: "%DW100", type: Float, engUnit: A }
YAML
sed 's/drivers: \[{ name: xgt }\]/drivers: [{ name: opcua }]/' "$S/w/cfg-xgt.yaml" > "$S/w/cfg-nodriver.yaml"
"${CLI[@]}" config put $E -f "$S/w/cfg-nodriver.yaml" >/dev/null
out=$("${CLI[@]}" publish $E 2>&1); rc=$?
chk "S4-25 drivers에 없는 connector → 게시 거부 (rc=$rc)" bash -c "[ $rc = 1 ] && grep -q 'not in drivers' <<<'$out'"
"${CLI[@]}" config put $E -f "$S/w/cfg-xgt.yaml" >"$S/w/put.out"; rc=$?
out=$("${CLI[@]}" publish $E 2>&1); rc2=$?
chk "S4-25 미러에 없는 드라이버 xgt → 저장은 되나 검증 오류, 게시 거부 (put rc=$rc, publish rc=$rc2)" bash -c "[ $rc = 1 ] && [ $rc2 = 1 ] && grep -q 'drivers\[xgt\]: not in catalog' <<<'$out'"
# 번들 키(cosign)로 서명한 팩은 카탈로그에서 서명 없음
python3 "$HERE/push_driver.py" http://localhost:15000 xgt 1.0.0 "$S/pki/cosign/cosign.key" >/dev/null
out=$("${CLI[@]}" publish $E 2>&1); rc=$?
chk "번들 키 서명 팩만 있으면 여전히 게시 거부 (rc=$rc)" bash -c "[ $rc = 1 ]"
python3 "$HERE/push_driver.py" http://localhost:15000 xgt 1.1.0 "$S/pki/driver-sign/driver-sign-2027.key" ring-25 >/dev/null
drv=$(api_get "/api/drivers?refresh=true")
chk "D11 카탈로그: xgt 1.1.0 서명 검증(driver-sign-2027)·스키마 있음, 1.0.0 무서명(번들 키), ring-25→1.1.0, 쓰는 엣지 1" python3 -c "
import json,sys; d=json.loads(sys.argv[1]); x=[r for r in d['drivers'] if r['name']=='xgt'][0]; v={a['version']:a for a in x['versions']}
assert v['1.1.0']['signed'] and v['1.1.0']['signedBy']=='driver-sign-2027' and v['1.1.0']['hasSchema'] and not v['1.0.0']['signed'], v
assert x['rings']=={'ring-25':'1.1.0'} and x['latest']=='1.1.0' and x['edgeCount']==1, x" "$drv"
# S4-26: 스키마 위반 → 게시 거부, 장치·경로별 사유
sed -e 's/unitId: 3/unitId: 999, speed: 1/' -e 's/"%DW100"/"DW100"/' "$S/w/cfg-xgt.yaml" > "$S/w/cfg-schema-bad.yaml"
"${CLI[@]}" config put $E -f "$S/w/cfg-schema-bad.yaml" >/dev/null
out=$("${CLI[@]}" publish $E 2>&1); rc=$?
vout=$("${CLI[@]}" validate $E 2>&1)
chk "S4-26 스키마 위반 게시 거부, 장치·경로별 사유 (rc=$rc)" bash -c "[ $rc = 1 ] && grep -q 'devices\[PLC-07\].params.unitId' <<<'$out' \
  && grep -q 'devices\[PLC-07\]' <<<'$vout' && grep -q 'params.speed' <<<'$vout' && grep -q 'tags\[weld/current\].addr' <<<'$vout'"
# D-4: 스키마 없는 팩을 쓰면 게시 거부
python3 "$HERE/push_driver.py" http://localhost:15000 nos 1.0.0 "$S/pki/driver-sign/driver-sign-2027.key" ring-25 --no-schema >/dev/null
sed 's/drivers: \[{ name: xgt }\]/drivers: [{ name: xgt }, { name: nos }]/' "$S/w/cfg-xgt.yaml" > "$S/w/cfg-noschema.yaml"
"${CLI[@]}" config put $E -f "$S/w/cfg-noschema.yaml" >/dev/null
out=$("${CLI[@]}" publish $E 2>&1); rc=$?
chk "D-4 스키마 없는 팩(nos) → 게시 거부 (rc=$rc)" bash -c "[ $rc = 1 ] && grep -q 'drivers\[nos\]: pack has no schema' <<<'$out'"
"${CLI[@]}" config put $E -f "$S/w/cfg-xgt.yaml" >/dev/null
chk "edge validate (카탈로그·스키마 통과)" "${CLI[@]}" validate $E
chk "edge publish" "${CLI[@]}" publish $E

# ---- 명령 링크 (B16-4·B16-8): D11 명령 링크 탭, 종류·저장소 검사, command.link 게시 ----
python3 "$HERE/push_driver.py" http://localhost:15000 xgt 1.0.0 "$S/pki/driver-sign/driver-sign-2027.key" ring-25 --kind cmdlink >/dev/null
python3 "$HERE/push_driver.py" http://localhost:15000 wrong 1.0.0 "$S/pki/driver-sign/driver-sign-2027.key" ring-25 --kind cmdlink --as-other-kind >/dev/null
python3 "$HERE/push_driver.py" http://localhost:15000 sneak 1.0.0 "$S/pki/driver-sign/driver-sign-2027.key" ring-25 --kind driver --as-other-kind >/dev/null
lnk=$(api_get "/api/cmdlinks?refresh=true")
drv=$(api_get "/api/drivers")
chk "D11 명령 링크: xgt 1.0.0 서명(드라이버 키)·리뷰 2인·스키마, wrong(드라이버 팩)·sneak(드라이버 저장소의 명령 링크)은 종류 불일치로 무효" python3 -c "
import json,sys; l=json.loads(sys.argv[1]); d=json.loads(sys.argv[2])
x={r['name']:r for r in l['cmdlinks']}; y={r['name']:r for r in d['drivers']}
v=x['xgt']['versions'][0]; assert v['usable'] and v['signedBy']=='driver-sign-2027' and v['hasSchema'] and v['review']['reviewers']==2 and x['xgt']['valid'], x['xgt']
w=x['wrong']['versions'][0]; assert not x['wrong']['valid'] and not w['usable'] and any(e.startswith('종류 불일치') for e in w['errors']), x['wrong']
s=y['sneak']['versions'][0]; assert not y['sneak']['valid'] and any(e.startswith('종류 불일치') for e in s['errors']), y['sneak']" "$lnk" "$drv"
out=$("${CLI[@]}" cmdlink list 2>&1); rc=$?
out2=$("${CLI[@]}" cmdlink show xgt 2>&1); rc2=$?
chk "iiot-site cmdlink list|show: 목록·스키마 표 (rc=$rc,$rc2)" bash -c "[ $rc = 0 ] && [ $rc2 = 0 ] && grep -q '^xgt' <<<'$out' && grep -q '^wrong' <<<'$out' && grep -q 'base' <<<'$out2' && grep -q 'params.ackTimeoutMs' <<<'$out2'"
out=$(IIOT_SITE_CONSOLE=http://localhost:13081 bash "$INSTALL/iiot-site" cmdlink list 2>&1 </dev/null); rc=$?
chk "iiot-site cmdlink (최상위 명령) 라우팅 (rc=$rc)" bash -c "[ $rc = 0 ] && grep -q '^xgt' <<<'$out'" 
cat > "$S/w/cfg-cmd.yaml" <<YAML
apiVersion: iiot/v2
kind: EdgeConfig
edgeNodeId: $E
groupId: HHI-D01-P03
ring: ring-25
brokerUrl: mqtts://mqtt.p03.local:8883
profiles: [core, cmd]
drivers: [{ name: xgt }]
commandLinks: [{ name: xgt }]
devices:
  - deviceId: PLC-07
    connector: xgt
    endpoint: 10.20.3.17:2004
    params: { unitId: 3 }
    tags:
      - { tag: weld/current_sp, addr: "%DW100", type: Float, engUnit: A }
    command:
      link: xgt
      base: "%DW500"
      params: { ackTimeoutMs: 2000 }
      whitelist: [ { commandCode: 1201, tag: weld/current_sp, min: 80.0, max: 320.0 } ]
YAML
sed -e 's/base: "%DW500"/base: "DB20"/' "$S/w/cfg-cmd.yaml" > "$S/w/cfg-cmd-bad.yaml"
"${CLI[@]}" config put $E -f "$S/w/cfg-cmd-bad.yaml" >/dev/null
out=$("${CLI[@]}" publish $E 2>&1); rc=$?
chk "S4-26 명령 링크 스키마 위반(command.base) → 게시 거부 (rc=$rc)" bash -c "[ $rc = 1 ] && grep -q 'devices\[PLC-07\].command.base' <<<'$out'"
sed -e 's/commandLinks: \[{ name: xgt }\]/commandLinks: [{ name: wrong, version: 1.0.0 }]/' -e 's/link: xgt/link: wrong/' "$S/w/cfg-cmd.yaml" > "$S/w/cfg-cmd-wrong.yaml"
"${CLI[@]}" config put $E -f "$S/w/cfg-cmd-wrong.yaml" >/dev/null
out=$("${CLI[@]}" publish $E 2>&1); rc=$?
chk "종류가 어긋난 명령 링크 팩 → 게시 거부 (rc=$rc)" bash -c "[ $rc = 1 ] && grep -q '종류 불일치' <<<'$out'"
"${CLI[@]}" config put $E -f "$S/w/cfg-cmd.yaml" >/dev/null
chk "command.link 설정 게시" "${CLI[@]}" publish $E
lnk=$(api_get "/api/cmdlinks/xgt")
chk "D11 명령 링크 상세: 쓰는 엣지 1 (장치 1), 스키마 행" python3 -c "
import json,sys; d=json.loads(sys.argv[1]); assert d['edgeCount']==1 and d['edges'][0]['devices']==1, d['edges']
rows={r['path']:r for r in d['versions'][0]['schemaRows']}; assert rows['base']['required'] and rows['base']['pattern']=='^%DW[0-9]+\$', rows" "$lnk"

# ---- S4-27: 계약 1.x 때 저장한 설정(iiot/v1) → 2.0으로 변환 ----
cat > "$S/w/cfg-v1.yaml" <<YAML
apiVersion: iiot/v1
kind: EdgeConfig
edgeNodeId: $E
groupId: HHI-D01-P03
ring: ring-25
brokerUrl: mqtts://mqtt.p03.local:8883
profiles: [core]
drivers: [{ name: xgt, allowWrite: true }]
devices:
  - deviceId: PLC-07
    connector: xgt
    endpoint: 10.20.3.17:2004
    unitId: 3
    tags:
      - { tag: weld/current, nodeId: "%DW100", type: Float, engUnit: A }
YAML
# 옛 콘솔이 저장해 둔 행을 흉내 낸다 (계약 1.x 때는 통과로 저장됨)
V1SQL=$(python3 -c "import sys;print(open(sys.argv[1]).read().replace(\"'\",\"''\"))" "$S/w/cfg-v1.yaml")
psql "update edge set config_yaml='$V1SQL', config_valid=true, config_errors='[]' where edge_node_id='$E'" >/dev/null
cfg=$(api_get "/api/edges/$E/config")
chk "S4-27 v1 행이 그대로 읽히고 변환 안내(needsMigration)" python3 -c "
import json,sys; c=json.loads(sys.argv[1]); assert c['needsMigration'] is True and 'apiVersion: iiot/v1' in c['yaml'], c" "$cfg"
out=$("${CLI[@]}" publish $E 2>&1); rc=$?
chk "S4-27 v1 설정 게시 거부 (rc=$rc)" bash -c "[ $rc = 1 ] && grep -q '2.0으로 변환' <<<'$out'"
out=$("${CLI[@]}" validate $E 2>&1); rc=$?
chk "S0-22 v1 검증 거부 + 변환 안내 (rc=$rc)" bash -c "[ $rc = 1 ] && grep -q 'config migrate' <<<'$out'"
out=$("${CLI[@]}" config migrate $E 2>"$S/w/mig.err"); rc=$?
still=$(psql "select config_yaml like 'apiVersion: iiot/v1%' from edge where edge_node_id='$E'")
chk "edge config migrate 미리보기: v2 결과, 저장 안 함 (rc=$rc, v1 유지=$still)" bash -c "[ $rc = 0 ] && grep -q 'iiot/v2' <<<'$out' && grep -q 'addr' <<<'$out' && grep -q 'unitId: 3' <<<'$out' && [ '$still' = t ]"
# 변환 실패 항목(명령 링크를 정할 수 없는 connector)이 있으면 --apply 거부
sed -e 's/profiles: \[core\]/profiles: [core, cmd]/' "$S/w/cfg-v1.yaml" > "$S/w/cfg-v1-cmd.yaml"
printf '    command:\n      base: "%%DW500"\n      whitelist: [ { commandCode: 1201, tag: weld/current, min: 0, max: 10 } ]\n' >> "$S/w/cfg-v1-cmd.yaml"
out=$("${CLI[@]}" config migrate $E -f "$S/w/cfg-v1-cmd.yaml" --apply 2>&1); rc=$?
chk "변환 실패 항목이 있으면 --apply 거부 (rc=$rc)" bash -c "[ $rc = 1 ] && grep -q 'no command link for connector xgt' <<<'$out'"
chk "edge config migrate --apply" "${CLI[@]}" config migrate $E --apply
cfg=$(api_get "/api/edges/$E/config")
chk "변환 저장 뒤 v2·검증 통과·변환 안내 없음 (S0-22 통과)" python3 -c "
import json,sys; c=json.loads(sys.argv[1]); assert c['needsMigration'] is False and c['valid'] is True and 'iiot/v2' in c['yaml'] and 'allowWrite' not in c['yaml'], c" "$cfg"
chk "변환한 설정 게시" "${CLI[@]}" publish $E

# ---- 등록 코드 → C20 교환 (엣지의 iiot-agent enroll --site 가 하는 일을 curl 로) ----
CASHA=$(openssl x509 -in "$S/pki/ca.crt" -outform DER | sha256sum | cut -d' ' -f1)
out=$("${CLI[@]}" code $E 2>/dev/null)
ECODE=$(sed -n 's/^등록 코드  *\([A-Z0-9-]*\).*/\1/p' <<<"$out")
chk "edge code: 8자 코드 + 엣지에서 실행할 명령 ($ECODE)" bash -c "[[ '$ECODE' =~ ^[A-Z2-9]{4}-[A-Z2-9]{4}\$ ]] && grep -q 'iiot-agent enroll --site est.p03.local' <<<'$out'"
redeem() { curl -s -o "$S/w/code.json" -w '%{http_code}' --cacert "$S/pki/ca.crt" -H 'Content-Type: application/json' -d "{\"code\":\"$1\"}" https://localhost:18443/.well-known/iiot/enroll-pack; }
chk "틀린 코드 → 401" [ "$(redeem ZZZZ-9999)" = 401 ]
chk "edge list: 등록 대기 PENDING (코드만 발급한 상태)" bash -c "\"\${@}\" list | grep $E | grep -q PENDING" _ "${CLI[@]}"
c=$(redeem "$(tr 'A-Z-' 'a-z ' <<<"$ECODE")")
chk "코드 교환 200 ($c): 등록 정보(registry·ra: site.yaml edgeEndpoints, raCaSha256=개발 CA DER SHA-256) + 새 1회용 토큰" python3 -c "
import json; p=json.load(open('$S/w/code.json'))
assert '$c'=='200' and p['v']==1 and p['edgeNodeId']=='$E' and p['groupId']=='HHI-D01-P03', p
assert p['registry']=='harbor.p03.local:5000' and p['ra']=='https://est.p03.local:8443' and len(p['raCaSha256'])==64, p
assert p['raCaSha256']=='$CASHA' and 'hosts' not in p, p
assert len(p['token'])>20 and p['expiresAt']>0, p"
row=$(psql "select redeem_count, used_at is null, length(code_hash), position('token' in pack_json) from enroll_code where edge_node_id='$E'")
chk "enroll_code: 교환 1회, 열려 있음, 해시만 저장, 저장된 꾸러미에 토큰 없음 ($row)" [ "$row" = "1|t|64|0" ]
chk "cert_event 에 코드 교환 기록" [ "$(psql "select count(*) from cert_event where edge_node_id='$E' and action='code' and result='OK'")" = 1 ]
TOKEN=$(python3 -c "import json;print(json.load(open('$S/w/code.json'))['token'])")
rm -f "$S/w/code.json"
chk "꾸러미·토큰 수동 발급 API 는 없다 (POST /pack, /tokens → 404·405)" bash -c "[[ '$(api_post "/api/edges/$E/pack")' =~ ^40[45]\$ ]] && [[ '$(api_post "/api/edges/$E/tokens")' =~ ^40[45]\$ ]]"
"${CLI[@]}" pack $E >/dev/null 2>&1; rc=$?
chk "iiot-site edge pack 은 없는 명령 (rc=$rc)" [ $rc = 2 ]

# ---- 코드로 받은 토큰 → EST ----
newkey "$S/w/c1"; code=$(enroll "$S/w/c1" "$TOKEN"); tocert "$S/w/c1"
chk "코드로 받은 토큰으로 simpleenroll 200 ($code)" [ "$code" = 200 ]
chk "인증서가 발급되면 등록 코드는 닫힌다 → 401" [ "$(redeem "$ECODE")" = 401 ]
FP=$(openssl pkey -in "$S/w/c1/k.pem" -pubout -outform DER 2>/dev/null | sha256sum | cut -d' ' -f1)
row=$(psql "select token_id is not null, key_fp, remote_addr from cert_event where edge_node_id='$E' and action='enroll' and result='OK'")
chk "cert_event 토큰 사용 기록: 토큰 ID·CSR 공개키 지문·출발지 IP ($row)" bash -c "[[ '$row' == t\|$FP\|* ]] && [ -n \"\$(cut -d'|' -f3 <<<'$row')\" ]"
chk "edge list: USED" bash -c "\"\${@}\" list | grep $E | grep -q USED" _ "${CLI[@]}"
chk "새 인증서로 8883 접속" mqtt "$S/w/c1"

# ---- 갱신 제한 (1시간 3회) ----
prev=c1; codes=""
for i in 2 3 4; do newkey "$S/w/c$i"; c=$(reenroll "$S/w/$prev" "$S/w/c$i"); tocert "$S/w/c$i"; codes="$codes $c"; prev=c$i; done
newkey "$S/w/c5"; c=$(reenroll "$S/w/c4" "$S/w/c5")
ra=$(grep -i '^retry-after:' "$S/w/c5/h" | tr -dc '0-9')
chk "simplereenroll 3회 200 ($codes), 4번째 429 + Retry-After ($c, ${ra}s)" bash -c "[ '$codes' = ' 200 200 200' ] && [ $c = 429 ] && [ ${ra:-0} -gt 3500 ]"
n=$(psql "select count(*) from cert where edge_node_id='$E' and replaced_by is not null")
m=$(psql "select count(*) from cert_event where edge_node_id='$E' and action='replace' and replaced_serial is not null")
chk "갱신으로 대체된 인증서 표시 cert.replaced_by=3, cert_event replace=3 ($n, $m)" bash -c "[ $n = 3 ] && [ $m = 3 ]"

# ---- 점검 A-03: 인증서 한 장만 폐기 → 엣지 접속 금지. 금지 중에는 다른 유효 인증서로 갱신할 수 없고, 금지가 저절로 풀리지 않는다 ----
OLD=$(psql "select serial from cert where edge_node_id='$E' and replaced_by is not null and revoked_at is null order by not_before limit 1")
code=$(api_post "/api/certs/$OLD/revoke" '{"reason":"e2e single"}')
chk "D7 인증서 한 장 폐기 ($OLD → $code), edge_ban 1건" bash -c "[ $code = 200 ] && [ \"$(psql "select count(*) from edge_ban where edge_node_id='$E'")\" = 1 ]"
newkey "$S/w/c6"; c=$(reenroll "$S/w/c4" "$S/w/c6")
row=$(psql "select result||':'||http_status from cert_event where edge_node_id='$E' and action='reenroll' order by id desc limit 1")
chk "금지 중 살아 있는 인증서(c4)로 simplereenroll → 403, cert_event BANNED ($c, $row)" bash -c "[ $c = 403 ] && [ '$row' = 'BANNED:403' ]"
sleep 6
live=$(psql "select count(*) from cert where edge_node_id='$E' and revoked_at is null and replaced_by is null")
chk "갱신 발급이 없어 금지가 풀리지 않음 (edge_ban $(psql "select count(*) from edge_ban"), 살아 있는 현행 인증서 $live)" bash -c "[ \"$(psql "select count(*) from edge_ban where edge_node_id='$E'")\" = 1 ] && [ $live = 1 ]"
mqtt "$S/w/c4"; rc=$?
chk "금지 중에는 살아 있는 인증서로도 8883 접속 거부 (rc=$rc)" [ $rc != 0 ]

# ---- 폐기 → 브로커 반영 ----
chk "edge revoke" "${CLI[@]}" revoke $E --reason e2e
bans=$(emqx_api "/banned" | python3 -c "import json,sys; print(sorted(f\"{b['as']}={b['who']}\" for b in json.load(sys.stdin)['data']))")
chk "EMQX banned: clientid edge-$E, username $E ($bans)" bash -c "grep -q 'clientid=edge-$E' <<<\"$bans\" && grep -q 'username=$E' <<<\"$bans\""
mqtt "$S/w/c4"; rc=$?
chk "폐기 뒤 재접속 거부 (rc=$rc: $(tr '\n' ' ' < "$S/w/mqtt.out" | cut -c1-80))" [ $rc != 0 ]
v=$(psql "select count(*) from cert where edge_node_id='$E' and revoked_at is null")
chk "살아 있는 인증서 0 ($v)" [ "$v" = 0 ]

# ---- 재발급 → 409 없이 등록 → 접속 금지 자동 해제 ----
out=$("${CLI[@]}" reissue $E 2>/dev/null)
ECODE2=$(sed -n 's/^등록 코드  *\([A-Z0-9-]*\).*/\1/p' <<<"$out")
chk "edge reissue: 새 등록 코드 + reenroll 명령 ($ECODE2)" bash -c "[[ '$ECODE2' =~ ^[A-Z2-9]{4}-[A-Z2-9]{4}\$ ]] && grep -q 'iiot-agent reenroll --site est.p03.local' <<<'$out'"
c=$(redeem "$ECODE2")
TOKEN2=$(python3 -c "import json;print(json.load(open('$S/w/code.json')).get('token',''))"); rm -f "$S/w/code.json"
chk "재발급 코드 교환 200 ($c)" [ "$c" = 200 ]
newkey "$S/w/r1"; code=$(enroll "$S/w/r1" "$TOKEN2"); tocert "$S/w/r1"
chk "재발급 코드로 받은 토큰으로 simpleenroll 200, 409 아님 ($code)" [ "$code" = 200 ]
for i in $(seq 1 20); do [ "$(emqx_api "/banned" | python3 -c "import json,sys; print(len(json.load(sys.stdin)['data']))")" = 0 ] && break; sleep 1; done
chk "새 인증서 발급 뒤 ${i}초 안에 접속 금지 해제" [ "$(psql "select count(*) from edge_ban")" = 0 ]
chk "재발급 인증서로 8883 접속" mqtt "$S/w/r1"

# ---- 삭제 (admin) ----
"${CLI[@]}" remove $E --yes >/dev/null 2>&1; rc=$?
chk "operator의 remove는 거부 (rc=$rc)" [ $rc = 3 ]
IIOT_SITE_USER=admin IIOT_SITE_PASSWORD=admin "${CLI[@]}" login >/dev/null
chk "admin edge remove" "${CLI[@]}" remove $E --yes
v=$(psql "select count(*) from cert where edge_node_id='$E' and revoked_at is null")
chk "삭제가 인증서 폐기 (살아 있는 인증서 $v)" [ "$v" = 0 ]
mqtt "$S/w/r1"; rc=$?
chk "삭제 뒤 재접속 거부 (rc=$rc)" [ $rc != 0 ]
a=$(psql "select string_agg(distinct action, ',') from audit where target='$E' or action like '%$E%'")
chk "감사 기록 (code·reissue·revoke·publish·migrate·DELETE)" bash -c "for k in /code /reissue /revoke /config/publish /config/migrate DELETE; do grep -q \"\$k\" <<<'$a' || exit 1; done"
code=$(api_post "/api/auth/logout")
n=$(psql "select count(*) from audit where action='LOGOUT' and actor='admin' and result='OK'")
chk "점검 B-20 로그아웃이 감사 기록에 남음 ($code, LOGOUT $n건)" bash -c "[ $code = 200 ] && [ $n = 1 ]"
echo "결과: PASS $PASS / FAIL $FAIL (기동부터 $(( $(date +%s) - t0 ))초)"
