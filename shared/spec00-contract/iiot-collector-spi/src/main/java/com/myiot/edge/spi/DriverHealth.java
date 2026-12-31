package com.myiot.edge.spi;

/** 진단: 연결 상태, 오류 수, 드라이버 버전. */
public record DriverHealth(boolean connected, String reason, long errorCount, String driverVersion) {}
