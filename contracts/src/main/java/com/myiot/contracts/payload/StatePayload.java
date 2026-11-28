package com.myiot.contracts.payload;

/** spBv1.0/STATE/{hostId} 페이로드 (Sparkplug 3.0). */
public record StatePayload(boolean online, long timestamp) {}
