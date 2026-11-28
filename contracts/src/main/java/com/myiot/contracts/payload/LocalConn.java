package com.myiot.contracts.payload;

/** local/v1/conn/{D}. */
public record LocalConn(boolean online, long ts, String error) {}
