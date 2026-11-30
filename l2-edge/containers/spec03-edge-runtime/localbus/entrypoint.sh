#!/bin/sh
# 번들 기본 설정의 계정 파일(/etc/iiot-localbus/{c01,c03,c04,c05}, 파일 내용이 비밀번호)로 passwd를 만든 뒤 Mosquitto를 띄운다.
set -eu
umask 077
CRED=${LOCAL_BUS_CREDENTIALS_DIR:-/etc/iiot-localbus}
mkdir -p /mosquitto/run
PW=/mosquitto/run/passwd
rm -f "$PW"
touch "$PW"
for u in c01 c03 c04 c05; do
  if [ ! -r "$CRED/$u" ]; then echo "[localbus] $CRED/$u missing, account $u disabled"; continue; fi
  mosquitto_passwd -b "$PW" "$u" "$(tr -d '\r\n' < "$CRED/$u")"
done
chown -R mosquitto:mosquitto /mosquitto/run /mosquitto/config/acl
chmod 0700 "$PW" /mosquitto/config/acl
exec /docker-entrypoint.sh "$@"
