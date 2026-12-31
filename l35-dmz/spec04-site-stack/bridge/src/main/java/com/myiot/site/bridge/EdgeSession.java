package com.myiot.site.bridge;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** 엣지별 Sparkplug 세션 상태 (스펙 04 §5.2 seq, §5.3 관리 API). 갱신은 MQTT 처리 단일 스레드에서만 한다. */
public class EdgeSession {
    static final int LIFECYCLE_MAX = 30;
    static final int TREND_MAX = 120;

    public final String edgeNodeId;
    volatile Long bdSeq;
    volatile int lastSeq = -1;
    volatile boolean birthReceived;
    volatile boolean online;
    volatile long lastMsgTs;
    volatile long birthTs;
    volatile long gapCount;
    volatile long rebirthCount;
    volatile long lastRebirthTs;
    volatile long kafkaAcked;
    volatile long lastKafkaAckTs;
    /** BIRTH 없이 데이터가 처음 온 시각 (재정렬 대기 시작). 0이면 해당 없음. */
    volatile long noBirthSince;
    /** BIRTH 캐시(iiot.device.birth)에서 채운 세션인가 (스탠바이 준비, B03). */
    volatile boolean warmedFromCache;
    volatile long ddataWithoutBirth;
    volatile long healthTs;
    volatile Map<String, Object> health = Map.of();
    /** NBIRTH의 노드 메트릭 alias → 이름. */
    volatile Map<Long, String> nodeAliases = Map.of();
    final Map<String, DeviceInfo> devices = new ConcurrentHashMap<>();
    final Deque<Map<String, Object>> lifecycle = new ArrayDeque<>();
    final Deque<Map<String, Object>> trend = new ArrayDeque<>();
    final RateCounter rate = new RateCounter();

    static final class DeviceInfo {
        volatile boolean birthReceived;
        volatile boolean online;
        volatile long lastSeen;
        volatile long birthTs;
    }

    EdgeSession(String edgeNodeId) {
        this.edgeNodeId = edgeNodeId;
    }

    void addLifecycle(String type, String device, Long bdSeq, long ts) {
        synchronized (lifecycle) {
            lifecycle.addFirst(BridgeEvents.map("type", type, "deviceId", device, "bdSeq", bdSeq, "ts", ts));
            while (lifecycle.size() > LIFECYCLE_MAX) lifecycle.removeLast();
        }
    }

    void setHealth(long ts, Map<String, Object> metrics) {
        healthTs = ts;
        health = metrics;
        synchronized (trend) {
            trend.addLast(BridgeEvents.map("ts", ts, "metrics", BridgeEvents.map(
                    "cpu_pct", metrics.get("cpu_pct"), "mem_pct", metrics.get("mem_pct"),
                    "disk_pct", metrics.get("disk_pct"), "buffer_bytes", metrics.get("buffer_bytes"))));
            while (trend.size() > TREND_MAX) trend.removeFirst();
        }
    }

    public Map<String, Object> summary() {
        Map<String, Object> h = health;
        return BridgeEvents.map(
                "edgeNodeId", edgeNodeId,
                "online", online,
                "birthReceived", birthReceived,
                "bdSeq", bdSeq,
                "lastSeq", lastSeq < 0 ? null : lastSeq,
                "deviceCount", devices.size(),
                "lastSeenTs", lastMsgTs == 0 ? null : lastMsgTs,
                "lastBirthTs", birthTs == 0 ? null : birthTs,
                "seqErrors", gapCount,
                "rebirthCount", rebirthCount,
                "lastRebirthTs", lastRebirthTs == 0 ? null : lastRebirthTs,
                "kafkaAcked", kafkaAcked,
                "ddataWithoutBirth", ddataWithoutBirth,
                "warmedFromCache", warmedFromCache,
                "lastKafkaAckTs", lastKafkaAckTs == 0 ? null : lastKafkaAckTs,
                "journalState", h.get("journal_state"),
                "certDaysLeft", h.get("cert_days_left"),
                "deployRev", h.get("deploy_rev"),
                "msgPerSec", Math.round(rate.perSecond() * 100) / 100.0,
                "msgTotal", rate.total());
    }

    public Map<String, Object> detail() {
        Map<String, Object> m = summary();
        List<Map<String, Object>> devs = new ArrayList<>();
        devices.entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(e -> devs.add(BridgeEvents.map(
                "deviceId", e.getKey(), "online", e.getValue().online, "lastSeenTs", e.getValue().lastSeen,
                "birthTs", e.getValue().birthTs == 0 ? null : e.getValue().birthTs)));
        m.put("devices", devs);
        synchronized (lifecycle) {
            m.put("lifecycle", new ArrayList<>(lifecycle));
        }
        m.put("health", healthTs == 0 ? null : BridgeEvents.map("ts", healthTs, "metrics", health));
        synchronized (trend) {
            m.put("healthTrend", new ArrayList<>(trend));
        }
        return m;
    }
}
