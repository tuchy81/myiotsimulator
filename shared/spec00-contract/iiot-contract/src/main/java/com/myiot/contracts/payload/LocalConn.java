package com.myiot.contracts.payload;

/** local/v1/conn/{D} (스펙 00 §4). */
public record LocalConn(String deviceId, boolean connected, long ts, String reason) {}
