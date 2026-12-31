package com.myiot.edge.uplink;

/**
 * GET /internal/stats (스펙 03 §7.3 + B02, INTERFACES §3). 앞 8개 필드는 edge-common InternalApi.JournalStats와 같은 이름이라
 * 지금의 C05가 그대로 읽는다 (모르는 필드는 무시). 나머지는 B02 신규 필드다.
 */
public record UplinkStats(String version, String journalState, long bufferBytes, double bufferRemainH,
                          long bufferOldestAgeS, long bufferDroppedTotal, double replayRate, long collectErrCnt,
                          String uplinkMode, int samplingDivisor, long journalUnacked, long journalUnsent,
                          long journalCompleteUntilTs, long journalResent, long ackRttP95Ms, long localbusDropped,
                          boolean bufferFullWarn, boolean ackMode) {}
