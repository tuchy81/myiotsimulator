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
import java.util.function.LongSupplier;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * 엣지별 seq 연속성 확인과 Rebirth 요청 (스펙 04 §5.2 seq).
 * seq가 끊기면 NCMD Rebirth를 보내고, 같은 엣지에는 rebirthMinIntervalMs(60초) 안에 다시 보내지 않는다.
 * onMessage는 MQTT 처리 스레드에서만 호출된다.
 */
@Component
public class EdgeSessions {
    /** NCMD Rebirth 발신. 보낼 수 없으면(연결 없음, 리더 아님) false. */
    public interface RebirthSender {
        boolean send(String edgeNodeId, long nowMs);
    }

    private final Map<String, EdgeSession> sessions = new ConcurrentHashMap<>();
    private final long minIntervalMs;
    private final RebirthSender sender;
    private final BridgeEvents events;
    private final MeterRegistry meters;
    private final LongSupplier clock;
    final RateCounter rebirths = new RateCounter();

    @Autowired
    public EdgeSessions(BridgeProperties props, BridgeEvents events, MqttLink mqtt, LeaderElector leader, MeterRegistry meters) {
        this(props.rebirthMinIntervalMs(), (edge, now) -> {
            if (!leader.isLeader() || !mqtt.isConnected()) return false;
            mqtt.publish(Topics.Sparkplug.node(props.group(), MsgType.NCMD, edge), SparkplugCodec.rebirthCommand(now), MqttQos.AT_MOST_ONCE, false);
            return true;
        }, events, meters, System::currentTimeMillis);
    }

    EdgeSessions(long minIntervalMs, RebirthSender sender, BridgeEvents events, MeterRegistry meters, LongSupplier clock) {
        this.minIntervalMs = minIntervalMs;
        this.sender = sender;
        this.events = events;
        this.meters = meters;
        this.clock = clock;
    }

    public EdgeSession session(String edge) {
        return sessions.computeIfAbsent(edge, EdgeSession::new);
    }

    public void onMessage(MsgType type, String edge, String device, Long seq, Long bdSeq) {
        EdgeSession s = session(edge);
        long now = clock.getAsLong();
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
                s.addLifecycle("NBIRTH", null, bdSeq, now);
                events.emit("NBIRTH", edge, "NBIRTH bdSeq=" + bdSeq + " seq=" + s.lastSeq);
            }
            case NDEATH -> {
                if (s.bdSeq != null && bdSeq != null && !s.bdSeq.equals(bdSeq)) {
                    events.emit("NDEATH_STALE", edge, "NDEATH bdSeq=" + bdSeq + " ≠ session bdSeq=" + s.bdSeq + " (ignored, late Will)");
                } else {
                    s.online = false;
                    s.birthReceived = false;
                    s.devices.values().forEach(d -> d.online = false);
                    s.addLifecycle("NDEATH", null, bdSeq, now);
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
                        meters.counter("iiot.bridge.seq.gap", "edge", edge).increment();
                        events.emit("SEQ_GAP", edge, "seq gap: expected " + expected + ", got " + seq + " (" + type + ")");
                        requestRebirth(s, "seq gap");
                    }
                }
                if (seq != null) s.lastSeq = (int) (long) seq;
                if (device != null) {
                    EdgeSession.DeviceInfo d = s.devices.computeIfAbsent(device, k -> new EdgeSession.DeviceInfo());
                    d.lastSeen = now;
                    if (type == MsgType.DBIRTH) {
                        d.online = true;
                        d.birthTs = now;
                        s.addLifecycle("DBIRTH", device, null, now);
                    } else if (type == MsgType.DDEATH) {
                        d.online = false;
                        s.addLifecycle("DDEATH", device, null, now);
                    }
                }
            }
        }
    }

    /** 엣지마다 minIntervalMs에 1회로 제한. 요청했으면 true. */
    public boolean requestRebirth(EdgeSession s, String reason) {
        return requestRebirth(s, reason, false);
    }

    /**
     * @param force 60초 제한을 건너뛴다. 세션 큐를 비운 뒤(스펙 04 §8.2.1)에만 쓴다: 큐의 메시지를 일부러 버렸으므로
     *              직전에 Rebirth를 보냈더라도 그 응답(BIRTH)이 버려졌을 수 있다.
     */
    public boolean requestRebirth(EdgeSession s, String reason, boolean force) {
        long now = clock.getAsLong();
        synchronized (s) {
            if (!force && s.lastRebirthTs != 0 && now - s.lastRebirthTs < minIntervalMs) return false;
            if (!sender.send(s.edgeNodeId, now)) return false;
            s.lastRebirthTs = now;
        }
        s.rebirthCount++;
        rebirths.inc();
        meters.counter("iiot.bridge.rebirth.sent", "edge", s.edgeNodeId).increment();
        events.emit("REBIRTH", s.edgeNodeId, "NCMD Rebirth requested (" + reason + ")");
        return true;
    }

    /** 수동 Rebirth (관리 API). 같은 제한을 받는다. */
    public boolean manualRebirth(String edge) {
        return requestRebirth(session(edge), "manual");
    }

    /** 세션 큐를 비운 뒤의 Rebirth (관리 API ?force=true). 60초 제한을 받지 않는다. */
    public boolean forcedRebirth(String edge) {
        return requestRebirth(session(edge), "after session purge", true);
    }

    public List<Map<String, Object>> list() {
        List<Map<String, Object>> out = new ArrayList<>();
        sessions.values().stream().sorted(Comparator.comparing(x -> x.edgeNodeId)).forEach(s -> out.add(s.summary()));
        return out;
    }

    public long onlineCount() {
        return sessions.values().stream().filter(s -> s.online).count();
    }

    public EdgeSession get(String edge) {
        return sessions.get(edge);
    }
}
