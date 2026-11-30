package com.myiot.site.testkit.edgestub;

import java.io.File;
import java.lang.management.ManagementFactory;

/** _sys/cpu_pct·mem_pct·disk_pct 값. 스텁 프로세스가 도는 호스트의 값을 2초 간격으로 읽어 모든 엣지가 같이 쓴다. */
public record HostStats(float cpuPct, float memPct, float diskPct) {
    private static volatile HostStats cached = new HostStats(0, 0, 0);
    private static volatile long cachedAt;

    public static HostStats current() {
        long now = System.currentTimeMillis();
        if (now - cachedAt > 2000) {
            cachedAt = now;
            cached = read();
        }
        return cached;
    }

    private static HostStats read() {
        float cpu = 0, mem = 0, disk = 0;
        try {
            if (ManagementFactory.getOperatingSystemMXBean() instanceof com.sun.management.OperatingSystemMXBean os) {
                cpu = (float) Math.max(0, os.getCpuLoad() * 100);
                long total = os.getTotalMemorySize();
                if (total > 0) mem = (float) (100.0 * (total - os.getFreeMemorySize()) / total);
            }
            File root = new File("/");
            if (root.getTotalSpace() > 0) disk = (float) (100.0 * (root.getTotalSpace() - root.getUsableSpace()) / root.getTotalSpace());
        } catch (RuntimeException ignored) {
            // 읽지 못하면 0
        }
        return new HostStats(cpu, mem, disk);
    }
}
