#!/usr/bin/env bash
# 개발용 CA와 모든 파트가 쓰는 개발 인증서·키를 만든다. 이미 있으면 건너뛴다(멱등).
# 운영용 아님: 개인키를 파일로 만들고 읽기 권한을 넓게 준다(컨테이너 사용자 차이 때문).
#
# 출력 (OUT=/pki/out). 개인키는 모두 PKCS#8 PEM, 인증서 옆에는 ca.crt 사본을 둔다.
#   ca.crt ca.key                              dev CA (EC P-256, 10년). C20 개발 모드가 이 키로 발급한다
#   broker/server.{crt,key}                    C06 서버 (SAN DNS: $BROKER_HOST, site-broker, localhost)
#   est/server.{crt,key}                       C20 서버 (SAN DNS: $EST_HOST, est-proxy, localhost)
#   bridge/client.{crt,key}                    C07 (CN=bridge-{G}, OU={G}) — 사이트 브로커와 Kafka 양쪽에 쓴다
#   site-console/client.{crt,key}              사이트 콘솔 (CN=site-console-{G}, OU={G})
#   ext-adapter/client.{crt,key}               C08 (CN=ext-adapter-{G}, OU={G})
#   edges/{E}/client.{crt,key}                 C03 개발 모드 (CN={E}, OU={G}, SAN URI urn:iiot:{G}:{E})
#   kafka/server.{crt,key}                     Kafka 브로커 (SAN DNS: $KAFKA_HOSTS)
#   kafka-clients/{name}/client.{crt,key}      Kafka 클라이언트 (CN={name}) — $KAFKA_CLIENTS
#   cmd-sign/{kid}.{key,pub}                   명령 서명 Ed25519 (kid = $CMD_KID)
#   cosign/cosign.{key,pub}                    번들 서명 ECDSA P-256 (cosign 호환 공개키 PEM)
#   driver-sign/{dkid}.{key,pub}               드라이버 팩 서명 ECDSA P-256 (B05, 번들 키와 별도, dkid = $DRIVER_KID)
#   trust/{kid}.pub, trust/cosign.pub, trust/{dkid}.pub, trust/ca-roots.pem   엣지 호스트 /etc/iiot/trust 에 놓을 신뢰 앵커
#
# compose는 서비스 시작 전에 없는 바인드 경로를 root 소유로 만든다.
# 그래서 root로 실행하고 마지막에 OWNER(uid:gid)로 소유권을 돌려준다.
set -euo pipefail

OUT=${OUT:-/pki/out}
SITE=${SITE:-HHI-D01-P03}
BROKER_HOST=${BROKER_HOST:-mqtt.p03.local}
EST_HOST=${EST_HOST:-est.p03.local}
EDGES=${EDGES:-WELD-EDGE-012}
KAFKA_HOSTS=${KAFKA_HOSTS:-kafka-d01.hhi.local kafka kafka-1 kafka-2 kafka-3 localhost}
KAFKA_CLIENTS=${KAFKA_CLIENTS:-iiot-kafka-admin kafka-console kafka-console-maint c09-ingest c10-command c11-registry c12-state c13-registry c14-sink dev-test}
CMD_KID=${CMD_KID:-cmd-sign-2026q4}
DRIVER_KID=${DRIVER_KID:-driver-sign-2027}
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

# issue <dir> <subject> <san> <eku> [name]
issue() {
  local dir=$1 subj=$2 san=$3 eku=$4 name=${5:-client}
  if [[ -f "$dir/$name.crt" ]]; then echo "[pki] exists: $dir/$name.crt"; return; fi
  mkdir -p "$dir"
  newkey "$dir/$name.key"
  openssl req -new -key "$dir/$name.key" -subj "$subj" -out "$dir/$name.csr"
  {
    echo "basicConstraints=CA:FALSE"
    echo "keyUsage=critical,digitalSignature,keyAgreement"
    echo "extendedKeyUsage=$eku"
    [[ -n "$san" ]] && echo "subjectAltName=$san"
  } > "$dir/ext.cnf"
  openssl x509 -req -in "$dir/$name.csr" -CA ca.crt -CAkey ca.key -CAcreateserial -days "$DAYS" -sha256 \
    -extfile "$dir/ext.cnf" -out "$dir/$name.crt" 2>/dev/null
  rm -f "$dir/$name.csr" "$dir/ext.cnf"
  cp ca.crt "$dir/ca.crt"
  echo "[pki] issued $dir/$name.crt ($subj, SAN=$san)"
}

dns() { local s=""; for h in "$@"; do s+="${s:+,}DNS:$h"; done; echo "$s"; }

issue broker "/O=myiotsimulator/CN=$BROKER_HOST" "$(dns "$BROKER_HOST" site-broker localhost)" serverAuth server
issue est "/O=myiotsimulator/CN=$EST_HOST" "$(dns "$EST_HOST" est-proxy localhost)" serverAuth server
# 서비스 인증서: 사이트 브로커 ACL이 DN의 CN·OU를 읽는다
for svc in bridge site-console ext-adapter; do
  issue "$svc" "/OU=$SITE/CN=$svc-$SITE" "URI:urn:iiot:$SITE:$svc-$SITE" clientAuth
done
for e in $EDGES; do
  issue "edges/$e" "/OU=$SITE/CN=$e" "URI:urn:iiot:$SITE:$e" clientAuth
done
# shellcheck disable=SC2086
issue kafka "/O=myiotsimulator/CN=kafka" "$(dns $KAFKA_HOSTS)" "serverAuth,clientAuth" server
for c in $KAFKA_CLIENTS; do
  issue "kafka-clients/$c" "/CN=$c" "" clientAuth
done

mkdir -p cmd-sign cosign driver-sign trust
if [[ ! -f "cmd-sign/$CMD_KID.key" ]]; then
  echo "[pki] creating Ed25519 command signing key $CMD_KID"
  openssl genpkey -algorithm ed25519 -out "cmd-sign/$CMD_KID.key"
  openssl pkey -in "cmd-sign/$CMD_KID.key" -pubout -out "cmd-sign/$CMD_KID.pub"
fi
if [[ ! -f cosign/cosign.key ]]; then
  echo "[pki] creating bundle signing key (ECDSA P-256)"
  newkey cosign/cosign.key
  openssl pkey -in cosign/cosign.key -pubout -out cosign/cosign.pub
fi
cp "cmd-sign/$CMD_KID.pub" trust/
if [[ ! -f "driver-sign/$DRIVER_KID.key" ]]; then
  newkey "driver-sign/$DRIVER_KID.key"
  openssl pkey -in "driver-sign/$DRIVER_KID.key" -pubout -out "driver-sign/$DRIVER_KID.pub"
fi
cp cosign/cosign.pub trust/cosign.pub
cp "driver-sign/$DRIVER_KID.pub" trust/
cp ca.crt trust/ca-roots.pem

chmod -R a+rX "$OUT"
find "$OUT" -name '*.key' -exec chmod a+r {} +
[[ -n "${OWNER:-}" ]] && chown -R "$OWNER" "$OUT"
echo "[pki] done"
