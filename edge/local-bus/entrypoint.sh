#!/bin/sh
# 모듈별 계정 비밀번호 파일을 환경변수로 만든 뒤 Mosquitto를 띄운다.
set -eu
umask 077
PW=/mosquitto/config/passwd
rm -f "$PW"
touch "$PW"
for u in c01 c03 c04 c05; do
  var="LOCAL_BUS_PASSWORD_$(echo "$u" | tr a-z A-Z)"
  eval "pass=\${$var:-}"
  if [ -z "$pass" ]; then echo "[local-bus] $var not set, account $u disabled"; continue; fi
  mosquitto_passwd -b "$PW" "$u" "$pass"
done
chown mosquitto:mosquitto "$PW" /mosquitto/config/acl
chmod 0700 "$PW"
chmod 0700 /mosquitto/config/acl
exec /docker-entrypoint.sh "$@"
