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

    /** C03 → C05 (스펙 03 §7.3). */
    public record JournalStats(String version, String journalState, long bufferBytes, double bufferRemainH,
                               long bufferOldestAgeS, long bufferDroppedTotal, double replayRate, long collectErrCnt) {}
}
