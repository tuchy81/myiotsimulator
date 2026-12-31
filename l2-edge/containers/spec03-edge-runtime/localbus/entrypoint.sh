#!/bin/sh
# C02 로컬 버스 진입점 (PID 1, B16-7, INTERFACES-v2.3 §6). localbus-render로 passwd·acl을 만들고 Mosquitto를 자식으로 띄운 뒤
# SIGHUP을 기다린다. SIGHUP을 받으면 localbus-render로 다시 만들고 Mosquitto에 SIGHUP을 넘긴다
# (Mosquitto는 SIGHUP에 password_file·acl_file을 다시 읽는다). 드라이버를 더해도 컨테이너를 재시작하지 않는다 (S3-19, D-3).
#   C15: docker kill -s HUP <localbus 컨테이너>
# 렌더링이 실패하면 Mosquitto에 넘기지 않아 기존 계정이 그대로 남는다. SIGTERM·SIGINT는 Mosquitto에 넘기고 끝날 때까지 기다린다.
set -eu
/usr/local/bin/localbus-render
# 공식 이미지 docker-entrypoint.sh가 하던 일 (루트면 /mosquitto 소유자 정리. 읽기 전용 루트에서는 실패해도 된다)
if [ "$(id -u)" = 0 ]; then chown -R mosquitto:mosquitto /mosquitto 2>/dev/null || true; fi
"$@" &
MOSQ=$!
reload() {
  if /usr/local/bin/localbus-render; then
    kill -HUP "$MOSQ" 2>/dev/null || true
    echo "[localbus] SIGHUP: accounts and ACL reloaded"
  else
    echo "[localbus] SIGHUP: render failed, keeping previous accounts and ACL" >&2
  fi
}
trap reload HUP
trap 'kill -TERM "$MOSQ" 2>/dev/null || true' TERM INT
while :; do
  rc=0
  wait "$MOSQ" || rc=$?
  # 트랩으로 깨어났으면(rc > 128) Mosquitto가 살아 있는 동안 계속 기다린다
  if kill -0 "$MOSQ" 2>/dev/null; then continue; fi
  exit "$rc"
done
