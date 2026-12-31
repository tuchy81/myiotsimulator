package com.myiot.contracts.payload;

import java.util.List;

/**
 * iiot/v1/{G}/{E}/data/ack 페이로드 (B02, 계약 1.1 도입, 2.0 유지). 브리지가 Kafka 적재(acks=all) 완료한 jid 범위를 알린다.
 * ranges는 닫힌 구간 [from, to] 목록이다.
 */
public record DataAck(int v, String edgeNodeId, List<long[]> ranges, long bridgeTs, Backfill backfill) {
    public static final int VERSION = 1;

    public record Backfill(boolean allowed, int maxKBps) {}
}
