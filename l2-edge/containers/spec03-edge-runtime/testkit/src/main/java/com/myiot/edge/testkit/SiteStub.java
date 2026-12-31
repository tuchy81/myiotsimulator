package com.myiot.edge.testkit;

import com.hivemq.client.mqtt.MqttClient;
import com.hivemq.client.mqtt.MqttGlobalPublishFilter;
import com.hivemq.client.mqtt.datatypes.MqttQos;
import com.hivemq.client.mqtt.mqtt5.Mqtt5AsyncClient;
import com.myiot.contracts.Json;
import com.myiot.contracts.MsgType;
import com.myiot.contracts.Topics;
import com.myiot.contracts.payload.DataAck;
import com.myiot.contracts.payload.JidRanges;
import com.myiot.contracts.payload.StatePayload;
import com.myiot.contracts.sparkplug.SparkplugCodec;
import com.myiot.contracts.tls.TlsMaterial;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.eclipse.tahu.protobuf.SparkplugBProto.Payload;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * 사이트 스텁 (스펙 00 §11, 스펙 03 §11.2): 브리지(C07) 자리에서 STATE를 내고 NCMD Rebirth를 보내며, 엣지가 올린 것을 받아 센다.
 * 브로커는 따로 띄운 Mosquitto(mTLS 8883)이고 여기는 bridge-{G} 인증서로 붙는다. STATE는 REST로 수동 전환한다.
 * seq 누락을 감지하고(선택) 자동으로 Rebirth를 요청할 수 있다. 개발 환경 전용이다.
 * B02: DDATA의 User Property jid를 모아 1초마다(또는 1,000건마다) data/ack(QoS 1)를 보낸다 (브리지 흉내).
 * POST /data-ack?on=false로 멈추면 ack 차단(F16) 또는 N-1 브리지(ack 없음)를 흉내 낸다.
 */
@Component
@ConditionalOnProperty(name = "testkit.mode", havingValue = "site-stub", matchIfMissing = true)
public class SiteStub {
    private static final Logger log = LoggerFactory.getLogger(SiteStub.class);
    private static final int KEEP = 200;
    private static final int MAX_KEYS = 2_000_000;

    /** 엣지 노드별 수신 통계. */
    public static final class EdgeStats {
        public final Map<String, Long> counts = new TreeMap<>();
        public long historicalMetrics;
        public long liveMetrics;
        public long seqGaps;
        public int lastSeq = -1;
        public long bdSeq = -1;
        public long lastNbirthTs;
        public long rebirthsSent;
        public long dataBeforeBirth;
        public long ddataWithJid;
        public long ddataBackfill;
        public long dataAcksSent;
        public long jidsAcked;
        final List<long[]> pendingJids = new ArrayList<>();
        long pendingCount;
        public final Map<String, Boolean> devices = new TreeMap<>();
        public final Map<String, Object> sys = new TreeMap<>();
        final Map<Long, String> aliasNames = new HashMap<>();
        final Map<Long, String> aliasDevice = new HashMap<>();
    }

    @Value("${testkit.stub.broker-url}") String brokerUrl;
    @Value("${testkit.stub.cert}") String cert;
    @Value("${testkit.stub.key}") String key;
    @Value("${testkit.stub.ca}") String ca;
    @Value("${testkit.stub.site}") String site;
    @Value("${testkit.stub.initial-state}") String initialState;
    @Value("${testkit.stub.auto-rebirth}") boolean autoRebirth;
    @Value("${testkit.stub.data-ack:true}") volatile boolean dataAck;
    /** data/ack의 backfill.maxKBps. 음수면 backfill 항목을 빼고 보낸다 (엣지는 ×5 규칙을 쓴다). 0이면 allowed=false. */
    @Value("${testkit.stub.backfill-kbps:256}") volatile int backfillKbps;

    private final ScheduledExecutorService ackExec = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "stub-data-ack");
        t.setDaemon(true);
        return t;
    });

    private Mqtt5AsyncClient client;
    private volatile boolean online;
    private volatile boolean connected;
    private final Map<String, EdgeStats> edges = new LinkedHashMap<>();
    private final Deque<Map<String, Object>> recent = new ArrayDeque<>();
    private final List<Map<String, Object>> acks = new ArrayList<>();
    private final Map<String, String> shadowReported = new LinkedHashMap<>();
    private final Map<String, long[]> received = new HashMap<>(); // device|metric|ts → {횟수, 재전송 횟수}
    private long publishedWhileOffline;

    @PostConstruct
    void start() throws Exception {
        online = !"offline".equalsIgnoreCase(initialState);
        URI u = URI.create(brokerUrl);
        String hostId = Topics.Sparkplug.hostId(site);
        client = MqttClient.builder().useMqttVersion5().identifier(hostId)
                .serverHost(u.getHost()).serverPort(u.getPort() < 0 ? 8883 : u.getPort())
                .sslConfig().keyManagerFactory(TlsMaterial.keyManagerFactory(Path.of(cert), Path.of(key)))
                .trustManagerFactory(TlsMaterial.trustManagerFactory(Path.of(ca))).applySslConfig()
                .automaticReconnect().initialDelay(1, TimeUnit.SECONDS).maxDelay(10, TimeUnit.SECONDS).applyAutomaticReconnect()
                .addConnectedListener(c -> {
                    connected = true;
                    log.info("site stub connected {} as {}", brokerUrl, hostId);
                    client.subscribeWith().topicFilter(Topics.Sparkplug.groupFilter(site)).qos(MqttQos.AT_LEAST_ONCE).send();
                    client.subscribeWith().topicFilter(Topics.Iiot.cmdAckFilter(site)).qos(MqttQos.AT_LEAST_ONCE).send();
                    client.subscribeWith().topicFilter(Topics.Iiot.shadowReportedFilter(site)).qos(MqttQos.AT_LEAST_ONCE).send();
                    publishState();
                })
                .addDisconnectedListener(c -> connected = false)
                // 브리지가 죽으면 브로커가 STATE offline을 낸다 (Sparkplug 3.0 Host Application Will)
                .willPublish().topic(Topics.Sparkplug.state(hostId)).qos(MqttQos.AT_LEAST_ONCE).retain(true)
                .payload(Json.write(new StatePayload(false, System.currentTimeMillis()))).applyWillPublish()
                .buildAsync();
        client.publishes(MqttGlobalPublishFilter.ALL, p -> {
            String jid = null;
            String tier = null;
            for (var up : p.getUserProperties().asList()) {
                if (up.getName().toString().equals("jid")) jid = up.getValue().toString();
                else if (up.getName().toString().equals("tier")) tier = up.getValue().toString();
            }
            onMessage(p.getTopic().toString(), p.getPayloadAsBytes(), jid, tier);
        });
        client.connectWith().cleanStart(true).keepAlive(30).send();
        ackExec.scheduleWithFixedDelay(this::flushDataAcks, 1, 1, TimeUnit.SECONDS);
    }

    public boolean connected() {
        return connected;
    }

    // ---------------------------------------------------------------- 조작

    /** STATE를 수동으로 전환한다 (S3-04). */
    public synchronized boolean setOnline(boolean on) {
        online = on;
        publishState();
        log.info("STATE → {}", on ? "online" : "offline");
        return online;
    }

    private void publishState() {
        client.publishWith().topic(Topics.Sparkplug.state(Topics.Sparkplug.hostId(site))).qos(MqttQos.AT_LEAST_ONCE).retain(true)
                .payload(Json.write(new StatePayload(online, System.currentTimeMillis()))).send();
    }

    /** NCMD Node Control/Rebirth = true (S3-07). */
    public synchronized void rebirth(String edge) {
        client.publishWith().topic(Topics.Sparkplug.node(site, MsgType.NCMD, edge)).qos(MqttQos.AT_MOST_ONCE)
                .payload(SparkplugCodec.rebirthCommand(System.currentTimeMillis())).send();
        edges.computeIfAbsent(edge, k -> new EdgeStats()).rebirthsSent++;
        log.info("NCMD Rebirth → {}", edge);
    }

    public void publishCommand(String edge, String jws) {
        client.publishWith().topic(Topics.Iiot.cmdReq(site, edge)).qos(MqttQos.AT_LEAST_ONCE)
                .payload(jws.getBytes(StandardCharsets.US_ASCII)).send();
    }

    public void publishShadowDesired(String edge, byte[] json) {
        client.publishWith().topic(Topics.Iiot.shadowDesired(site, edge)).qos(MqttQos.AT_LEAST_ONCE).retain(true).payload(json).send();
    }

    public void setAutoRebirth(boolean on) {
        autoRebirth = on;
    }

    /** data/ack 켜기·끄기와 허가 속도 (B02 시험). */
    public synchronized Map<String, Object> setDataAck(boolean on, Integer kbps) {
        dataAck = on;
        if (kbps != null) backfillKbps = kbps;
        if (!on) edges.values().forEach(e -> {
            e.pendingJids.clear();
            e.pendingCount = 0;
        });
        log.info("data/ack {} (backfill maxKBps {})", on ? "on" : "off", backfillKbps);
        return Map.of("dataAck", dataAck, "backfillKbps", backfillKbps);
    }

    /** 모아 둔 jid를 엣지마다 data/ack로 보낸다 (브리지는 Kafka 송신 콜백 성공 뒤에 한다). */
    synchronized void flushDataAcks() {
        if (!connected || !dataAck) return;
        edges.forEach((edge, st) -> {
            if (st.pendingJids.isEmpty()) return;
            List<long[]> ranges = JidRanges.merge(st.pendingJids);
            st.pendingJids.clear();
            st.pendingCount = 0;
            DataAck.Backfill bf = backfillKbps < 0 ? null : new DataAck.Backfill(backfillKbps > 0, Math.max(0, backfillKbps));
            client.publishWith().topic(Topics.Iiot.dataAck(site, edge)).qos(MqttQos.AT_LEAST_ONCE)
                    .payload(Json.write(new DataAck(DataAck.VERSION, edge, ranges, System.currentTimeMillis(), bf))).send();
            st.dataAcksSent++;
            st.jidsAcked += JidRanges.count(ranges);
        });
    }

    public synchronized void reset() {
        edges.clear();
        recent.clear();
        acks.clear();
        received.clear();
        publishedWhileOffline = 0;
    }

    // ---------------------------------------------------------------- 수신

    synchronized void onMessage(String topic, byte[] payload) {
        onMessage(topic, payload, null, null);
    }

    synchronized void onMessage(String topic, byte[] payload, String jid, String tier) {
        var iiot = Topics.Iiot.parse(topic);
        if (iiot.isPresent()) {
            String text = new String(payload, StandardCharsets.UTF_8);
            if (iiot.get().type() == MsgType.CMD_ACK) {
                Map<String, Object> a = new LinkedHashMap<>();
                a.put("edgeNodeId", iiot.get().edgeNodeId());
                a.put("recvTs", System.currentTimeMillis());
                try {
                    a.put("ack", Json.MAPPER.readValue(payload, Map.class));
                } catch (Exception e) {
                    a.put("raw", text);
                }
                acks.add(a);
                log.info("cmd/ack {}", text);
            } else if (iiot.get().type() == MsgType.SHADOW_REPORTED) {
                shadowReported.put(iiot.get().edgeNodeId(), text);
                log.info("shadow/reported {}", text);
            }
            return;
        }
        var spOpt = Topics.Sparkplug.parse(topic);
        if (spOpt.isEmpty() || spOpt.get().type() == MsgType.STATE || spOpt.get().type() == MsgType.NCMD) return;
        Topics.SparkplugTopic sp = spOpt.get();
        EdgeStats st = edges.computeIfAbsent(sp.edgeNodeId(), k -> new EdgeStats());
        st.counts.merge(sp.type().name(), 1L, Long::sum);
        if (!online && sp.type() != MsgType.NDEATH) publishedWhileOffline++; // STATE offline인데 엣지가 발행했다 (계약 위반)
        Payload p;
        try {
            p = SparkplugCodec.decode(payload);
        } catch (Exception e) {
            st.counts.merge("INVALID", 1L, Long::sum);
            return;
        }
        int hist = 0;
        switch (sp.type()) {
            case NBIRTH -> {
                st.lastSeq = (int) p.getSeq();
                st.lastNbirthTs = System.currentTimeMillis();
                Long bd = SparkplugCodec.bdSeq(p);
                st.bdSeq = bd == null ? -1 : bd;
                st.devices.replaceAll((k, v) -> false);
                p.getMetricsList().forEach(m -> {
                    if (m.getName().startsWith("_sys/") && !m.getIsNull()) st.sys.put(m.getName(), SparkplugCodec.getValue(m));
                });
            }
            case NDEATH -> {
                st.devices.replaceAll((k, v) -> false);
                st.lastSeq = -1;
            }
            default -> {
                if (p.hasSeq()) {
                    int seq = (int) p.getSeq();
                    if (st.lastSeq >= 0 && seq != (st.lastSeq + 1) % 256) {
                        st.seqGaps++;
                        log.warn("seq gap from {}: {} → {} on {}", sp.edgeNodeId(), st.lastSeq, seq, sp.type());
                        if (autoRebirth) rebirth(sp.edgeNodeId());
                    }
                    st.lastSeq = seq;
                }
                if (sp.type() == MsgType.DBIRTH) {
                    st.devices.put(sp.deviceId(), true);
                    p.getMetricsList().forEach(m -> {
                        st.aliasNames.put(m.getAlias(), m.getName());
                        st.aliasDevice.put(m.getAlias(), sp.deviceId());
                    });
                } else if (sp.type() == MsgType.DDEATH) {
                    st.devices.put(sp.deviceId(), false);
                } else if (sp.type() == MsgType.DDATA) {
                    boolean birthed = Boolean.TRUE.equals(st.devices.get(sp.deviceId()));
                    if (!birthed) st.dataBeforeBirth++;
                    if ("backfill".equals(tier)) st.ddataBackfill++;
                    if (jid != null && !jid.isBlank()) {
                        st.ddataWithJid++;
                        // 브리지처럼 BIRTH를 받은 장치의 DDATA만 확인한다 (B02 P4: BIRTH 미수신이면 ack하지 않음)
                        if (dataAck && birthed) {
                            try {
                                List<long[]> r = JidRanges.parse(jid);
                                st.pendingJids.addAll(r);
                                st.pendingCount += JidRanges.count(r);
                                if (st.pendingCount >= 1000) ackExec.execute(this::flushDataAcks);
                            } catch (RuntimeException e) {
                                st.counts.merge("BAD_JID", 1L, Long::sum);
                            }
                        }
                    }
                    for (Payload.Metric m : p.getMetricsList()) {
                        String name = m.hasName() && !m.getName().isEmpty() ? m.getName() : st.aliasNames.getOrDefault(m.getAlias(), "alias:" + m.getAlias());
                        if (m.getIsHistorical()) {
                            hist++;
                            st.historicalMetrics++;
                        } else {
                            st.liveMetrics++;
                        }
                        if (received.size() < MAX_KEYS) {
                            long[] c = received.computeIfAbsent(sp.deviceId() + "|" + name + "|" + m.getTimestamp(), k -> new long[2]);
                            c[0]++;
                            if (m.getIsHistorical()) c[1]++;
                        }
                    }
                } else if (sp.type() == MsgType.NDATA) {
                    p.getMetricsList().forEach(m -> {
                        if (!m.getIsNull()) st.sys.put(m.getName(), SparkplugCodec.getValue(m));
                    });
                }
            }
        }
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("recvTs", System.currentTimeMillis());
        r.put("topic", topic);
        r.put("seq", p.hasSeq() ? p.getSeq() : null);
        r.put("metrics", p.getMetricsCount());
        r.put("historical", hist);
        r.put("bytes", payload.length);
        recent.addLast(r);
        while (recent.size() > KEEP) recent.removeFirst();
    }

    // ---------------------------------------------------------------- 조회

    public synchronized Map<String, Object> stats() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("site", site);
        m.put("connected", connected);
        m.put("stateOnline", online);
        m.put("autoRebirth", autoRebirth);
        m.put("dataAck", dataAck);
        m.put("backfillKbps", backfillKbps);
        m.put("publishedWhileOffline", publishedWhileOffline);
        m.put("acks", acks.size());
        m.put("distinctPoints", received.size());
        m.put("edges", Json.MAPPER.convertValue(edges, Map.class));
        return m;
    }

    public synchronized List<Map<String, Object>> recent(int limit) {
        List<Map<String, Object>> all = new ArrayList<>(recent);
        return all.subList(Math.max(0, all.size() - limit), all.size());
    }

    public synchronized List<Map<String, Object>> acks() {
        return new ArrayList<>(acks);
    }

    public synchronized Map<String, String> shadowReported() {
        return new LinkedHashMap<>(shadowReported);
    }

    /** 저널 검사기용: 장치|메트릭|ts|횟수|재전송 횟수. */
    public synchronized String receivedLines() {
        StringBuilder sb = new StringBuilder(received.size() * 48);
        received.forEach((k, v) -> sb.append(k).append('|').append(v[0]).append('|').append(v[1]).append('\n'));
        return sb.toString();
    }

    @PreDestroy
    void stop() {
        ackExec.shutdownNow();
        try {
            // 정상 종료에는 Will이 나가지 않으므로 offline을 직접 낸다
            online = false;
            client.publishWith().topic(Topics.Sparkplug.state(Topics.Sparkplug.hostId(site))).qos(MqttQos.AT_LEAST_ONCE).retain(true)
                    .payload(Json.write(new StatePayload(false, System.currentTimeMillis()))).send().get(2, TimeUnit.SECONDS);
            client.disconnect().get(2, TimeUnit.SECONDS);
        } catch (Exception ignored) {
            // 종료 중
        }
    }
}
