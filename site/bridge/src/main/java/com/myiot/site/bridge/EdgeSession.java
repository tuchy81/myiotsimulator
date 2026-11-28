package com.myiot.site.bridge;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** 엣지별 Sparkplug 세션 상태 (02 문서 §2.4). 갱신은 MQTT 처리 단일 스레드에서만 한다. */
public class EdgeSession {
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
    final Map<String, EdgeSessions.DeviceInfo> devices = new ConcurrentHashMap<>();
    final RateCounter rate = new RateCounter();

    EdgeSession(String edgeNodeId) {
        this.edgeNodeId = edgeNodeId;
    }

    public Map<String, Object> summary() {
        return BridgeEvents.map(
                "edgeNodeId", edgeNodeId,
                "online", online,
                "birthReceived", birthReceived,
                "bdSeq", bdSeq,
                "lastSeq", lastSeq < 0 ? null : lastSeq,
                "deviceCount", devices.size(),
                "lastMsgTs", lastMsgTs == 0 ? null : lastMsgTs,
                "birthTs", birthTs == 0 ? null : birthTs,
                "gapCount", gapCount,
                "rebirthCount", rebirthCount,
                "lastRebirthTs", lastRebirthTs == 0 ? null : lastRebirthTs,
                "msgPerSec", Math.round(rate.perSecond() * 100) / 100.0,
                "msgTotal", rate.total());
    }
}
