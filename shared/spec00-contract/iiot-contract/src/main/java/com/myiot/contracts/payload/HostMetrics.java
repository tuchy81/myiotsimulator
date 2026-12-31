package com.myiot.contracts.payload;

import java.util.List;

/** /run/iiot/host-metrics.json (스펙 00 §9). C15가 30초마다 쓰고 C05가 읽는다. */
public record HostMetrics(long ts, double cpuPct, double memPct, Disk disk, long clockOffsetMs, String dockerVer,
                          String deployRev, String configRev, int certDaysLeft, int unhealthy, int restarts,
                          List<Container> containers, String lastLocalOp, String deployerVer, String imageVer) {
    // v1.1: lastLocalOp(B14, 감사 기록 요약 → _sys/last_local_op), deployerVer(B08 → _sys/deployer_ver), imageVer(B14 (1) → _sys/image_ver). 1.0 파일에는 없다(null).

    public record Disk(double rootPct, double bufferPct) {}

    public record Container(String name, String state, String health, int restarts) {}
}
