#!/bin/sh
# C02 로컬 버스 진입점. 계정 파일(파일 내용 = 비밀번호)로 passwd를, 기본 ACL + 드라이버 ACL로 acl을 만든 뒤 Mosquitto를 띄운다.
#   기본 계정: /etc/iiot-localbus/{c01,c03,c04,c05}            (공통 번들 config/localbus/credentials)
#   드라이버 계정: /etc/iiot-localbus-render/credentials/c01-{name}   (C15가 render/localbus에 만든다, INTERFACES §1.3)
#   드라이버 ACL: /etc/iiot-localbus-render/acl.drivers          (C15가 엣지 설정으로 렌더링)
# 루트 파일시스템은 읽기 전용일 수 있다(R9). 만든 파일은 /mosquitto/run(tmpfs)에만 둔다.
# 드라이버 ACL은 허용된 줄만 받는다: user c01-{name}, 자기 장치의 raw·birth·conn·cmd/result 쓰기, cmd/write 읽기, cmd/alive 읽기.
# 그 밖의 줄(pattern, 와일드카드, 다른 토픽, user 줄 앞의 topic 줄)은 버리고 경고한다 — cmd/write 발행은 c04만 (S3-28).
set -eu
umask 077
CRED=${LOCAL_BUS_CREDENTIALS_DIR:-/etc/iiot-localbus}
RENDER=${LOCAL_BUS_RENDER_DIR:-/etc/iiot-localbus-render}
RUN=/mosquitto/run
mkdir -p "$RUN"
PW=$RUN/passwd
ACL=$RUN/acl
rm -f "$PW" "$ACL"
touch "$PW"
for u in c01 c03 c04 c05; do
  if [ ! -r "$CRED/$u" ]; then echo "[localbus] $CRED/$u missing, account $u disabled"; continue; fi
  mosquitto_passwd -b "$PW" "$u" "$(tr -d '\r\n' < "$CRED/$u")"
done
n=0
if [ -d "$RENDER/credentials" ]; then
  for f in "$RENDER"/credentials/*; do
    [ -f "$f" ] || continue
    u="$(basename "$f")"
    if ! echo "$u" | grep -Eq '^c01-[a-z][a-z0-9]{1,15}$'; then echo "[localbus] ignoring credential file $u (must be c01-{driver})"; continue; fi
    mosquitto_passwd -b "$PW" "$u" "$(tr -d '\r\n' < "$f")"
    n=$((n + 1))
  done
fi
cp /mosquitto/config/acl "$ACL"
if [ -r "$RENDER/acl.drivers" ]; then
  echo "" >> "$ACL"
  echo "# ---- $RENDER/acl.drivers (C15) ----" >> "$ACL"
  awk -v acl="$ACL" '
    BEGIN { inuser = 0; bad = 0 }
    /^[ \t]*(#|$)/ { next }
    {
      line = $0; sub(/[ \t]+$/, "", line)
      if (line ~ /^user c01-[a-z][a-z0-9]+$/ && length(line) <= 5 + 4 + 16) { print line >> acl; inuser = 1; next }
      if (inuser && (line ~ /^topic write local\/v1\/(raw|birth|conn|cmd\/result)\/[A-Z0-9-]+$/ \
                  || line ~ /^topic read local\/v1\/cmd\/write\/[A-Z0-9-]+$/ \
                  || line == "topic read local/v1/cmd/alive")) { print line >> acl; next }
      if (line ~ /^user /) inuser = 0   # 거부한 user 뒤의 topic 줄이 앞 사용자에게 붙지 않게
      print "[localbus] acl.drivers: rejected line: " line > "/dev/stderr"; bad++
    }
    END { if (bad > 0) print "[localbus] acl.drivers: " bad " line(s) rejected" > "/dev/stderr" }
  ' "$RENDER/acl.drivers"
fi
echo "[localbus] accounts: base 4 + driver $n"
chown -R mosquitto:mosquitto "$RUN"
chmod 0700 "$PW" "$ACL"
exec /docker-entrypoint.sh "$@"
