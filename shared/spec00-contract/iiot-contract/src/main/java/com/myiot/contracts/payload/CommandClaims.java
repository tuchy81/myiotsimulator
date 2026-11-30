package com.myiot.contracts.payload;

/** 명령 봉투 = JWS 페이로드 (스펙 00 §5.5). issuedAt·expiresAt은 epoch ms. */
public record CommandClaims(
        String schemaVersion,
        String commandId,
        Target target,
        Object value,
        String valueType,
        String unit,
        Precondition precondition,
        String riskLevel,
        Requester requester,
        long issuedAt,
        long expiresAt,
        String nonce) {

    public record Target(String site, String edgeNodeId, String deviceId, Integer commandCode, String tag) {}

    /** tag의 현재값이 equals ± tolerance 안이어야 한다. */
    public record Precondition(String tag, Double equals, Double tolerance) {}

    public record Requester(String type, String id) {}
}
