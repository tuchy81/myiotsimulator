package com.myiot.site.bridge;

import com.hivemq.client.mqtt.datatypes.MqttQos;
import com.myiot.contracts.MsgType;
import com.myiot.contracts.Topics;
import com.myiot.contracts.sparkplug.SparkplugCodec;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Component;

/** 엣지별 seq 검증과 Rebirth 요청 (02 문서 §2.4). onMessage는 MQTT 처리 스레드에서만 호출된다. */
@Component
public class EdgeSessions {
    private final Map<String, EdgeSession> sessions = new ConcurrentHashMap<>();
    private final BridgeProperties props;
    private final BridgeEvents events;
    private final MqttLink mqtt;
    private final LeaderElector leader;
    private final MeterRegistry meters;
    final RateCounter rebirths = new RateCounter();

    public EdgeSessions(BridgeProperties props, BridgeEvents events, MqttLink mqtt, LeaderElector leader, MeterRegistry meters) {
        this.props = props;
        this.events = events;
        this.mqtt = mqtt;
        this.leader = leader;
        this.meters = meters;
    }

    public void onMessage(MsgType type, String edge, String device, Long seq, Long bdSeq) {
        EdgeSession s = sessions.computeIfAbsent(edge, EdgeSession::new);
        long now = System.currentTimeMillis();
        s.lastMsgTs = now;
        s.rate.inc();
        switch (type) {
            case NBIRTH -> {
                s.bdSeq = bdSeq;
                s.lastSeq = seq == null ? 0 : (int) (long) seq;
                s.birthReceived = true;
                s.online = true;
                s.birthTs = now;
                s.devices.clear();
                events.emit("NBIRTH", edge, "NBIRTH bdSeq=" + bdSeq + " seq=" + s.lastSeq);
            }
            case NDEATH -> {
                if (s.bdSeq != null && bdSeq != null && !s.bdSeq.equals(bdSeq)) {
                    events.emit("NDEATH_STALE", edge, "NDEATH bdSeq=" + bdSeq + " ≠ session bdSeq=" + s.bdSeq + " (ignored, late Will)");
                } else {
                    s.online = false;
                    s.birthReceived = false;
                    s.devices.values().forEach(d -> d.online = false);
                    events.emit("NDEATH", edge, "NDEATH bdSeq=" + bdSeq);
                }
            }
            default -> {
                if (!s.birthReceived) {
                    requestRebirth(s, type + " before NBIRTH");
                } else if (seq != null) {
                    int expected = (s.lastSeq + 1) % 256;
                    if (seq != expected) {
                        s.gapCount++;
                        meters.counter("bridge_seq_gap_total", "edge", edge).increment();
                        events.emit("SEQ_GAP", edge, "seq gap: expected " + expected + ", got " + seq + " (" + type + ")");
                        requestRebirth(s, "seq gap");
                    }
                }
                if (seq != null) s.lastSeq = (int) (long) seq;
                if (device != null) {
                    DeviceInfo d = s.devices.computeIfAbsent(device, k -> new DeviceInfo());
                    d.lastSeen = now;
                    if (type == MsgType.DBIRTH) {
                        d.online = true;
                        d.birthTs = now;
                    } else if (type == MsgType.DDEATH) {
                        d.online = false;
                    }
                }
            }
        }
    }

    /** 10초에 1회로 제한. 요청했으면 true. */
    public boolean requestRebirth(EdgeSession s, String reason) {
        long now = System.currentTimeMillis();
        if (!leader.isLeader() || !mqtt.isConnected()) return false;
        synchronized (s) {
            if (now - s.lastRebirthTs < props.rebirthMinIntervalMs()) return false;
            s.lastRebirthTs = now;
        }
        s.rebirthCount++;
        rebirths.inc();
        meters.counter("bridge_rebirth_requests_total", "edge", s.edgeNodeId).increment();
        mqtt.publish(Topics.Sparkplug.node(props.group(), MsgType.NCMD, s.edgeNodeId), SparkplugCodec.rebirthCommand(now), MqttQos.AT_MOST_ONCE);
        events.emit("REBIRTH", s.edgeNodeId, "NCMD Rebirth requested (" + reason + ")");
        return true;
    }

    /** 수동 Rebirth. 세션이 없으면 만든다. */
    public boolean manualRebirth(String edge) {
        return requestRebirth(sessions.computeIfAbsent(edge, EdgeSession::new), "manual");
    }

    public List<Map<String, Object>> list() {
        List<Map<String, Object>> out = new ArrayList<>();
        sessions.values().stream().sorted(Comparator.comparing(x -> x.edgeNodeId)).forEach(s -> out.add(s.summary()));
        return out;
    }

    public EdgeSession get(String edge) {
        return sessions.get(edge);
    }

    public Map<String, Object> detail(String edge) {
        EdgeSession s = sessions.get(edge);
        if (s == null) return null;
        Map<String, Object> m = s.summary();
        List<Map<String, Object>> devs = new ArrayList<>();
        s.devices.entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(e -> devs.add(BridgeEvents.map(
                "deviceId", e.getKey(), "online", e.getValue().online, "lastSeen", e.getValue().lastSeen,
                "birthTs", e.getValue().birthTs == 0 ? null : e.getValue().birthTs)));
        m.put("devices", devs);
        m.put("events", events.recent(50, null, edge));
        return m;
    }

    static final class DeviceInfo {
        volatile boolean online;
        volatile long lastSeen;
        volatile long birthTs;
    }
}
