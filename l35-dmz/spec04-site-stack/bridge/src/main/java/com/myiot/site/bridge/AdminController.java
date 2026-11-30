package com.myiot.site.bridge;

import com.myiot.contracts.IdRules;
import com.myiot.contracts.payload.ConnectionPackage;
import java.util.List;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/** 관리 API (스펙 04 §5.3, 내부 전용 8081). */
@RestController
@RequestMapping("/admin")
public class AdminController {
    private final BridgeProperties props;
    private final BridgeLifecycle lifecycle;
    private final MqttLink mqtt;
    private final KafkaUplink kafka;
    private final UplinkRouter router;
    private final Downlink downlink;
    private final EdgeSessions sessions;
    private final BridgeEvents events;
    private final LeaderElector leader;

    public AdminController(BridgeProperties props, BridgeLifecycle lifecycle, MqttLink mqtt, KafkaUplink kafka, UplinkRouter router,
                           Downlink downlink, EdgeSessions sessions, BridgeEvents events, LeaderElector leader) {
        this.props = props;
        this.lifecycle = lifecycle;
        this.mqtt = mqtt;
        this.kafka = kafka;
        this.router = router;
        this.downlink = downlink;
        this.sessions = sessions;
        this.events = events;
        this.leader = leader;
    }

    @GetMapping("/status")
    public Map<String, Object> status() {
        ConnectionPackage pkg = lifecycle.connectionPackage();
        boolean kafkaUp = kafka.isStarted() && kafka.isOnline();
        return BridgeEvents.map(
                "bridgeId", props.hostId(),
                "site", props.site(),
                "role", leader.isLeader() ? "active" : "standby",
                "phase", lifecycle.phase(),
                "phaseDetail", lifecycle.phaseDetail(),
                "state", BridgeEvents.map("online", mqtt.isStateOnline(), "timestamp", mqtt.stateTimestamp(),
                        "lastPublishedAt", mqtt.lastStatePublishedAt() == 0 ? null : mqtt.lastStatePublishedAt(), "reason", mqtt.stateReason()),
                "mqtt", BridgeEvents.map("connected", mqtt.isConnected(), "url", props.mqttUrl(),
                        "connectedAt", mqtt.connectedAt() == 0 ? null : mqtt.connectedAt()),
                "kafka", BridgeEvents.map("connected", kafkaUp, "bootstrap", pkg == null ? null : pkg.bootstrapServers(),
                        "auth", pkg == null ? null : pkg.auth(), "lastError", kafka.lastError(),
                        "lastProduceLatencyMs", kafka.lastLatencyMs(), "lastSuccessTs", kafka.lastSuccessTs(),
                        "queueSize", kafka.queueSize(), "dropped", kafka.dropped(), "produced", kafka.sent()),
                "rates", BridgeEvents.map("mqttPerSec", round(router.mqttPerSecond()), "kafkaPerSec", round(kafka.perSecond())),
                "routes", router.stats(),
                "downlink", downlink.stats(),
                "edgesOnline", sessions.onlineCount(),
                "uptimeSec", (System.currentTimeMillis() - lifecycle.startedAt()) / 1000);
    }

    @GetMapping("/edges")
    public List<Map<String, Object>> edges() {
        return sessions.list();
    }

    @GetMapping("/edges/{edge}")
    public ResponseEntity<?> edge(@PathVariable String edge) {
        EdgeSession s = sessions.get(edge);
        if (s == null) return ResponseEntity.status(404).body(Map.of("message", "unknown edge " + edge));
        Map<String, Object> m = s.detail();
        m.put("events", events.recent(50, null, edge));
        return ResponseEntity.ok(m);
    }

    @PostMapping("/edges/{edge}/rebirth")
    public ResponseEntity<?> rebirth(@PathVariable String edge) {
        if (!IdRules.isNodeId(edge)) return ResponseEntity.badRequest().body(Map.of("message", "invalid edge id"));
        boolean ok = sessions.manualRebirth(edge);
        return ResponseEntity.ok(Map.of("requested", ok, "message",
                ok ? "NCMD Rebirth sent" : "not sent: 60초 안에 이미 보냈거나 브로커에 연결되어 있지 않음"));
    }

    /** 액티브 양보는 Kubernetes(Lease) 설치에서만 뜻이 있다 (스펙 04 §3.1). */
    @PostMapping("/failover")
    public ResponseEntity<?> failover() {
        return ResponseEntity.status(409).body(Map.of("ok", false, "message", "Compose 설치는 브리지가 단일 인스턴스라 전환 대상이 없습니다"));
    }

    @GetMapping("/events")
    public List<BridgeEvents.Event> events(@RequestParam(defaultValue = "100") int limit, @RequestParam(required = false) String type,
                                           @RequestParam(required = false) String edge) {
        List<BridgeEvents.Event> all = events.recent(type == null ? Math.min(limit, 500) : 500, null, edge);
        return type == null ? all : all.stream().filter(e -> e.type().equals(type)).limit(limit).toList();
    }

    private static double round(double v) {
        return Math.round(v * 100) / 100.0;
    }
}
