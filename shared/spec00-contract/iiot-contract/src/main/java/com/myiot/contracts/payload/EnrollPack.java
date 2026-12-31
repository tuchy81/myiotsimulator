package com.myiot.contracts.payload;

import java.util.Map;

/**
 * 등록 꾸러미 (B14 (2), IF-5 추가, 계약 1.1 도입, 2.0 유지). 사이트 콘솔이 토큰과 함께 발급하는 JSON 한 덩어리.
 * 표준 입력 또는 파일로만 받는다. 유효기간은 토큰과 같다.
 */
public record EnrollPack(int v, String edgeNodeId, String groupId, String registry, String ra, String raCaSha256,
                         Map<String, String> hosts, String token, long expiresAt) {
    public static final int VERSION = 1;
}
