package com.myiot.edge.common;

import java.util.Map;

/**
 * edge-internal 안에서만 쓰는 서비스 간 HTTP 모델 (스펙 03 §9: C05가 지표를 모으고 섀도 항목을 적용).
 * 경로: GET /internal/stats, POST /internal/settings. 호스트 포트로 게시하지 않는다.
 */
public final class InternalApi {
    public static final String STATS = "/internal/stats";
    public static final String SETTINGS = "/internal/settings";

    private InternalApi() {}

    /** 섀도로 바꿀 수 있는 항목만 담는다 (수집 주기, 로그 수준). null이면 그대로 둔다. */
    public record Settings(Map<String, Integer> scanIntervalMs, String logLevel) {}

    /** C01 → C05. */
    public record CollectorStats(String connector, String version, long errCount, Map<String, DeviceStat> devices) {}

    public record DeviceStat(boolean connected, long lastCollectTs, int scanIntervalMs) {}

    /** C04 → C05. */
    public record CmdStats(String version, boolean localEnabled, long received, long rejected, long verified) {}

    /**
     * C03 → C05 (스펙 03 §7.3). B02 필드(INTERFACES §3, 업링크의 UplinkStats)는 nullable: 이전 업링크(1.0)는 내지 않는다.
     */
    public record JournalStats(String version, String journalState, long bufferBytes, double bufferRemainH,
                               long bufferOldestAgeS, long bufferDroppedTotal, double replayRate, long collectErrCnt,
                               String uplinkMode, Integer samplingDivisor, Long journalUnacked, Long journalUnsent,
                               Long journalCompleteUntilTs, Long journalResent, Long ackRttP95Ms, Long localbusDropped) {
        /** B02 이전 형식. */
        public JournalStats(String version, String journalState, long bufferBytes, double bufferRemainH,
                            long bufferOldestAgeS, long bufferDroppedTotal, double replayRate, long collectErrCnt) {
            this(version, journalState, bufferBytes, bufferRemainH, bufferOldestAgeS, bufferDroppedTotal, replayRate, collectErrCnt,
                    null, null, null, null, null, null, null, null);
        }
    }
}
