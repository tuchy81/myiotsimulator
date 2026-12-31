package com.myiot.contracts.payload;

import java.util.List;

/**
 * /run/iiot/status/edge-status.json (B14 (8), IF-7 추가). C05가 5초마다 쓰고(임시 파일 → rename) C15가 읽는다.
 * ts가 15초보다 오래되면 읽는 쪽은 "상태 정보 지연"으로 표시한다.
 */
public record EdgeStatus(long ts, String edgeNodeId, Uplink uplink, List<Collector> collectors, Cmd cmd, HealthInfo health) {
    public static final String PATH = "/run/iiot/status/edge-status.json";
    public static final long WRITE_PERIOD_MS = 5000;
    public static final long STALE_MS = 15000;

    public record Uplink(boolean brokerConnected, boolean hostStateOnline, String journalState, long backlogRows,
                         long oldestAgeS, long bufferBytes, double bufferRemainH, long droppedTotal,
                         double sentPerSec, Long lastSentTs, String uplinkMode, Long journalUnacked,
                         Long journalCompleteUntilTs) {}

    public record Collector(String service, String driver, String driverVer, List<Device> devices) {}

    public record Device(String deviceId, boolean connected, String reason, Long lastCollectTs, int tags,
                         int tagsGood, double ratePerSec, long errCnt) {}

    public record Cmd(boolean localEnabled, long received, long verified, long rejected, Last last) {}

    public record Last(String commandId, String stage, String reasonCode, long ts) {}

    public record HealthInfo(Long lastSysTs, Long shadowVersion) {}
}
