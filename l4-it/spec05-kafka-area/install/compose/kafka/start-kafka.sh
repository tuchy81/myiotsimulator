#!/bin/bash
# Kafka (KRaft, 컨트롤러+브로커 겸용) 시작 스크립트. 단일 노드와 3노드 변형이 같이 쓴다.
# 스펙 05 §3.3 클러스터 기준을 server.properties 로 만든다:
#   - 모든 리스너 TLS + mTLS 필수, 주체 = 인증서 CN
#   - StandardAuthorizer, 기본 거부, super user 는 iiot-kafka-admin 과 브로커(CN=kafka)뿐
#   - 토픽 자동 생성 끔
set -euo pipefail

: "${NODE_ID:=1}"
: "${NODE_NAME:=kafka}"
: "${VOTERS:=1@kafka:9094}"
: "${ADVERTISED_CLIENT:=kafka-d01.hhi.local:9093}"
: "${RF:=1}"
: "${MIN_ISR:=1}"
: "${CLUSTER_ID:=5L6g3nShT-eMCtK--X86sw}"
: "${DEV_PLAINTEXT:=false}"
: "${PKI_DIR:=/pki}"
: "${DATA_DIR:=/var/lib/kafka/data}"

# 개발 PKI 는 키와 인증서가 따로 있다. Kafka 의 PEM 키스토어는 한 파일에 키(PKCS#8)와 인증서 체인이 있어야 한다.
umask 077
cat "${PKI_DIR}/kafka/server.key" "${PKI_DIR}/kafka/server.crt" > /tmp/kafka-server.pem

LISTENERS="CLIENT://:9093,INTERNAL://:9092,CONTROLLER://:9094"
ADVERTISED="CLIENT://${ADVERTISED_CLIENT},INTERNAL://${NODE_NAME}:9092"
PROTOCOL_MAP="CLIENT:SSL,INTERNAL:SSL,CONTROLLER:SSL"
if [ "${DEV_PLAINTEXT}" = "true" ]; then
  # 개발 전용. 주체는 User:ANONYMOUS 이고 super user 가 아니다. catalog/acls.dev-plaintext.yaml 의 읽기 권한만 가진다.
  echo "[start-kafka] 경고: 개발용 PLAINTEXT 리스너(19092)를 엽니다. 운영에서는 쓰지 마세요." >&2
  LISTENERS="${LISTENERS},DEV://:19092"
  ADVERTISED="${ADVERTISED},DEV://localhost:19092"
  PROTOCOL_MAP="${PROTOCOL_MAP},DEV:PLAINTEXT"
fi

cat > /tmp/server.properties <<PROPS
process.roles=broker,controller
node.id=${NODE_ID}
controller.quorum.voters=${VOTERS}
listeners=${LISTENERS}
advertised.listeners=${ADVERTISED}
listener.security.protocol.map=${PROTOCOL_MAP}
inter.broker.listener.name=INTERNAL
controller.listener.names=CONTROLLER
log.dirs=${DATA_DIR}

# TLS: 서버 인증서와 신뢰 CA (PEM). 클라이언트 인증서 필수 (mTLS)
ssl.keystore.type=PEM
ssl.keystore.location=/tmp/kafka-server.pem
ssl.truststore.type=PEM
ssl.truststore.location=${PKI_DIR}/ca.crt
ssl.client.auth=required
ssl.enabled.protocols=TLSv1.3,TLSv1.2
# 주체 이름 = 인증서 CN (예: CN=bridge-HHI-D01-P03,OU=HHI-D01-P03 → User:bridge-HHI-D01-P03)
ssl.principal.mapping.rules=RULE:^.*CN=([^,]+).*\$/\$1/,DEFAULT

# 인가: 기본 거부. ACL 에 없는 접근은 거부한다
authorizer.class.name=org.apache.kafka.metadata.authorizer.StandardAuthorizer
allow.everyone.if.no.acl.found=false
super.users=User:iiot-kafka-admin;User:kafka

# 토픽은 카탈로그로만 만든다
auto.create.topics.enable=false
delete.topic.enable=true
num.partitions=1
default.replication.factor=${RF}
min.insync.replicas=${MIN_ISR}
offsets.topic.replication.factor=${RF}
transaction.state.log.replication.factor=${RF}
transaction.state.log.min.isr=${MIN_ISR}
group.initial.rebalance.delay.ms=0

# 개발 PC 를 위한 작은 값
log.segment.bytes=67108864
log.retention.check.interval.ms=60000
log.cleaner.dedupe.buffer.size=8388608
num.network.threads=2
num.io.threads=4
PROPS

/opt/kafka/bin/kafka-storage.sh format --ignore-formatted -t "${CLUSTER_ID}" -c /tmp/server.properties
exec /opt/kafka/bin/kafka-server-start.sh /tmp/server.properties
