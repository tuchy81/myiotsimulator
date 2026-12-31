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
    private final MessageTrace trace;
    private final DataAckAggregator acks;
    private final BackfillGovernor backfill;
    private final BirthCacheWarmer warmer;

    public AdminController(BridgeProperties props, BridgeLifecycle lifecycle, MqttLink mqtt, KafkaUplink kafka, UplinkRouter router,
                           Downlink downlink, EdgeSessions sessions, BridgeEvents events, LeaderElector leader, MessageTrace trace,
                           DataAckAggregator acks, BackfillGovernor backfill, BirthCacheWarmer warmer) {
        this.acks = acks;
        this.backfill = backfill;
        this.warmer = warmer;
        this.props = props;
        this.lifecycle = lifecycle;
        this.mqtt = mqtt;
        this.kafka = kafka;
        this.router = router;
        this.downlink = downlink;
        this.sessions = sessions;
        this.events = events;
        this.leader = leader;
        this.trace = trace;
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
                "ha", ha(),
                "dataAck", acks.stats(),
                "backfill", backfill.stats(),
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
    public ResponseEntity<?> rebirth(@PathVariable String edge, @RequestParam(defaultValue = "false") boolean force) {
        if (!IdRules.isNodeId(edge)) return ResponseEntity.badRequest().body(Map.of("message", "invalid edge id"));
        // force: 세션 큐를 비운 뒤 콘솔이 쓴다 (스펙 04 §8.2.1). 그 밖의 수동 Rebirth는 60초 제한을 받는다
        boolean ok = force ? sessions.forcedRebirth(edge) : sessions.manualRebirth(edge);
        return ResponseEntity.ok(Map.of("requested", ok, "message",
                ok ? "NCMD Rebirth sent" : "not sent: 60초 안에 이미 보냈거나 브로커에 연결되어 있지 않음"));
    }

    /** 메시지 흐름 추적 시작 (스펙 04 §5.3, §8.2.2). 최대 5대, 6번째는 409. 30분 뒤 스스로 꺼진다. */
    @PostMapping("/edges/{edge}/trace")
    public ResponseEntity<?> traceStart(@PathVariable String edge) {
        if (!IdRules.isNodeId(edge)) return ResponseEntity.badRequest().body(Map.of("message", "invalid edge id"));
        try {
            Map<String, Object> v = trace.start(edge);
            events.emit("TRACE_START", edge, "message trace started (until " + v.get("expiresAt") + ")");
            return ResponseEntity.ok(v);
        } catch (MessageTrace.LimitExceeded e) {
            return ResponseEntity.status(409).body(Map.of("message", e.getMessage(), "tracing", trace.active()));
        }
    }

    @DeleteMapping("/edges/{edge}/trace")
    public Map<String, Object> traceStop(@PathVariable String edge) {
        boolean was = trace.stop(edge);
        if (was) events.emit("TRACE_STOP", edge, "message trace stopped");
        return BridgeEvents.map("edgeNodeId", edge, "active", false, "stopped", was);
    }

    /** 최근 200건의 머리 정보 (최신순). 메트릭 이름·값과 명령 봉투 내용은 들어 있지 않다. */
    @GetMapping("/edges/{edge}/trace")
    public Map<String, Object> traceView(@PathVariable String edge) {
        return trace.view(edge);
    }

    /**
     * 현재 STATE를 다시 발행한다 (retain). 콘솔이 retained STATE를 지운 뒤 부른다 (스펙 04 §8.2.1: 지운 뒤 브리지가 현재 상태를 다시 발행하는지 확인).
     * 스펙 §5.3 표에는 없는, 이 구현이 더한 엔드포인트다.
     */
    @PostMapping("/state/republish")
    public Map<String, Object> republishState() {
        boolean ok;
        try {
            ok = mqtt.republishState().get(5, java.util.concurrent.TimeUnit.SECONDS).getError().isEmpty();
        } catch (Exception e) {
            ok = false;
        }
        return BridgeEvents.map("republished", ok, "online", mqtt.isStateOnline(), "timestamp", mqtt.stateTimestamp());
    }

    /**
     * 액티브 양보 (B03). kafka 모드: 액티브가 리더 그룹에서 빠지고(202) 스탠바이가 이어받는다. 스탠바이에 요청하면 409.
     * single 모드: 전환 대상이 없어 409.
     */
    @PostMapping("/failover")
    public ResponseEntity<?> failover() {
        LeaderElector.FailoverResult r = leader.failover();
        if (r.ok()) events.emit("FAILOVER_REQUESTED", null, r.message());
        return ResponseEntity.status(r.httpStatus()).body(BridgeEvents.map("ok", r.ok(), "message", r.message(), "ha", leader.status()));
    }

    private Map<String, Object> ha() {
        Map<String, Object> m = leader.status();
        m.put("instanceId", props.ha().instanceId());
        if ("kafka".equals(leader.mode())) m.put("birthCache", warmer.stats());
        return m;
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
