package com.myiot.site.testkit.edgestub;

import com.myiot.contracts.IdRules;
import com.myiot.contracts.MsgType;
import com.myiot.contracts.Topics;
import com.myiot.contracts.tls.TlsMaterial;
import jakarta.annotation.PreDestroy;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import javax.net.ssl.TrustManagerFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

/**
 * 엣지 N대를 만들고 돌린다 (스펙 04 §9). 모든 엣지가 스케줄러 하나를 같이 쓴다.
 * 접속은 STUB_CONNECT_RATE(초당 대수)로 나눠서 열고, 수집 tick은 엣지마다 주기 안에서 위상을 흩는다.
 */
@Service
public class StubManager {
    private static final Logger log = LoggerFactory.getLogger(StubManager.class);

    private record Edge(String id, EdgeCore core, List<ScheduledFuture<?>> tasks, EdgeConnection[] conn) {}

    private final StubProperties props;
    private final CertProvider certs;
    private final ScheduledThreadPoolExecutor scheduler;
    private final Map<String, Edge> edges = new ConcurrentHashMap<>();
    private final List<String> order = new ArrayList<>();
    private volatile LoadShape shape;
    private volatile boolean running;
    private TrustManagerFactory trust;

    public StubManager(StubProperties props, CertProvider certs) {
        this.props = props;
        this.certs = certs;
        this.shape = props.initialShape();
        AtomicInteger n = new AtomicInteger();
        this.scheduler = new ScheduledThreadPoolExecutor(
                Math.max(2, Math.min(8, Runtime.getRuntime().availableProcessors())),
                r -> {
                    Thread t = new Thread(r, "stub-" + n.incrementAndGet());
                    t.setDaemon(true);
                    return t;
                });
        this.scheduler.setRemoveOnCancelPolicy(true);
    }

    @EventListener(ApplicationReadyEvent.class)
    public void autostart() {
        if (props.autostart()) start();
    }

    public String edgeId(int index) {
        return IdRules.requireNodeId(String.format("%s%03d", props.edgePrefix(), props.edgeStart() + index), "edgeNodeId");
    }

    public synchronized void start() {
        if (running) return;
        running = true;
        LoadShape s = shape;
        long gapMs = (long) (1000.0 / Math.max(0.1, props.connectRate()));
        log.info("starting {} edges x {} devices x {} tags, period {} ms, cert mode {}", s.edges(), s.devices(), s.tags(), s.periodMs(), props.certMode());
        if (s.tags() > 4000) log.warn("DBIRTH with {} tags exceeds the 256KB message rule (스펙 00 §5.3); use more devices with fewer tags", s.tags());
        for (int i = 0; i < s.edges(); i++) {
            String id = edgeId(i);
            EdgeModel model = new EdgeModel(props.group(), id, s.devices(), s.tags());
            EdgePayloads payloads = new EdgePayloads(model);
            EdgeConnection[] conn = new EdgeConnection[1];
            EdgeCore core = new EdgeCore(model, payloads, new EdgeCore.Transport() {
                @Override
                public void publish(String topic, byte[] payload, boolean qos1) {
                    EdgeConnection c = conn[0];
                    if (c != null) c.publish(topic, payload, qos1);
                }

                @Override
                public void publish(String topic, byte[] payload, boolean qos1, java.util.Map<String, String> userProperties) {
                    EdgeConnection c = conn[0];
                    if (c != null) c.publish(topic, payload, qos1, userProperties);
                }
            }, new EdgeCore.Settings(s.periodMs(), props.rewindSeconds() * 1000L, props.replayFactor(), props.bufferMaxSamples(), props.jid()));
            Edge e = new Edge(id, core, new ArrayList<>(), conn);
            edges.put(id, e);
            order.add(id);
            e.tasks().add(scheduler.schedule(() -> open(e, payloads), i * gapMs, TimeUnit.MILLISECONDS));
            long phase = ThreadLocalRandom.current().nextLong(s.periodMs());
            e.tasks().add(scheduler.scheduleAtFixedRate(() -> guarded(e, () -> core.tick(System.currentTimeMillis())), phase, s.periodMs(), TimeUnit.MILLISECONDS));
            long hp = Math.max(1000, props.healthPeriodMs());
            e.tasks().add(scheduler.scheduleAtFixedRate(() -> guarded(e, () -> core.healthTick(System.currentTimeMillis())),
                    ThreadLocalRandom.current().nextLong(hp), hp, TimeUnit.MILLISECONDS));
        }
    }

    private void open(Edge e, EdgePayloads payloads) {
        try {
            EdgeCredentials creds = certs.obtain(e.id());
            e.core().certNotAfter(creds.cert().getNotAfter().getTime());
            EdgeConnection c = new EdgeConnection(props.group(), e.id(), props.brokerUri(), creds, trust(), payloads);
            c.bind(e.core());
            synchronized (this) {
                if (!running || edges.get(e.id()) != e) return; // 그 사이 stop
                e.conn()[0] = c;
            }
            c.connect();
        } catch (Exception ex) {
            log.warn("{}: cannot start: {}", e.id(), ex.toString());
            e.core().error("start failed: " + ex.getMessage(), System.currentTimeMillis());
        }
    }

    private synchronized TrustManagerFactory trust() throws Exception {
        if (trust == null) trust = TlsMaterial.trustManagerFactory(Path.of(props.caCert()));
        return trust;
    }

    private static void guarded(Edge e, Runnable r) {
        try {
            r.run();
        } catch (RuntimeException ex) {
            // 스케줄 작업이 예외로 멈추지 않게 한다
            e.core().error("tick failed: " + ex, System.currentTimeMillis());
        }
    }

    public synchronized void stop() {
        if (!running) return;
        running = false;
        for (Edge e : edges.values()) {
            e.tasks().forEach(t -> t.cancel(false));
            EdgeConnection c = e.conn()[0];
            if (c != null) c.disconnect(false);
        }
        edges.clear();
        order.clear();
        log.info("stopped");
    }

    /** 다른 형태로 다시 시작 (POST /stub/load). */
    public synchronized void reload(LoadShape s) {
        // 엣지 ID 규칙을 미리 확인
        IdRules.requireNodeId(String.format("%s%03d", props.edgePrefix(), props.edgeStart() + s.edges() - 1), "edgeNodeId");
        stop();
        shape = s;
        start();
    }

    /** 접속 폭주: 모든 연결을 한꺼번에 끊고 바로 다시 붙는다. 이어서 직전 10초분 재전송이 뒤따른다 (S4-10). */
    public synchronized int storm() {
        int n = 0;
        for (Edge e : edges.values()) {
            EdgeConnection c = e.conn()[0];
            if (c != null && e.core().isConnected()) {
                c.disconnect(true);
                n++;
            }
        }
        log.info("storm: dropped {} connections", n);
        return n;
    }

    public boolean seqGap(String edge, int skip) {
        Edge e = edges.get(edge);
        if (e == null) return false;
        e.core().skipSeq(skip);
        return true;
    }

    /**
     * ACL 시험용 발행 (S4-03, S4-04). kind: cross-edge(다른 엣지의 NBIRTH), dcmd, foreign-group(다른 그룹).
     * 엣지가 없거나 연결 객체가 없으면 null.
     */
    public CompletableFuture<Map<String, Object>> probe(String edge, String kind, String target) {
        Edge e = edges.get(edge);
        if (e == null || e.conn()[0] == null) return null;
        long now = System.currentTimeMillis();
        String g = props.group();
        String topic = switch (kind) {
            case "cross-edge" -> Topics.Sparkplug.node(g, MsgType.NBIRTH, target == null ? "OTHER-EDGE-999" : target);
            // DCMD는 금지 토픽이다 (스펙 00 §5.2 "DCMD 금지, ACL로 전면 차단"). 운영 코드가 계약 라이브러리로
            // 만들 일이 없는 토픽이므로 이 거부 시험 경로에서만 문자열로 직접 만든다.
            case "dcmd" -> Topics.Sparkplug.NAMESPACE + "/" + g + "/DCMD/" + edge + "/" + (target == null ? "DEV-01" : IdRules.requireNodeId(target, "deviceId"));
            // 다른 그룹 토픽도 시험에서만 직접 만든다 (실제 엣지는 인증서의 {G}만 쓴다).
            case "foreign-group" -> Topics.Sparkplug.NAMESPACE + "/" + IdRules.requireNodeId(target == null ? "XXX-D99-P99" : target, "group") + "/NBIRTH/" + edge;
            default -> throw new IllegalArgumentException("kind must be cross-edge|dcmd|foreign-group");
        };
        if (!e.core().isConnected()) {
            // 붙어 있지 않으면 바로 알린다 (클라이언트가 재접속 뒤로 발행을 미루지 않게)
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("edge", edge);
            m.put("topic", topic);
            m.put("reasonCode", null);
            m.put("allowed", false);
            m.put("error", "not connected");
            m.put("kind", kind);
            return CompletableFuture.completedFuture(m);
        }
        // 실수로 허용돼도 세션을 흔들지 않도록 bdSeq만 든 최소 페이로드를 보낸다
        byte[] payload = new EdgePayloads(new EdgeModel(g, edge, 1, 1)).ndeath(now, 0);
        return e.conn()[0].probe(topic, payload).thenApply(m -> {
            m.put("kind", kind);
            return m;
        });
    }

    public Map<String, Object> status() {
        LoadShape s = shape;
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("running", running);
        m.put("site", props.site());
        m.put("brokerUrl", props.brokerUrl());
        m.put("certMode", props.certMode());
        Map<String, Object> sh = new LinkedHashMap<>();
        sh.put("edges", s.edges());
        sh.put("devices", s.devices());
        sh.put("tags", s.tags());
        sh.put("periodMs", s.periodMs());
        m.put("shape", sh);
        List<Map<String, Object>> list = new ArrayList<>();
        List<String> ids;
        synchronized (this) {
            ids = new ArrayList<>(order);
        }
        int connected = 0, online = 0, born = 0;
        long buffered = 0, ddata = 0, hist = 0;
        for (String id : ids) {
            Edge e = edges.get(id);
            if (e == null) continue;
            Map<String, Object> st = e.core().status();
            list.add(st);
            if (Boolean.TRUE.equals(st.get("connected"))) connected++;
            if (Boolean.TRUE.equals(st.get("stateOnline"))) online++;
            if (Boolean.TRUE.equals(st.get("born"))) born++;
            buffered += ((Number) st.get("buffered")).longValue();
            @SuppressWarnings("unchecked")
            Map<String, Object> sent = (Map<String, Object>) st.get("sent");
            ddata += ((Number) sent.get("ddata")).longValue();
            hist += ((Number) sent.get("ddataHistorical")).longValue();
        }
        Map<String, Object> totals = new LinkedHashMap<>();
        totals.put("edges", list.size());
        totals.put("connected", connected);
        totals.put("stateOnline", online);
        totals.put("born", born);
        totals.put("buffered", buffered);
        totals.put("ddata", ddata);
        totals.put("ddataHistorical", hist);
        m.put("totals", totals);
        m.put("edges", list);
        return m;
    }

    @PreDestroy
    public void shutdown() {
        stop();
        scheduler.shutdownNow();
    }
}
