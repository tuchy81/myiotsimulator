package com.myiot.site.bridge;

import java.util.List;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/** 브리지 Admin API (02 문서 §2.6). */
@RestController
@RequestMapping("/api/bridge")
public class AdminController {
    private final BridgeProperties props;
    private final BridgeLifecycle lifecycle;
    private final MqttLink mqtt;
    private final KafkaUplink kafka;
    private final EdgeSessions sessions;
    private final UplinkRouter router;
    private final Downlink downlink;
    private final BridgeEvents events;
    private final LeaderElector leader;

    public AdminController(BridgeProperties props, BridgeLifecycle lifecycle, MqttLink mqtt, KafkaUplink kafka, EdgeSessions sessions,
            UplinkRouter router, Downlink downlink, BridgeEvents events, LeaderElector leader) {
        this.props = props;
        this.lifecycle = lifecycle;
        this.mqtt = mqtt;
        this.kafka = kafka;
        this.sessions = sessions;
        this.router = router;
        this.downlink = downlink;
        this.events = events;
        this.leader = leader;
    }

    @GetMapping("/status")
    public Map<String, Object> status() {
        return BridgeEvents.map(
                "site", props.site(),
                "hostId", props.hostId(),
                "phase", lifecycle.phase(),
                "leader", leader.isLeader(),
                "mqttConnected", mqtt.isConnected(),
                "mqttUrl", props.mqttUrl(),
                "mqttConnectedAt", mqtt.connectedAt() == 0 ? null : mqtt.connectedAt(),
                "kafkaHealthy", kafka.isStarted() && kafka.isHealthy(),
                "kafkaBootstrap", props.kafkaBootstrap(),
                "kafkaLastError", kafka.lastError(),
                "state", BridgeEvents.map("online", mqtt.lastStateOnline(), "timestamp", mqtt.stateTimestamp(),
                        "publishedAt", mqtt.lastStatePublishedAt() == 0 ? null : mqtt.lastStatePublishedAt()),
                "internalQueue", BridgeEvents.map("size", kafka.queueSize(), "max", props.internalQueueMax(),
                        "backpressure", kafka.isBackpressure(), "dropped", kafka.dropped(), "sentRecords", kafka.sent()),
                "startedAt", lifecycle.startedAt());
    }

    @GetMapping("/edges")
    public List<Map<String, Object>> edges() {
        return sessions.list();
    }

    @GetMapping("/edges/{edge}")
    public ResponseEntity<Map<String, Object>> edge(@PathVariable String edge) {
        Map<String, Object> d = sessions.detail(edge);
        return d == null ? ResponseEntity.notFound().build() : ResponseEntity.ok(d);
    }

    @PostMapping("/edges/{edge}/rebirth")
    public ResponseEntity<Map<String, Object>> rebirth(@PathVariable String edge) {
        if (!com.myiot.contracts.IdRules.isNodeId(edge)) return ResponseEntity.badRequest().body(Map.of("message", "invalid edge id"));
        if (!mqtt.isConnected()) return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(Map.of("message", "MQTT not connected"));
        boolean ok = sessions.manualRebirth(edge);
        return ok ? ResponseEntity.ok(Map.of("requested", true))
                : ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS).body(Map.of("requested", false, "message", "rebirth rate-limited (10s per edge)"));
    }

    @GetMapping("/routes/stats")
    public List<Map<String, Object>> routes() {
        return router.stats();
    }

    @GetMapping("/downlink/stats")
    public Map<String, Object> downlink() {
        return downlink.stats();
    }

    @GetMapping("/events")
    public SseEmitter events() {
        return events.subscribe();
    }

    /** site-admin 폴링용: after보다 새 이벤트(최신순). */
    @GetMapping("/events/recent")
    public List<BridgeEvents.Event> recent(@RequestParam(required = false) Long after, @RequestParam(defaultValue = "100") int limit,
            @RequestParam(required = false) String edge) {
        return events.recent(Math.min(limit, 500), after, edge);
    }

    @PostMapping("/state/republish")
    public ResponseEntity<Map<String, Object>> republish() {
        if (!mqtt.isConnected()) return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(Map.of("message", "MQTT not connected"));
        try {
            mqtt.publishState(true).get(5, java.util.concurrent.TimeUnit.SECONDS);
            return ResponseEntity.ok(Map.of("online", true, "timestamp", mqtt.stateTimestamp()));
        } catch (Exception e) {
            return ResponseEntity.status(HttpStatus.BAD_GATEWAY).body(Map.of("message", e.toString()));
        }
    }
}
