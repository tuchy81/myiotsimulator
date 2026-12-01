package com.myiot.site.console;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.hivemq.client.mqtt.MqttClient;
import com.hivemq.client.mqtt.MqttClientSslConfig;
import com.hivemq.client.mqtt.mqtt5.Mqtt5BlockingClient;
import com.myiot.contracts.Json;
import com.myiot.contracts.tls.TlsMaterial;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpClientErrorException;

/**
 * 설정 어긋남 검사 (스펙 04 §4.4). 원본(site.yaml로 채운 템플릿, {@link SiteConfig#expected()})과 브로커의 실제 설정을 비교한다.
 * 5분마다(console.drift-interval-ms) 돌고, 차이가 1건 이상이면 경보 CONFIG_DRIFT를 올린다 (§4.3).
 * <p>
 * 실제 설정을 읽는 길 (EMQX 5.8.3에서 확인):
 * <ul>
 * <li>리스너: GET /listeners, /listeners/{id}
 * <li>ACL·권한 설정: GET /authorization/sources, /authorization/settings
 * <li>전역 mqtt: GET /configs?key=mqtt (HOCON 글자)
 * <li>zone: REST로는 읽을 수 없다(쓰기 PUT /configs?mode=merge 만 된다). 그래서 콘솔 인증서로 그 zone의 리스너에 잠깐 접속해
 *     새 세션이 실제로 받은 값(mqueue_max, inflight_max, client_attrs)을 GET /clients/{id} 로 읽는다. 발행·구독은 하지 않는다.
 *     이 방법으로 보이는 것은 세션 큐 길이, inflight, 클라이언트 속성 이름뿐이고, ext zone과 "누가 더한 zone"은 보이지 않는다.
 * </ul>
 * 되돌리기·삭제·재적용은 모두 같은 원본에서 값을 꺼내 넣는다.
 */
@Service
public class DriftService {
    private static final Logger log = LoggerFactory.getLogger(DriftService.class);
    private static final List<String> LISTENER_READ_ONLY = List.of("current_connections", "running", "status", "node_status", "number");
    static final String ATTRS = "mqtt.client_attrs_init.set_as_attr";

    public record Result(long checkedAt, List<Drift.Item> items, List<String> notes) {}

    private final ConsoleProperties props;
    private final EmqxClient emqx;
    private final SiteConfig site;
    private final AlertService alerts;
    private final long intervalMs;
    private volatile Result last;
    private volatile long lastScheduledAt;
    private volatile String lastError;

    public DriftService(ConsoleProperties props, EmqxClient emqx, SiteConfig site, AlertService alerts,
                        @Value("${console.drift-interval-ms:300000}") long intervalMs) {
        this.props = props;
        this.emqx = emqx;
        this.site = site;
        this.alerts = alerts;
        this.intervalMs = intervalMs;
    }

    /** 주기 검사와 경보 (§4.3 "설정 어긋남 1건 이상"). 긴급 변경을 되돌리거나 원본에 반영할 때까지 검사 때마다 경보가 다시 오른다 (§4.5). */
    @Scheduled(fixedDelayString = "${console.drift-interval-ms:300000}", initialDelayString = "${console.drift-initial-delay-ms:45000}")
    void scheduled() {
        try {
            Result r = check();
            lastScheduledAt = r.checkedAt();
            lastError = null;
            if (!r.items().isEmpty()) {
                String head = String.join(", ", r.items().stream().limit(3).map(Drift.Item::path).toList());
                alerts.raise("WARN", "CONFIG_DRIFT", "broker", "설정 어긋남 " + r.items().size() + "건: " + head + (r.items().size() > 3 ? " 외" : ""));
            }
        } catch (RuntimeException e) {
            lastError = e.toString();
            log.warn("drift check failed: {}", e.toString());
        }
    }

    public Map<String, Object> view(Result r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("source", site.path());
        m.put("checkedAt", r.checkedAt());
        m.put("intervalMs", intervalMs);
        m.put("lastScheduledAt", lastScheduledAt == 0 ? null : lastScheduledAt);
        m.put("lastError", lastError);
        m.put("count", r.items().size());
        m.put("items", r.items());
        m.put("notes", r.notes());
        return m;
    }

    /**
     * 화면 폴링용: 검사 주기 안에 검사한 결과가 있으면 그것을 쓴다 (검사마다 확인용 접속이 생기므로 화면을 열어 둔다고 더 자주 검사하지 않는다).
     * refresh면 지금 다시 검사한다. 되돌리기·재적용·한도 변경 뒤에는 늘 새 결과가 들어 있다.
     */
    public Result current(boolean refresh) {
        Result r = last;
        if (!refresh && r != null && System.currentTimeMillis() - r.checkedAt() < intervalMs) return r;
        return check();
    }

    // ---- 비교 ----

    public synchronized Result check() {
        Map<String, Object> exp = site.expected();
        List<Drift.Item> items = new ArrayList<>();
        List<String> notes = new ArrayList<>();
        listeners(exp, items);
        zones(exp, items, notes);
        items.addAll(Drift.compare("mqtt", "mqtt", Hocon.flatten(Hocon.mapAt(exp, "mqtt")),
                Hocon.flatten(Hocon.mapAt(Hocon.parse(emqx.getText("/configs?key=mqtt")), "mqtt")), Set.of()));
        authorization(exp, items);
        Result r = new Result(System.currentTimeMillis(), List.copyOf(items), List.copyOf(notes));
        last = r;
        return r;
    }

    private static Map<String, Map<String, Object>> expectedListeners(Map<String, Object> exp) {
        Map<String, Map<String, Object>> out = new LinkedHashMap<>();
        Hocon.mapAt(exp, "listeners").forEach((type, byName) -> {
            if (byName instanceof Map<?, ?> names) names.forEach((name, conf) -> {
                if (conf instanceof Map<?, ?>) out.put(type + ":" + name, Hocon.mapAt(exp, "listeners", type, String.valueOf(name)));
            });
        });
        return out;
    }

    private void listeners(Map<String, Object> exp, List<Drift.Item> items) {
        Map<String, Map<String, Object>> expected = expectedListeners(exp);
        Map<String, JsonNode> actual = new LinkedHashMap<>();
        for (JsonNode l : emqx.get("/listeners")) actual.put(l.path("id").asText(), l);
        expected.forEach((id, conf) -> {
            boolean wanted = !Boolean.FALSE.equals(conf.get("enable"));
            JsonNode full = actual.containsKey(id) ? emqx.getOrNull("/listeners/{id}", id) : null;
            if (full == null) {
                if (wanted) items.add(Drift.missing("listener", "listener:" + id, "listeners." + id, "bind " + conf.get("bind") + ", zone " + conf.get("zone"), "리스너가 없음"));
                return;
            }
            items.addAll(Drift.compare("listener", id, Hocon.flatten(conf), Hocon.flatten(Json.MAPPER.convertValue(full, Object.class)), Set.of()));
        });
        actual.forEach((id, l) -> {
            if (!expected.containsKey(id)) {
                items.add(Drift.extra("listener", "listener:" + id, "listeners." + id,
                        "bind " + l.path("bind").asText() + (l.path("enable").asBoolean(true) ? "" : " (꺼져 있음)"), "원본에 없는 리스너"));
            }
        });
    }

    /** zone마다 원본에 적힌 값 가운데 세션으로 확인할 수 있는 것만 본다. */
    private void zones(Map<String, Object> exp, List<Drift.Item> items, List<String> notes) {
        for (String zone : Hocon.mapAt(exp, "zones").keySet()) {
            String url = zone.equals("edge") ? props.mqtt().edgeUrl() : zone.equals("bridge") ? props.mqtt().url() : null;
            Map<String, String> e = zoneObservable(Hocon.mapAt(exp, "zones", zone));
            if (url == null) {
                notes.add("zone " + zone + ": 콘솔 인증서로 붙을 리스너가 없어 실제 값을 읽지 못합니다 (비교하지 않음)");
                continue;
            }
            if (e.isEmpty()) continue;
            try {
                JsonNode c = probe(zone, url);
                Map<String, String> a = new LinkedHashMap<>();
                a.put("mqtt.max_mqueue_len", c.path("mqueue_max").asText());
                a.put("mqtt.max_inflight", c.path("inflight_max").asText());
                Set<String> names = new TreeSet<>();
                c.path("client_attrs").fieldNames().forEachRemaining(names::add);
                a.put(ATTRS, "[" + String.join(", ", names) + "]");
                items.addAll(Drift.compare("zone", zone, e, a, Set.of()));
            } catch (Exception ex) {
                notes.add("zone " + zone + ": 확인용 접속 실패 — " + ex);
            }
        }
        // 이미 떠 있는 브리지 세션은 만들어질 때의 큐 길이를 그대로 쓴다. 차이가 아니라 참고로만 알린다.
        try {
            Object want = Hocon.at(exp, "zones", "bridge", "mqtt", "max_mqueue_len");
            JsonNode b = emqx.getOrNull("/clients/{id}", props.bridgeId());
            if (want != null && b != null && !Drift.same("", String.valueOf(want), b.path("mqueue_max").asText())) {
                notes.add("브리지 세션(" + props.bridgeId() + ")의 큐 한도는 " + b.path("mqueue_max").asText() + " 입니다 (원본 " + want
                        + "). 세션이 만들어질 때 값이며, 브리지가 새 세션으로 붙으면 원본 값이 됩니다");
            }
        } catch (RuntimeException ignored) {
            // 참고 정보일 뿐
        }
    }

    static Map<String, String> zoneObservable(Map<String, Object> zoneConf) {
        Map<String, String> e = new LinkedHashMap<>();
        Object q = Hocon.at(zoneConf, "mqtt", "max_mqueue_len");
        Object inflight = Hocon.at(zoneConf, "mqtt", "max_inflight");
        if (q != null) e.put("mqtt.max_mqueue_len", String.valueOf(q));
        if (inflight != null) e.put("mqtt.max_inflight", String.valueOf(inflight));
        if (Hocon.at(zoneConf, "mqtt", "client_attrs_init") instanceof List<?> l) {
            Set<String> names = new TreeSet<>();
            for (Object o : l) if (o instanceof Map<?, ?> m && m.get("set_as_attr") != null) names.add(String.valueOf(m.get("set_as_attr")));
            e.put(ATTRS, "[" + String.join(", ", names) + "]");
        }
        return e;
    }

    /** 콘솔 인증서로 잠깐 접속해 새 세션이 받은 값을 읽는다. 발행·구독 없음, 세션은 남기지 않는다. */
    private JsonNode probe(String zone, String url) throws Exception {
        String id = props.consoleId() + "-cfgcheck-" + zone;
        java.net.URI uri = java.net.URI.create(url);
        MqttClientSslConfig ssl = MqttClientSslConfig.builder()
                .keyManagerFactory(TlsMaterial.keyManagerFactory(Path.of(props.mqtt().cert()), Path.of(props.mqtt().key())))
                .trustManagerFactory(TlsMaterial.trustManagerFactory(Path.of(props.mqtt().ca())))
                .handshakeTimeout(8, TimeUnit.SECONDS).build();
        Mqtt5BlockingClient c = MqttClient.builder().useMqttVersion5().identifier(id)
                .serverHost(uri.getHost()).serverPort(uri.getPort() > 0 ? uri.getPort() : 8884).sslConfig(ssl).buildBlocking();
        c.connectWith().cleanStart(true).sessionExpiryInterval(0).keepAlive(30).send();
        try {
            for (int i = 0; i < 10; i++) {
                JsonNode n = emqx.getOrNull("/clients/{id}", id);
                if (n != null) return n;
                Thread.sleep(200);
            }
            throw new IllegalStateException("확인용 세션이 브로커 목록에 보이지 않습니다");
        } finally {
            try {
                c.disconnect();
            } catch (RuntimeException ignored) {
                // 이미 끊김
            }
        }
    }

    private void authorization(Map<String, Object> exp, List<Drift.Item> items) {
        Map<String, Object> authz = new LinkedHashMap<>(Hocon.mapAt(exp, "authorization"));
        Object sources = authz.remove("sources");
        JsonNode settings = emqx.get("/authorization/settings");
        items.addAll(Drift.compare("authz", "settings", Hocon.flatten(authz), Hocon.flatten(Json.MAPPER.convertValue(settings, Object.class)), Set.of()));
        Set<String> wantTypes = new LinkedHashSet<>();
        if (sources instanceof List<?> l) for (Object o : l) if (o instanceof Map<?, ?> m) wantTypes.add(String.valueOf(m.get("type")));
        Set<String> seen = new LinkedHashSet<>();
        for (JsonNode s : emqx.get("/authorization/sources").path("sources")) {
            String type = s.path("type").asText();
            seen.add(type);
            if (!wantTypes.contains(type)) {
                items.add(Drift.extra("authz", "authz:source:" + type, "authorization.sources[" + type + "]",
                        s.path("enable").asBoolean(true) ? "켜져 있음" : "꺼져 있음", "원본에 없는 권한 소스 (그 안의 규칙이 ACL보다 먼저 맞을 수 있다)"));
            } else if (type.equals("file")) {
                if (!s.path("enable").asBoolean(true)) items.add(Drift.value("authz", "authz:file:enable", "authorization.sources[file].enable", "true", "false", null));
                items.addAll(Drift.aclDiff(site.acl(), s.path("rules").asText("")));
            }
        }
        for (String t : wantTypes) {
            if (!seen.contains(t)) items.add(Drift.missing("authz", "authz:source:" + t, "authorization.sources[" + t + "]", "ACL 파일 소스", "권한 소스가 없음"));
        }
    }

    // ---- 되돌리기 ----

    /** 원본 쪽 경로 (예: listeners.ssl.edge.messages_rate). 한도 변경이 어느 항목을 건드리는지 찾을 때 쓴다. */
    static String sourcePath(Drift.Item it) {
        String[] p = it.id().split(":");
        return switch (it.area()) {
            case "listener" -> "listeners." + p[1] + "." + p[2] + (p.length > 3 ? "." + p[3] : "");
            case "zone" -> "zones." + p[1] + "." + (p[2].equals(ATTRS) ? "mqtt.client_attrs_init" : p[2]);
            case "mqtt" -> "mqtt." + p[2];
            default -> it.id();
        };
    }

    /**
     * 차이를 원본대로 맞춘다: VALUE는 원본 값으로, EXTRA는 삭제, MISSING은 재적용. ids가 null이면 전부.
     * @return 항목별 결과(before = 되돌리기 전 실제 값, after = 원본 값)와 다시 검사한 차이
     */
    public synchronized Map<String, Object> revert(Collection<String> ids) {
        Result before = check();
        Map<String, Object> exp = site.expected();
        List<Drift.Item> targets = before.items().stream().filter(i -> ids == null || ids.contains(i.id())).toList();
        Map<String, String> errors = new LinkedHashMap<>();
        // ACL과 파일 소스는 한 번에 원본 ACL로 덮는다
        List<Drift.Item> acl = targets.stream().filter(i -> i.area().equals("acl") || i.id().equals("authz:source:file") || i.id().equals("authz:file:enable")).toList();
        if (!acl.isEmpty()) run(acl, errors, this::applyAcl);
        for (Drift.Item i : targets) {
            if (acl.contains(i)) continue;
            String[] p = i.id().split(":");
            switch (i.area()) {
                case "authz" -> {
                    if (p[1].equals("source")) run(List.of(i), errors, () -> emqx.delete("/authorization/sources/{t}", p[2]));
                    else run(List.of(i), errors, () -> {
                        ObjectNode cur = (ObjectNode) emqx.get("/authorization/settings");
                        Map<String, Object> want = new LinkedHashMap<>(Hocon.mapAt(exp, "authorization"));
                        want.remove("sources");
                        merge(cur, Json.MAPPER.valueToTree(want));
                        emqx.put("/authorization/settings", cur);
                    });
                }
                case "mqtt" -> run(List.of(i), errors, () -> emqx.putText("/configs?mode=merge",
                        "mqtt." + p[2] + " = " + Hocon.write(Hocon.at(exp, ("mqtt." + p[2]).split("\\."))) + "\n"));
                case "zone" -> run(List.of(i), errors, () -> {
                    String path = p[2].equals(ATTRS) ? "mqtt.client_attrs_init" : p[2];
                    Object v = Hocon.at(exp, ("zones." + p[1] + "." + path).split("\\."));
                    emqx.putText("/configs?mode=merge", "zones." + p[1] + "." + path + " = " + Hocon.write(v) + "\n");
                });
                case "listener" -> {
                    String id = p[1] + ":" + p[2];
                    Map<String, Object> conf = Hocon.mapAt(exp, "listeners", p[1], p[2]);
                    if (i.kind().equals(Drift.EXTRA)) run(List.of(i), errors, () -> emqx.delete("/listeners/{id}", id));
                    else if (i.kind().equals(Drift.MISSING) && p.length == 3) run(List.of(i), errors, () -> {
                        ObjectNode body = Json.MAPPER.valueToTree(conf);
                        body.put("type", p[1]);
                        body.put("name", p[2]);
                        emqx.post("/listeners", body);
                    });
                    else run(List.of(i), errors, () -> {
                        ObjectNode cur = (ObjectNode) emqx.get("/listeners/{id}", id);
                        LISTENER_READ_ONLY.forEach(cur::remove);
                        String[] leaf = p[3].split("\\.");
                        ObjectNode at = cur;
                        Object want = conf;
                        for (int k = 0; k < leaf.length - 1; k++) {
                            at = at.withObject("/" + leaf[k]);
                            want = want instanceof Map<?, ?> m ? m.get(leaf[k]) : null;
                        }
                        want = want instanceof Map<?, ?> m ? m.get(leaf[leaf.length - 1]) : null;
                        at.set(leaf[leaf.length - 1], Json.MAPPER.valueToTree(want));
                        emqx.put("/listeners/{id}", cur, id);
                    });
                }
                default -> errors.put(i.id(), "되돌릴 수 없는 항목");
            }
        }
        Result after = check();
        Set<String> still = new LinkedHashSet<>();
        after.items().forEach(i -> still.add(i.id()));
        List<Map<String, Object>> results = new ArrayList<>();
        for (Drift.Item i : targets) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", i.id());
            m.put("path", i.path());
            m.put("action", i.action());
            m.put("before", i.actual());
            m.put("after", i.expected());
            m.put("ok", !errors.containsKey(i.id()) && !still.contains(i.id()));
            m.put("message", errors.containsKey(i.id()) ? errors.get(i.id()) : still.contains(i.id()) ? "적용했지만 차이가 남아 있습니다" : null);
            results.add(m);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("requested", ids == null ? "all" : ids);
        out.put("reverted", results);
        if (ids != null) out.put("unknown", ids.stream().filter(x -> targets.stream().noneMatch(t -> t.id().equals(x))).toList());
        out.put("diff", view(after));
        return out;
    }

    /** 원본 ACL을 파일 소스에 넣는다 (소스가 없으면 만든다). "설정 재적용"과 같은 동작이다. */
    public void applyAcl() {
        Map<String, Object> body = Map.of("type", "file", "enable", true, "rules", site.acl());
        try {
            emqx.put("/authorization/sources/file", body);
        } catch (HttpClientErrorException.NotFound e) {
            emqx.post("/authorization/sources", body);
        }
    }

    private static void run(List<Drift.Item> items, Map<String, String> errors, Runnable r) {
        try {
            r.run();
        } catch (RuntimeException e) {
            String msg = e instanceof org.springframework.web.client.RestClientResponseException h
                    ? "EMQX " + h.getStatusCode().value() + ": " + cut(h.getResponseBodyAsString()) : String.valueOf(e.getMessage());
            items.forEach(i -> errors.put(i.id(), msg));
        }
    }

    private static String cut(String s) {
        return s == null ? "" : s.length() > 300 ? s.substring(0, 300) + "…" : s;
    }

    private static void merge(ObjectNode into, JsonNode from) {
        from.fields().forEachRemaining(e -> {
            if (e.getValue().isObject() && into.get(e.getKey()) instanceof ObjectNode child) merge(child, e.getValue());
            else into.set(e.getKey(), e.getValue());
        });
    }
}
