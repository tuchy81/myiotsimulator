#!/bin/sh
# 스펙 03 서비스 공통 진입점. root로 시작하면 쓰기 디렉터리의 소유권만 맞추고 app(uid 1001)으로 내려가 JVM을 띄운다.
# /run/iiot/status는 C05가 상태 파일을 쓰는 곳이다 (B14 (8)). 루트 파일시스템이 읽기 전용이면(R9) 이미지 안 디렉터리의 chown은 실패해도 넘어간다.
# 호스트의 /var/lib/iiot/buffer(C15가 root로 만든다)나 새 볼륨이 root 소유여도 저널·이력을 쓸 수 있게 하려는 것이다.
set -eu
if [ "$(id -u)" = "0" ]; then
  for d in /var/lib/iiot/buffer /var/lib/iiot/cmd /run/iiot/status; do
    if [ -d "$d" ]; then chown -R app:app "$d" 2>/dev/null || echo "[entrypoint] cannot chown $d" >&2; fi
  done
  exec setpriv --reuid=1001 --regid=1001 --init-groups -- java $JAVA_OPTS -jar /app/app.jar "$@"
fi
exec java $JAVA_OPTS -jar /app/app.jar "$@"
