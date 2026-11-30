package com.myiot.contracts.payload;

/** iiot.device.lifecycle 값 (스펙 00 §6.3). type: NBIRTH, NDEATH, DBIRTH, DDEATH. */
public record Lifecycle(String type, String site, String edgeNodeId, String deviceId, Long bdSeq, long ts) {}
