package com.myiot.edge.cmdlink;

/** 진단: 연결 상태, 오류 수, 링크 버전. */
public record LinkHealth(boolean connected, String reason, long errorCount, String linkVersion) {}
