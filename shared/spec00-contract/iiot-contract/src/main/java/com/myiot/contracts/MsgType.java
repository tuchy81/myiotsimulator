package com.myiot.contracts;

/** Kafka 헤더 msgType 값. Sparkplug 메시지 유형 + iiot/v1 메시지. */
public enum MsgType {
    NBIRTH, NDEATH, NDATA, NCMD, DBIRTH, DDEATH, DDATA, DCMD, STATE, CMD_ACK, CMD_REQ, SHADOW_REPORTED, SHADOW_DESIRED, DATA_ACK;

    public boolean isSparkplug() {
        return ordinal() <= STATE.ordinal();
    }
}
