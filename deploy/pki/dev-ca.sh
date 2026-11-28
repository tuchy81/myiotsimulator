#!/usr/bin/env bash
# 개발용 CA와 최초 기동에 필요한 인증서·키를 만든다. 이미 있으면 건너뛴다(멱등).
# 운영용 아님: 개인키를 파일로 만들고 읽기 권한을 넓게 준다(컨테이너 사용자 차이 때문).
#
# 출력 (OUT=/pki/out):
#   ca.crt ca.key                           dev CA (EC P-256, 10년)
#   broker/server.{crt,key}                 C06 서버 인증서 (SAN DNS)
#   bridge/client.{crt,key}                 C07 (CN=bridge-{G})
#   site-admin/client.{crt,key}             사이트 콘솔 모니터 (CN=site-admin-{G})
#   edges/{E}/client.{crt,key}              C03 (CN={E}, SAN URI urn:iiot:{G}:{E})
#   cmd-signing.key cmd-signing.pub         C10 명령 서명 Ed25519 키 (공개키는 엣지 디렉터리에도 복사)
#
# compose는 서비스 시작 전에 모든 컨테이너를 만들면서 없는 바인드 경로를 root 소유로 만든다.
# 그래서 root로 실행하고 마지막에 OWNER(uid:gid)로 소유권을 돌려준다.
set -euo pipefail

OUT=${OUT:-/pki/out}
SITE=${SITE:-HHI-D01-P03}
BROKER_HOST=${BROKER_HOST:-mqtt.p03.local}
EDGES=${EDGES:-WELD-EDGE-012}
DAYS=${DAYS:-365}

mkdir -p "$OUT"
cd "$OUT"

newkey() { openssl genpkey -algorithm EC -pkeyopt ec_paramgen_curve:P-256 -out "$1" 2>/dev/null; }

if [[ ! -f ca.crt ]]; then
  echo "[pki] creating dev CA"
  newkey ca.key
  openssl req -x509 -new -key ca.key -sha256 -days 3650 -subj "/O=myiotsimulator/CN=myiot dev CA" \
    -addext "basicConstraints=critical,CA:TRUE" -addext "keyUsage=critical,keyCertSign,cRLSign" -out ca.crt
fi

# issue <dir> <cn> <san> <eku>
issue() {
  local dir=$1 cn=$2 san=$3 eku=$4 name=${5:-client}
  if [[ -f "$dir/$name.crt" ]]; then echo "[pki] exists: $dir/$name.crt"; return; fi
  mkdir -p "$dir"
  newkey "$dir/$name.key"
  openssl req -new -key "$dir/$name.key" -subj "/O=myiotsimulator/CN=$cn" -out "$dir/$name.csr"
  cat > "$dir/ext.cnf" <<EXT
basicConstraints=CA:FALSE
keyUsage=critical,digitalSignature,keyAgreement
extendedKeyUsage=$eku
subjectAltName=$san
EXT
  openssl x509 -req -in "$dir/$name.csr" -CA ca.crt -CAkey ca.key -CAcreateserial -days "$DAYS" -sha256 \
    -extfile "$dir/ext.cnf" -out "$dir/$name.crt" 2>/dev/null
  rm -f "$dir/$name.csr" "$dir/ext.cnf"
  cp ca.crt "$dir/ca.crt"
  echo "[pki] issued $dir/$name.crt (CN=$cn, SAN=$san)"
}

issue broker "$BROKER_HOST" "DNS:$BROKER_HOST,DNS:site-broker" serverAuth server
issue bridge "bridge-$SITE" "URI:urn:iiot:$SITE:bridge-$SITE" clientAuth
issue site-admin "site-admin-$SITE" "URI:urn:iiot:$SITE:site-admin-$SITE" clientAuth
for e in $EDGES; do
  issue "edges/$e" "$e" "URI:urn:iiot:$SITE:$e" clientAuth
done

if [[ ! -f cmd-signing.key ]]; then
  echo "[pki] creating Ed25519 command signing key"
  openssl genpkey -algorithm ed25519 -out cmd-signing.key
  openssl pkey -in cmd-signing.key -pubout -out cmd-signing.pub
fi

for e in $EDGES; do cp cmd-signing.pub "edges/$e/cmd-signing.pub"; done

chmod -R a+rX "$OUT"
chmod a+r "$OUT"/*.key "$OUT"/*/*.key "$OUT"/edges/*/*.key 2>/dev/null || true
[[ -n "${OWNER:-}" ]] && chown -R "$OWNER" "$OUT"
echo "[pki] done"
