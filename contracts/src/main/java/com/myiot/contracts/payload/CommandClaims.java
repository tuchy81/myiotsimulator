package com.myiot.contracts.payload;

/** 명령 JWS 클레임 (04-contracts §5). iat·exp는 epoch 초. */
public record CommandClaims(
        String commandId,
        String site,
        String edgeNodeId,
        String deviceId,
        String tag,
        String action,
        Object value,
        String assetId,
        String metricId,
        long iat,
        long exp,
        String requestedBy) {}
