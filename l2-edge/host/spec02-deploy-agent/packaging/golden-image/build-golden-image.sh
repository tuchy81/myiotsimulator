#!/usr/bin/env bash
# 엣지 PC 골든 이미지 레시피 (스펙 02 §8). 재현 가능하게 스크립트로 둔다 (MUST).
#
# 1차 개발에서는 실행하지 않는다 (CONVENTIONS §6: 골든 이미지 실제 빌드는 범위 밖). 검토용 레시피다.
# 쓰는 곳: 사내 표준 Linux LTS (Ubuntu 24.04 가정) 를 설치한 빌드 VM 또는 Packer 의 shell provisioner 안에서 root 로 실행.
# 디스크 암호화(LUKS + TPM 봉인)와 파티션은 설치 단계(autoinstall)에서 만든다 → README.md 의 파티션 표와 autoinstall 예시.
#
# 입력 (환경변수)
#   AGENT_DEB        iiot-agent_<ver>_amd64.deb 경로 (packaging/build-deb.sh 결과, 운영 빌드)
#   TRUST_DIR        cosign.pub, ca-roots.pem 이 든 디렉터리 (운영 PKI 루트와 번들 서명 공개키)
#   DOCKER_VERSION   고정할 Docker Engine 버전 (예: 5:27.3.1-1~ubuntu.24.04~noble)
#   COMPOSE_VERSION  고정할 Compose 플러그인 버전 (예: 2.29.7-1~ubuntu.24.04~noble)
#   SITE_DMZ_CIDR, OT_CIDR, MGMT_CIDR   방화벽 대역
#   NTP_SERVERS      사이트 NTP (공백 구분)
set -euo pipefail

: "${AGENT_DEB:?}" "${TRUST_DIR:?}" "${DOCKER_VERSION:?}" "${COMPOSE_VERSION:?}"
: "${SITE_DMZ_CIDR:?}" "${OT_CIDR:?}" "${MGMT_CIDR:?}" "${NTP_SERVERS:?}"
HERE=$(cd "$(dirname "$0")" && pwd)
[ "$(id -u)" = 0 ] || { echo "root 로 실행한다" >&2; exit 1; }
for f in cosign.pub ca-roots.pem; do [ -s "$TRUST_DIR/$f" ] || { echo "신뢰 앵커 $f 가 없다" >&2; exit 1; }; done

export DEBIAN_FRONTEND=noninteractive

echo "[1/8] 기본 패키지"
apt-get update
apt-get install -y --no-install-recommends ca-certificates curl gnupg chrony nftables tpm2-tools tpm2-abrmd libtpm2-pkcs11-1 cryptsetup

echo "[2/8] Docker Engine + Compose v2 (버전 고정)"
install -m 0755 -d /etc/apt/keyrings
curl -fsSL https://download.docker.com/linux/ubuntu/gpg -o /etc/apt/keyrings/docker.asc   # 사내 미러 주소로 바꾼다
echo "deb [arch=amd64 signed-by=/etc/apt/keyrings/docker.asc] https://download.docker.com/linux/ubuntu $(. /etc/os-release && echo "$VERSION_CODENAME") stable" \
  > /etc/apt/sources.list.d/docker.list
apt-get update
apt-get install -y --no-install-recommends \
  "docker-ce=$DOCKER_VERSION" "docker-ce-cli=$DOCKER_VERSION" containerd.io "docker-compose-plugin=$COMPOSE_VERSION"
apt-mark hold docker-ce docker-ce-cli containerd.io docker-compose-plugin
install -m 0644 "$HERE/daemon.json" /etc/docker/daemon.json
# Docker 소켓: root 와 docker 그룹(관리자 계정만)만 접근 (스펙 02 §2). 일반 사용자를 docker 그룹에 넣지 않는다
systemctl enable docker

echo "[3/8] 시각 동기 (chrony)"
{
  for s in $NTP_SERVERS; do echo "server $s iburst"; done
  echo "driftfile /var/lib/chrony/chrony.drift"
  echo "makestep 1.0 3"
  echo "rtcsync"
} > /etc/chrony/chrony.conf
systemctl enable chrony

echo "[4/8] Fluent Bit (로그 전송, F10)"
curl -fsSL https://packages.fluentbit.io/fluentbit.key -o /etc/apt/keyrings/fluentbit.asc          # 사내 미러 주소로 바꾼다
echo "deb [signed-by=/etc/apt/keyrings/fluentbit.asc] https://packages.fluentbit.io/ubuntu/$(. /etc/os-release && echo "$VERSION_CODENAME") $(. /etc/os-release && echo "$VERSION_CODENAME") main" \
  > /etc/apt/sources.list.d/fluent-bit.list
apt-get update && apt-get install -y --no-install-recommends fluent-bit
systemctl enable fluent-bit    # 출력 설정은 사이트 로그 수집기 주소에 맞춰 /etc/fluent-bit/ 에 둔다

echo "[5/8] 방화벽 (nftables: INPUT 기본 거부, DOCKER-USER egress 제한)"
sed -e "s#@SITE_DMZ_CIDR@#$SITE_DMZ_CIDR#g" -e "s#@OT_CIDR@#$OT_CIDR#g" -e "s#@MGMT_CIDR@#$MGMT_CIDR#g" \
  "$HERE/nftables.conf" > /etc/nftables.conf
nft -c -f /etc/nftables.conf
systemctl enable nftables

echo "[6/8] 디렉터리와 신뢰 앵커"
install -d -m 0755 /etc/iiot /etc/iiot/trust /etc/iiot/certs /etc/iiot/local /opt/iiot /var/lib/iiot /var/lib/iiot/buffer
install -m 0644 "$TRUST_DIR/cosign.pub" /etc/iiot/trust/cosign.pub
install -m 0644 "$TRUST_DIR/ca-roots.pem" /etc/iiot/trust/ca-roots.pem
# 로컬 명령 스위치는 꺼진 채 출고한다 (감사 A-01). 이미 있으면 건드리지 않는다. 현장 콘솔에서만 켠다: iiot-agent local cmd-switch on
[ -e /etc/iiot/local/cmd-switch ] || echo disabled > /etc/iiot/local/cmd-switch
# /var/lib/iiot/buffer 는 전용 파티션이어야 한다 (아키텍처 §6.4). 설치 단계에서 만들었는지 확인
mountpoint -q /var/lib/iiot/buffer || echo "경고: /var/lib/iiot/buffer 가 전용 파티션이 아니다" >&2

echo "[7/8] TPM 확인"
[ -c /dev/tpmrm0 ] || echo "경고: /dev/tpmrm0 가 없다. 운영 모드 등록(enroll)이 중단된다" >&2

echo "[8/8] iiot-agent"
apt-get install -y "$AGENT_DEB"
systemctl enable iiot-agent.service     # 등록 전에는 대기만 한다
iiot-agent version

# 이미지에 남기지 않을 것
apt-get clean
rm -rf /var/lib/apt/lists/* /root/.bash_history
truncate -s 0 /etc/machine-id
echo "완료. 이 디스크를 이미지로 뜬다. 현장에서는 'iiot-agent enroll' 1회만 실행한다."
