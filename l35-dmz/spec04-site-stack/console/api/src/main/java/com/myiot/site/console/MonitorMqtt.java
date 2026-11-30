package com.myiot.site.console;

import com.fasterxml.jackson.databind.JsonNode;
import com.hivemq.client.mqtt.MqttClient;
import com.hivemq.client.mqtt.MqttClientSslConfig;
import com.hivemq.client.mqtt.MqttGlobalPublishFilter;
import com.hivemq.client.mqtt.datatypes.MqttQos;
import com.hivemq.client.mqtt.mqtt5.Mqtt5AsyncClient;
import com.myiot.contracts.Json;
import com.myiot.contracts.Topics;
import com.myiot.contracts.tls.TlsMaterial;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 브로커 읽기 전용 구독 (스펙 04 §8.1 데이터 원천, §4.2 콘솔 = subscribe 전용).
 * STATE(retain)와 ACL 거부 이벤트만 받는다. ACL 거부는 EMQX 룰 엔진 규칙이 site-console/authz/deny 로 다시 내보낸 것이다.
 * 콘솔은 메트릭 값을 구독하지 않는다(엣지 상태는 브리지 관리 API에서 받는다).
 */
@Component
public class MonitorMqtt {
    private static final Logger log = LoggerFactory.getLogger(MonitorMqtt.class);
    public static final String AUTHZ_TOPIC = "site-console/authz/deny";
    static final String RULE_ID = "site_console_authz_deny";

    private final ConsoleProperties props;
    private final EmqxClient emqx;
    private final AlertService alerts;
    private final Deque<Map<String, Object>> denials = new ArrayDeque<>();
    private volatile Mqtt5AsyncClient client;
    private volatile boolean connected;
    private volatile JsonNode state;
    private volatile boolean ruleInstalled;

    public MonitorMqtt(ConsoleProperties props, EmqxClient emqx, AlertService alerts) {
        this.props = props;
        this.emqx = emqx;
        this.alerts = alerts;
    }

    @PostConstruct
    void start() {
        try {
            MqttClientSslConfig ssl = MqttClientSslConfig.builder()
                    .keyManagerFactory(TlsMaterial.keyManagerFactory(Path.of(props.mqtt().cert()), Path.of(props.mqtt().key())))
                    .trustManagerFactory(TlsMaterial.trustManagerFactory(Path.of(props.mqtt().ca())))
                    .handshakeTimeout(10, TimeUnit.SECONDS).build();
            java.net.URI uri = java.net.URI.create(props.mqtt().url());
            client = MqttClient.builder().useMqttVersion5().identifier(props.consoleId())
                    .serverHost(uri.getHost()).serverPort(uri.getPort() > 0 ? uri.getPort() : 8884).sslConfig(ssl)
                    .automaticReconnect().initialDelay(2, TimeUnit.SECONDS).maxDelay(30, TimeUnit.SECONDS).applyAutomaticReconnect()
                    .addConnectedListener(c -> {
                        connected = true;
                        client.subscribeWith()
                                .addSubscription().topicFilter(Topics.Sparkplug.NAMESPACE + "/STATE/#").qos(MqttQos.AT_LEAST_ONCE).applySubscription()
                                .addSubscription().topicFilter(AUTHZ_TOPIC).qos(MqttQos.AT_MOST_ONCE).applySubscription()
                                .send();
                    })
                    .addDisconnectedListener(c -> connected = false)
                    .buildAsync();
            client.publishes(MqttGlobalPublishFilter.ALL, p -> onMessage(p.getTopic().toString(), p.getPayloadAsBytes()));
            client.connectWith().cleanStart(true).keepAlive(30).send().whenComplete((a, e) -> {
                if (e != null) log.warn("monitor MQTT connect failed ({}), retrying", e.toString());
            });
        } catch (Exception e) {
            log.warn("monitor MQTT not started: {}", e.toString());
        }
    }

    private void onMessage(String topic, byte[] payload) {
        try {
            if (topic.equals(Topics.Sparkplug.state(props.bridgeId()))) {
                state = payload.length == 0 ? null : Json.MAPPER.readTree(payload);
            } else if (topic.equals(AUTHZ_TOPIC)) {
                JsonNode n = Json.MAPPER.readTree(payload);
                String username = n.path("username").asText(null);
                if (props.consoleId().equals(username)) return; // 콘솔 자신의 구독 시도는 빼고 본다
                Map<String, Object> d = new LinkedHashMap<>();
                d.put("ts", n.path("timestamp").asLong(System.currentTimeMillis()));
                d.put("clientId", n.path("clientid").asText(null));
                d.put("username", username);
                d.put("topic", n.path("topic").asText(null));
                d.put("action", n.path("action").asText(null));
                synchronized (denials) {
                    denials.addFirst(d);
                    while (denials.size() > 200) denials.removeLast();
                }
                // 엣지별 ACL 거부 경보 (스펙 04 §4.3, S4-03)
                alerts.raise("WARN", "ACL_DENY", username != null ? username : String.valueOf(d.get("clientId")),
                        "ACL 거부: " + d.get("action") + " " + d.get("topic"));
            }
        } catch (Exception e) {
            log.debug("monitor message ignored: {}", e.toString());
        }
    }

    /** ACL 거부 이벤트를 다시 내보내는 룰 엔진 규칙을 만든다(없을 때만). */
    @Scheduled(fixedDelay = 20000, initialDelay = 3000)
    public void ensureRule() {
        if (ruleInstalled) return;
        try {
            if (emqx.getOrNull("/rules/{id}", RULE_ID) == null) {
                emqx.post("/rules", Map.of(
                        "id", RULE_ID, "enable", true,
                        "description", "site console: republish ACL deny events",
                        "sql", "SELECT clientid, username, topic, action, result, peerhost, timestamp "
                                + "FROM \"$events/client_check_authz_complete\" WHERE result = 'deny'",
                        "actions", List.of(Map.of("function", "republish",
                                "args", Map.of("topic", AUTHZ_TOPIC, "qos", 0, "retain", false, "payload", "${.}",
                                        "mqtt_properties", Map.of(), "user_properties", "")))));
                log.info("EMQX rule {} created", RULE_ID);
            }
            ruleInstalled = true;
        } catch (Exception e) {
            log.debug("EMQX rule {} not installed yet: {}", RULE_ID, e.getMessage());
        }
    }

    public boolean ruleInstalled() { return ruleInstalled; }
    public boolean connected() { return connected; }
    public JsonNode state() { return state; }

    public List<Map<String, Object>> denials() {
        synchronized (denials) {
            return new ArrayList<>(denials);
        }
    }

    @PreDestroy
    void stop() {
        if (client != null) client.disconnect();
    }
}
