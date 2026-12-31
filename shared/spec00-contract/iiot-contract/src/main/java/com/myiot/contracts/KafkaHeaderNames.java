package com.myiot.contracts;

/** Kafka 헤더 이름 (04-contracts §4). 값은 UTF-8 문자열. */
public final class KafkaHeaderNames {
    public static final String SITE = "site";
    public static final String GROUP_ID = "groupId";
    public static final String EDGE_NODE_ID = "edgeNodeId";
    public static final String DEVICE_ID = "deviceId";
    public static final String MSG_TYPE = "msgType";
    public static final String SEQ = "seq";
    public static final String BD_SEQ = "bdSeq";
    public static final String BROKER_RECV_TS = "brokerRecvTs";
    public static final String BRIDGE_ID = "bridgeId";
    public static final String CONTRACT_VER = "contractVer";
    public static final String COMMAND_ID = "commandId";
    /** B02: 저널 행 번호 범위 목록 ("1001-1050,1063"). DDATA의 MQTT 5 User Property를 그대로 옮긴다. */
    public static final String JID = "jid";
    /** B02: live | backfill. */
    public static final String TIER = "tier";

    // DLQ 전용
    public static final String DLQ_REASON = "dlqReason";
    public static final String DLQ_DETAIL = "dlqDetail";
    public static final String DLQ_TS = "dlqTs";
    public static final String SOURCE_TOPIC = "sourceTopic";
    public static final String SOURCE_PARTITION = "sourcePartition";
    public static final String SOURCE_OFFSET = "sourceOffset";
    public static final String SOURCE_METRIC = "sourceMetric";

    private KafkaHeaderNames() {}
}
