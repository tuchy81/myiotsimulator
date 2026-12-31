#!/bin/sh
# 엣지 호스트 흉내 컨테이너의 시작 스크립트 (Compose 개발 환경 전용, privileged DinD).
# 안쪽 dockerd 를 띄우고, 신뢰 앵커를 놓고, (선택) 자동 등록한 뒤 iiot-agent 데몬을 돌린다.
#
# 환경변수
#   IIOT_REGISTRY              레지스트리 host:port (예: harbor.p03.local:5000)
#   IIOT_REGISTRY_PLAIN_HTTP   true 면 평문 HTTP (기본 true, 개발용 registry:2)
#   IIOT_RA                    등록 프록시 URL (예: https://est.p03.local:8443)
#   IIOT_EDGE_ID               엣지 ID (예: WELD-EDGE-012)
#   IIOT_ENROLL_TOKEN          1회용 등록 토큰 (또는 IIOT_ENROLL_TOKEN_FILE)
#   IIOT_AUTO_ENROLL           true 면 시작할 때 enroll 을 실행 (기본 false: 사람이 docker exec 로 실행)
#   IIOT_SYNC_INTERVAL, IIOT_HEALTH_INTERVAL, IIOT_CERT_CHECK_INTERVAL, IIOT_HEALTH_GATE   agent.yaml 값 (enroll 때 기록. 게이트는 240 또는 240s)
#   IIOT_CMD_SWITCH            로컬 명령 스위치 처음 값 (기본 disabled)
#   IIOT_TRUST_SRC             신뢰 앵커 원본 디렉터리 (기본 /trust-src ← shared/dev-pki/out/trust 마운트)
#   IIOT_INSECURE_REGISTRIES   추가 insecure-registry (공백 구분)
set -eu

TRUST_SRC=${IIOT_TRUST_SRC:-/trust-src}
PLAIN=${IIOT_REGISTRY_PLAIN_HTTP:-true}
export IIOT_REGISTRY_PLAIN_HTTP=$PLAIN

mkdir -p /etc/iiot/trust /etc/iiot/certs /etc/iiot/local /opt/iiot /var/lib/iiot/agent /var/lib/iiot/buffer /run/iiot /var/log
# 로컬 명령 스위치 기본값은 꺼짐 (B14 (1), B15). 켜려면 IIOT_CMD_SWITCH=enabled 또는 `iiot-agent local cmd-switch on`
[ -f /etc/iiot/local/cmd-switch ] || echo "${IIOT_CMD_SWITCH:-disabled}" > /etc/iiot/local/cmd-switch
if [ -d "$TRUST_SRC" ]; then
  # 골든 이미지의 신뢰 앵커 자리. cmd-sign-*.pub 는 번들이 관리하지만 첫 기동 편의를 위해 같이 놓는다
  cp -f "$TRUST_SRC"/* /etc/iiot/trust/ 2>/dev/null || true
fi
[ -s /etc/iiot/trust/cosign.pub ] || echo "[edge-host] 경고: /etc/iiot/trust/cosign.pub 가 없다 ($TRUST_SRC 마운트 확인)" >&2
[ -s /etc/iiot/trust/ca-roots.pem ] || echo "[edge-host] 경고: /etc/iiot/trust/ca-roots.pem 이 없다" >&2

DOCKERD_ARGS=""
if [ "$PLAIN" = "true" ] && [ -n "${IIOT_REGISTRY:-}" ]; then
  DOCKERD_ARGS="$DOCKERD_ARGS --insecure-registry $IIOT_REGISTRY"
fi
for r in ${IIOT_INSECURE_REGISTRIES:-}; do DOCKERD_ARGS="$DOCKERD_ARGS --insecure-registry $r"; done

rm -f /var/run/docker.pid /var/run/docker/containerd/containerd.pid
echo "[edge-host] dockerd 시작 ($DOCKERD_ARGS)"
# shellcheck disable=SC2086
dockerd-entrypoint.sh dockerd --log-opt max-size=10m --log-opt max-file=2 $DOCKERD_ARGS >/var/log/dockerd.log 2>&1 &
i=0
until docker info >/dev/null 2>&1; do
  i=$((i + 1))
  if [ "$i" -gt 60 ]; then echo "[edge-host] dockerd 가 뜨지 않는다" >&2; tail -n 50 /var/log/dockerd.log >&2; exit 1; fi
  sleep 1
done
echo "[edge-host] dockerd 준비됨: $(docker version --format '{{.Server.Version}}')"

enroll_args() {
  a="--edge ${IIOT_EDGE_ID} --registry ${IIOT_REGISTRY} --ra ${IIOT_RA}"
  [ -n "${IIOT_SYNC_INTERVAL:-}" ] && a="$a --sync-interval $IIOT_SYNC_INTERVAL"
  [ -n "${IIOT_HEALTH_INTERVAL:-}" ] && a="$a --health-interval $IIOT_HEALTH_INTERVAL"
  [ -n "${IIOT_CERT_CHECK_INTERVAL:-}" ] && a="$a --cert-check-interval $IIOT_CERT_CHECK_INTERVAL"
  [ -n "${IIOT_HEALTH_GATE:-}" ] && a="$a --health-gate $IIOT_HEALTH_GATE"
  echo "$a"
}

if [ "${IIOT_AUTO_ENROLL:-false}" = "true" ] && [ ! -f /etc/iiot/agent.yaml ]; then
  TOKEN=${IIOT_ENROLL_TOKEN:-}
  [ -z "$TOKEN" ] && [ -n "${IIOT_ENROLL_TOKEN_FILE:-}" ] && TOKEN=$(cat "$IIOT_ENROLL_TOKEN_FILE")
  if [ -z "${IIOT_EDGE_ID:-}" ] || [ -z "${IIOT_REGISTRY:-}" ] || [ -z "${IIOT_RA:-}" ] || [ -z "$TOKEN" ]; then
    echo "[edge-host] 자동 등록에 필요한 값이 없다 (IIOT_EDGE_ID, IIOT_REGISTRY, IIOT_RA, IIOT_ENROLL_TOKEN)" >&2
  else
    echo "[edge-host] 자동 등록: $(enroll_args)"
    rc=0
    # 토큰은 인자가 아니라 표준 입력으로 준다
    # shellcheck disable=SC2046
    printf '%s\n' "$TOKEN" | iiot-agent enroll $(enroll_args) 2>&1 | tee -a "$IIOT_AGENT_LOG" || rc=$?
    echo "[edge-host] enroll 종료 (0 이 아니면 위 메시지를 본다. 등록 뒤에는 데몬이 계속 동기화한다)"
  fi
  unset TOKEN IIOT_ENROLL_TOKEN
fi

# 에이전트 로그를 컨테이너 로그로도 내보낸다 (diag 는 파일을 읽는다)
touch "$IIOT_AGENT_LOG"
tail -n 0 -F "$IIOT_AGENT_LOG" &

# systemd 의 Restart=always 를 흉내 낸다
trap 'kill $(pidof iiot-agent) 2>/dev/null; exit 0' TERM INT
while true; do
  iiot-agent run >>"$IIOT_AGENT_LOG" 2>&1 &
  wait $! || true
  echo "[edge-host] iiot-agent 가 끝났다. 2초 뒤 다시 띄운다" | tee -a "$IIOT_AGENT_LOG"
  sleep 2
done
