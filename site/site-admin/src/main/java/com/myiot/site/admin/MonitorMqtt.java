package com.myiot.site.admin;

import com.hivemq.client.mqtt.MqttClient;
import com.hivemq.client.mqtt.MqttClientSslConfig;
import com.hivemq.client.mqtt.MqttGlobalPublishFilter;
import com.hivemq.client.mqtt.datatypes.MqttQos;
import com.hivemq.client.mqtt.datatypes.MqttTopic;
import com.hivemq.client.mqtt.datatypes.MqttTopicFilter;
import com.hivemq.client.mqtt.mqtt5.Mqtt5AsyncClient;
import com.hivemq.client.mqtt.mqtt5.message.publish.Mqtt5Publish;
import com.fasterxml.jackson.databind.JsonNode;
import com.myiot.contracts.IdRules;
import com.myiot.contracts.Json;
import com.myiot.contracts.Topics;
import com.myiot.contracts.tls.TlsMaterial;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * 사이트 콘솔 모니터 MQTT 클라이언트 (CN = site-admin-{G}, 구독 전용).
 * 항상: Primary Host STATE, ACL 거부 이벤트(site-admin/authz/deny). 필요 시: 메시지 추적 세션(최대 N개).
 */
@Component
public class MonitorMqtt implements SmartLifecycle {
    private static final Logger log = LoggerFactory.getLogger(MonitorMqtt.class);
    public static final String AUTHZ_TOPIC = "site-admin/authz/deny";

    record TraceSession(String id, String filter, MqttTopicFilter tf, SseEmitter emitter) {}

    public static class TooManySessions extends RuntimeException {
        TooManySessions(String m) { super(m); }
    }

    private final SiteAdminProperties props;
    private final SiteEvents events;
    private final ExecutorService inbound = Executors.newSingleThreadExecutor(r -> new Thread(r, "monitor-in"));
    private final List<TraceSession> sessions = new CopyOnWriteArrayList<>();
    private final Map<String, Integer> filterRefs = new ConcurrentHashMap<>();
    private final Deque<Map<String, Object>> denies = new ArrayDeque<>();
    private volatile Mqtt5AsyncClient client;
    private volatile boolean connected;
    private volatile boolean running;
    private volatile Map<String, Object> primaryHostState;

    public MonitorMqtt(SiteAdminProperties props, SiteEvents events) {
        this.props = props;
        this.events = events;
    }

    @Override
    public void start() {
        running = true;
        try {
            MqttClientSslConfig ssl = MqttClientSslConfig.builder()
                    .keyManagerFactory(TlsMaterial.keyManagerFactory(Path.of(props.cert()), Path.of(props.key())))
                    .trustManagerFactory(TlsMaterial.trustManagerFactory(Path.of(props.ca())))
                    .build();
            var uri = java.net.URI.create(props.mqttUrl());
            client = MqttClient.builder().useMqttVersion5()
                    .identifier(props.clientId())
                    .serverHost(uri.getHost()).serverPort(uri.getPort() > 0 ? uri.getPort() : 8883)
                    .sslConfig(ssl)
                    .automaticReconnect().initialDelay(1, TimeUnit.SECONDS).maxDelay(30, TimeUnit.SECONDS).applyAutomaticReconnect()
                    .addConnectedListener(c -> inbound.execute(this::onConnected))
                    .addDisconnectedListener(c -> connected = false)
                    .buildAsync();
            client.publishes(MqttGlobalPublishFilter.ALL, this::onPublish, inbound);
            client.connectWith().cleanStart(true).keepAlive(30).send()
                    .whenComplete((a, e) -> { if (e != null) log.warn("monitor connect failed ({}), retrying", e.toString()); });
        } catch (Exception e) {
            log.error("monitor MQTT client init failed", e);
        }
    }

    private void onConnected() {
        connected = true;
        List<String> filters = new ArrayList<>(List.of("spBv1.0/STATE/#", AUTHZ_TOPIC));
        filters.addAll(filterRefs.keySet());
        for (String f : filters) client.subscribeWith().topicFilter(f).qos(MqttQos.AT_MOST_ONCE).send();
        log.info("monitor connected as {}", props.clientId());
    }

    private void onPublish(Mqtt5Publish p) {
        String topic = p.getTopic().toString();
        byte[] payload = p.getPayloadAsBytes();
        try {
            if (topic.equals(Topics.Sparkplug.state(Topics.Sparkplug.hostId(props.group())))) {
                JsonNode n = Json.MAPPER.readTree(payload);
                Map<String, Object> s = new LinkedHashMap<>();
                s.put("online", n.path("online").asBoolean());
                s.put("timestamp", n.path("timestamp").asLong());
                s.put("receivedAt", System.currentTimeMillis());
                s.put("retained", p.isRetain());
                primaryHostState = s;
            } else if (topic.equals(AUTHZ_TOPIC)) {
                onDeny(Json.MAPPER.readTree(payload));
                return;
            }
        } catch (Exception e) {
            log.debug("monitor parse failed for {}: {}", topic, e.toString());
        }
        if (sessions.isEmpty()) return;
        MqttTopic t = p.getTopic();
        Map<String, Object> item = null;
        for (TraceSession s : sessions) {
            if (!s.tf().matches(t)) continue;
            if (item == null) item = SparkplugJson.traceItem(topic, payload, p.getQos().getCode(), p.isRetain());
            try {
                s.emitter().send(SseEmitter.event().data(item));
            } catch (IOException | IllegalStateException e) {
                close(s);
            }
        }
    }

    private void onDeny(JsonNode n) {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("ts", n.path("timestamp").asLong(System.currentTimeMillis()));
        d.put("clientid", n.path("clientid").asText(null));
        d.put("username", n.path("username").asText(null));
        d.put("topic", n.path("topic").asText(null));
        d.put("action", n.path("action").asText(null));
        d.put("source", n.path("authz_source").asText(null));
        d.put("peerhost", n.path("peerhost").asText(null));
        synchronized (denies) {
            denies.addFirst(d);
            while (denies.size() > 200) denies.removeLast();
        }
        String user = (String) d.get("username");
        events.emit("broker", "AUTHZ_DENY", IdRules.isNodeId(user) ? user : null,
                "ACL deny: " + user + " " + d.get("action") + " " + d.get("topic"), (long) d.get("ts"));
    }

    /** 사이트 범위({G}) 안의 필터만 허용. */
    public void validateFilter(String filter) {
        String g = props.group();
        MqttTopicFilter.of(filter); // 형식 검사 (IllegalArgumentException)
        boolean ok = filter.startsWith("spBv1.0/" + g + "/") || filter.startsWith("iiot/v1/" + g + "/") || filter.startsWith("spBv1.0/STATE/");
        if (!ok) throw new IllegalArgumentException("filter must start with spBv1.0/" + g + "/, iiot/v1/" + g + "/ or spBv1.0/STATE/");
    }

    public SseEmitter openTrace(String filter) {
        validateFilter(filter);
        synchronized (sessions) {
            if (sessions.size() >= props.maxTraceSessions()) {
                throw new TooManySessions("concurrent trace sessions limit (" + props.maxTraceSessions() + ") reached");
            }
            SseEmitter em = new SseEmitter(0L);
            TraceSession s = new TraceSession(UUID.randomUUID().toString(), filter, MqttTopicFilter.of(filter), em);
            sessions.add(s);
            if (filterRefs.merge(filter, 1, Integer::sum) == 1 && connected) {
                client.subscribeWith().topicFilter(filter).qos(MqttQos.AT_MOST_ONCE).send();
            }
            em.onCompletion(() -> close(s));
            em.onTimeout(() -> close(s));
            em.onError(e -> close(s));
            return em;
        }
    }

    private void close(TraceSession s) {
        synchronized (sessions) {
            if (!sessions.remove(s)) return;
            Integer left = filterRefs.merge(s.filter(), -1, Integer::sum);
            if (left != null && left <= 0) {
                filterRefs.remove(s.filter());
                // STATE·ACL 상시 구독과 겹치는 필터는 해제하지 않는다
                if (connected && !s.filter().equals("spBv1.0/STATE/#") && !s.filter().equals(AUTHZ_TOPIC)) {
                    client.unsubscribeWith().topicFilter(s.filter()).send();
                }
            }
        }
    }

    public List<Map<String, Object>> denies(int limit) {
        synchronized (denies) {
            return denies.stream().limit(limit).toList();
        }
    }

    public Map<String, Object> primaryHostState() { return primaryHostState; }
    public boolean isConnected() { return connected; }
    public int traceSessions() { return sessions.size(); }

    @Override
    public void stop() {
        running = false;
        sessions.forEach(s -> s.emitter().complete());
        if (client != null) client.disconnect();
        inbound.shutdown();
    }

    @Override
    public boolean isRunning() { return running; }
}
