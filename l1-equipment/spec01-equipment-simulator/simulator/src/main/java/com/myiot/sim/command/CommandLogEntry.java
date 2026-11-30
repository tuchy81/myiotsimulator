package com.myiot.sim.command;

import java.time.Instant;

/** 명령 영역 처리 이력 1건 (스펙 01 §8 GET /api/commands, §9 명령 로그). */
public class CommandLogEntry {
    public long id;
    public String plc;
    public Instant receivedAt;
    public int seq;
    public int code;
    public float value;
    /** ACCEPT, NAK, TIMEOUT(cmdTimeout 장애로 무응답), DUPLICATE(같은 SEQ 재전송) */
    public String verdict;
    /** 인터록 판정 설명 */
    public String detail;
    public int reason;
    public String targetTag;
    public Instant ackAt;
    public Instant nakAt;
    public Instant doneAt;
    public Float result;
    /** 이번 요청으로 값을 실제 적용했는가 (재전송이면 false) */
    public boolean executed;
    public Instant reqClearedAt;
}
