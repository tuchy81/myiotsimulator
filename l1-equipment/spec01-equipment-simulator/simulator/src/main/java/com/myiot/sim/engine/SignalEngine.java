package com.myiot.sim.engine;

import com.myiot.sim.config.SimConfig;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 신호 엔진 (스펙 01 §2). {@link #step(long)} 한 번이 100ms 틱이다.
 * 값 계산은 틱 번호만 쓰므로 같은 설정·같은 seed면 값 열이 같다 (S1-04). 벽시계는 SourceTimestamp에만 쓴다.
 */
public final class SignalEngine {
    private final long seed;
    private final Map<String, VirtualPlc> plcs = new LinkedHashMap<>();
    private long tick;

    // 틱 간격 오차(ms) 최근 60초분
    private final double[] jitter = new double[600];
    private int jitterN;
    private int jitterPos;

    public SignalEngine(SimConfig config, Path csvDir) {
        this.seed = config.seedOrDefault();
        for (SimConfig.ResolvedPlc def : config.resolve()) plcs.put(def.deviceId(), new VirtualPlc(def, seed, csvDir));
    }

    public long seed() { return seed; }

    public List<VirtualPlc> plcs() { return new ArrayList<>(plcs.values()); }

    public VirtualPlc plc(String deviceId) { return plcs.get(deviceId); }

    public int totalTags() { return plcs.values().stream().mapToInt(VirtualPlc::tagCount).sum(); }

    public synchronized long tick() { return tick; }

    public synchronized void step(long nowMs) {
        for (VirtualPlc p : plcs.values()) p.tick(nowMs);
        tick++;
    }

    public synchronized void recordJitter(double ms) {
        jitter[jitterPos] = ms;
        jitterPos = (jitterPos + 1) % jitter.length;
        if (jitterN < jitter.length) jitterN++;
    }

    /** 최근 60초 틱 간격 오차의 p95(ms). S1-03 기준은 100ms 이내다. */
    public synchronized double jitterP95() {
        if (jitterN == 0) return 0;
        double[] c = Arrays.copyOf(jitter, jitterN);
        Arrays.sort(c);
        return c[Math.min(jitterN - 1, (int) Math.ceil(jitterN * 0.95) - 1)];
    }

    public synchronized double jitterMax() {
        double m = 0;
        for (int i = 0; i < jitterN; i++) m = Math.max(m, jitter[i]);
        return m;
    }
}
