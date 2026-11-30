# 골든 이미지 레시피 (스펙 02 §8)

1차 개발에서는 **실행하지 않았다** (CONVENTIONS §6). 스크립트와 설정만 둔다.

| 파일 | 내용 |
|---|---|
| `build-golden-image.sh` | 표준 Linux LTS(Ubuntu 24.04 가정) 위에 패키지·설정·신뢰 앵커·`iiot-agent`를 올리는 스크립트. Packer shell provisioner나 빌드 VM에서 root로 실행 |
| `daemon.json` | Docker 데몬: `live-restore`, `no-new-privileges`, `userland-proxy: false`, 로그 50MB × 5 |
| `nftables.conf` | INPUT 기본 거부, 컨테이너 egress는 `DOCKER-USER` 체인에서 제한 (브로커 8883, 설비 4840·502) |

## 항목별 대응

| 스펙 항목 | 레시피 |
|---|---|
| OS, 디스크 암호화 | 설치 단계(autoinstall)에서 LUKS2. 키는 TPM에 봉인 (`systemd-cryptenroll --tpm2-device=auto`) |
| 파티션 | 아래 표. `/var/lib/iiot/buffer`는 전용 파티션 |
| 패키지 | Docker Engine + Compose v2 (버전 고정, `apt-mark hold`), `iiot-agent`(deb), chrony, Fluent Bit, tpm2-tools |
| Docker 데몬 | `daemon.json` |
| 방화벽 | `nftables.conf` |
| 신뢰 앵커 | `/etc/iiot/trust/cosign.pub`, `ca-roots.pem` |
| 서비스 | `iiot-agent.service` 활성화. 등록 전에는 대기만 한다 |

## 파티션 (256GB 예, 아키텍처 §6.4)

| 마운트 | 크기 | 비고 |
|---|---|---|
| `/boot/efi`, `/boot` | 1GB + 2GB | 암호화하지 않음 |
| `/` | 30GB | LUKS |
| `/var/lib/docker` | 40GB | LUKS |
| `/var/lib/iiot/buffer` | 100GB | LUKS, 업링크 저널 전용 |
| `/opt/iiot` | 10GB | LUKS |
| `/etc/iiot` | 1GB | LUKS |
| 여유 | 약 75GB | |

autoinstall `storage` 절은 사내 표준 템플릿에 위 표를 넣어 만든다 (이 저장소에는 두지 않았다).

## 만드는 순서

```bash
# 1. 운영 빌드 deb
flock /tmp/iiot-docker.lock ../build-deb.sh 1.0.0
# 2. 빌드 VM(표준 LTS 설치, 위 파티션)에서
AGENT_DEB=./iiot-agent_1.0.0_amd64.deb TRUST_DIR=./trust \
DOCKER_VERSION='5:27.3.1-1~ubuntu.24.04~noble' COMPOSE_VERSION='2.29.7-1~ubuntu.24.04~noble' \
SITE_DMZ_CIDR=10.35.0.0/24 OT_CIDR=10.20.0.0/16 MGMT_CIDR=10.99.0.0/24 NTP_SERVERS='ntp.p03.local' \
  ./build-golden-image.sh
# 3. 디스크를 이미지로 뜬다. 현장에서는 `iiot-agent enroll` 1회만 실행한다.
```
