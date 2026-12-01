package com.myiot.site.console;

import com.fasterxml.jackson.databind.JsonNode;
import com.myiot.contracts.Json;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpClientErrorException;

/**
 * 브로커 운영 조작 (스펙 04 §8.2.1, D5): retained 메시지 조회·삭제, 세션 큐 비우기, 버전·라이선스.
 * 콘솔은 메시지를 발행하지 않는다. 여기의 조작은 모두 EMQX 관리 API의 조회·삭제다.
 */
@Service
public class BrokerOpsService {
    /** retained를 보여 주고 지울 수 있는 범위. 이 밖의 토픽은 조회 목록에 나오지 않고 삭제도 거부한다. */
    public static final List<String> RETAINED_FILTERS = List.of("spBv1.0/STATE/#", "iiot/v1/+/+/shadow/#");
    static final int RETAINED_MAX = 500;
    static final int AUDIT_CONTENT_MAX = 8000;
    static final long CONFIRM_TTL_MS = 120_000;

    record Pending(String token, long count, long expiresAt) {}

    private final ConsoleProperties props;
    private final EmqxClient emqx;
    private final BridgeClient bridge;
    private final SiteConfig site;
    private final Map<String, Pending> pending = new ConcurrentHashMap<>();

    public BrokerOpsService(ConsoleProperties props, EmqxClient emqx, BridgeClient bridge, SiteConfig site) {
        this.props = props;
        this.emqx = emqx;
        this.bridge = bridge;
        this.site = site;
    }

    // ---- retained ----

    /** 구체적인 토픽(와일드카드 없음)이 허용 범위 안인가. */
    public static boolean retainedAllowed(String topic) {
        if (topic == null || topic.isBlank() || topic.contains("#") || topic.contains("+")) return false;
        return RETAINED_FILTERS.stream().anyMatch(f -> matches(f, topic));
    }

    /** MQTT 토픽 필터 매칭 (+ 한 단계, # 나머지 전부. "a/#"은 "a" 자체도 맞는다). */
    static boolean matches(String filter, String topic) {
        String[] f = filter.split("/", -1), t = topic.split("/", -1);
        for (int i = 0; i < f.length; i++) {
            if (f[i].equals("#")) return true;
            if (i >= t.length) return false;
            if (!f[i].equals("+") && !f[i].equals(t[i])) return false;
        }
        return f.length == t.length;
    }

    public List<Map<String, Object>> retained() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (String filter : RETAINED_FILTERS) {
            for (int page = 1; out.size() < RETAINED_MAX; page++) {
                JsonNode r = emqx.get("/mqtt/retainer/messages?topic={f}&page={p}&limit=100", filter, page);
                for (JsonNode m : r.path("data")) {
                    String topic = m.path("topic").asText();
                    if (!retainedAllowed(topic)) continue; // 브로커의 필터 결과를 한 번 더 거른다
                    Map<String, Object> row = retainedOne(topic);
                    if (row != null) out.add(row);
                }
                if (!r.path("meta").path("hasnext").asBoolean(false)) break;
            }
        }
        return out;
    }

    /** 토픽, 크기, 저장 시각, 내용. 내용은 JSON이면 JSON으로, 아니면 글자(글자가 아니면 base64)로. 없으면 null. */
    Map<String, Object> retainedOne(String topic) {
        JsonNode m = emqx.getOrNull("/mqtt/retainer/message/{t}", topic);
        if (m == null) return null;
        byte[] payload = Base64.getDecoder().decode(m.path("payload").asText(""));
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("topic", topic);
        row.put("size", payload.length);
        row.put("storedAt", time(m.path("publish_at")));
        row.put("qos", m.path("qos").asInt());
        row.put("fromClientId", m.path("from_clientid").asText(null));
        Object content;
        String type;
        try {
            String text = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(java.nio.ByteBuffer.wrap(payload)).toString();
            try {
                JsonNode json = Json.MAPPER.readTree(text);
                content = json == null || json.isMissingNode() ? text : json;
                type = json != null && json.isContainerNode() ? "json" : "text";
            } catch (Exception e) {
                content = text;
                type = "text";
            }
        } catch (CharacterCodingException e) {
            content = Base64.getEncoder().encodeToString(payload);
            type = "base64";
        }
        row.put("contentType", type);
        row.put("content", content);
        return row;
    }

    private static Long time(JsonNode n) {
        if (n.isNumber()) return n.asLong();
        try {
            return OffsetDateTime.parse(n.asText()).toInstant().toEpochMilli();
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * retained 삭제 (admin, 사유 필수, 허용 범위만). 지우기 전 내용을 감사 기록에 남긴다.
     * 이 사이트 브리지의 STATE를 지웠으면 브리지에 현재 상태를 다시 발행하게 하고, 다시 생겼는지 확인해 알려 준다.
     */
    public Map<String, Object> deleteRetained(String topic, String reason) {
        AuditService.detail(topic, "retained delete reason=" + reason);
        if (reason == null || reason.isBlank()) throw new IllegalArgumentException("사유를 입력해야 합니다");
        if (!retainedAllowed(topic)) {
            throw new IllegalArgumentException("이 토픽의 retained 메시지는 지울 수 없습니다. 허용 범위: " + String.join(", ", RETAINED_FILTERS));
        }
        Map<String, Object> before = retainedOne(topic);
        if (before == null) throw new ApiErrors.NotFound("retained 메시지가 없습니다: " + topic);
        String content = String.valueOf(before.get("content"));
        if (content.length() > AUDIT_CONTENT_MAX) content = content.substring(0, AUDIT_CONTENT_MAX) + "…(잘림, 전체 " + before.get("size") + "바이트)";
        // 삭제보다 먼저 요청에 붙여 둔다: 삭제가 실패해도 무엇을 지우려 했는지 남는다
        AuditService.detail(topic, "retained delete reason=" + reason + " size=" + before.get("size") + " storedAt=" + before.get("storedAt")
                + " content(" + before.get("contentType") + ")=" + content);
        emqx.delete("/mqtt/retainer/message/{t}", topic);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("deleted", true);
        out.put("topic", topic);
        out.put("before", before);
        if (topic.equals(com.myiot.contracts.Topics.Sparkplug.state(props.bridgeId()))) {
            boolean back = false;
            try {
                bridge.post("/admin/state/republish");
                for (int i = 0; i < 10 && !back; i++) {
                    Thread.sleep(300);
                    back = emqx.getOrNull("/mqtt/retainer/message/{t}", topic) != null;
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (RuntimeException e) {
                out.put("stateMessage", "브리지에 재발행을 요청하지 못했습니다: " + e.getMessage());
            }
            out.put("stateRepublished", back);
        }
        return out;
    }

    // ---- 세션 큐 비우기 ----

    /** 비울 수 있는 세션: 브리지와 예외 어댑터 (어댑터의 가상 엣지 연결 포함). */
    boolean purgeAllowed(String clientId) {
        return clientId != null && (clientId.equals(props.bridgeId()) || clientId.startsWith(props.extAdapterId()));
    }

    /**
     * 세션 큐 비우기 (admin, 사유 필수). 두 번에 걸쳐 한다:
     * 1) confirm 없이 부르면 버려질 건수와 확인 토큰을 돌려준다(아무것도 지우지 않는다), 2) 그 토큰을 confirm으로 다시 보내면 실행한다.
     * EMQX에는 큐만 비우는 API가 없어서 세션을 내보내(kick) 큐와 전달 중인 메시지를 함께 버린다. 클라이언트는 곧 새 세션으로 다시 붙는다.
     * 실행 뒤에는 사이트의 온라인 엣지 전체에 Rebirth를 요청한다 (메시지를 일부러 버렸으므로 브리지의 60초 제한을 받지 않는 force로 보낸다).
     */
    public Map<String, Object> purge(String clientId, String reason, String confirm) {
        AuditService.detail(clientId, "session purge " + (confirm == null ? "preview" : "confirm") + " reason=" + reason);
        if (reason == null || reason.isBlank()) throw new IllegalArgumentException("사유를 입력해야 합니다");
        if (!purgeAllowed(clientId)) throw new IllegalArgumentException("브리지·어댑터 세션만 비울 수 있습니다: " + clientId);
        JsonNode c = emqx.getOrNull("/clients/{id}", clientId);
        if (c == null) throw new ApiErrors.NotFound("세션이 없습니다: " + clientId);
        long queued = c.path("mqueue_len").asLong(0), inflight = c.path("inflight_cnt").asLong(0);
        long now = System.currentTimeMillis();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("clientId", clientId);
        out.put("connected", c.path("connected").asBoolean());
        out.put("queued", queued);
        out.put("inflight", inflight);
        out.put("discard", queued + inflight);
        if (confirm == null || confirm.isBlank()) {
            String token = Tokens.newToken().substring(0, 16);
            pending.put(clientId, new Pending(token, queued + inflight, now + CONFIRM_TTL_MS));
            out.put("executed", false);
            out.put("confirmToken", token);
            out.put("confirmExpiresAt", now + CONFIRM_TTL_MS);
            out.put("message", "메시지 " + (queued + inflight) + "건(큐 " + queued + ", 전달 중 " + inflight + ")이 버려집니다. 엣지는 다시 보내지 않습니다. "
                    + "계속하려면 confirmToken을 confirm으로 다시 보내세요");
            AuditService.detail(clientId, "session purge preview reason=" + reason + " discard=" + (queued + inflight));
            return out;
        }
        Pending p = pending.get(clientId);
        if (p == null || now > p.expiresAt() || !p.token().equals(confirm)) {
            throw new IllegalArgumentException("확인 토큰이 맞지 않거나 시간이 지났습니다. 버려질 건수를 다시 확인하세요");
        }
        pending.remove(clientId);
        long kickedAt = System.currentTimeMillis();
        emqx.delete("/clients/{id}", clientId);
        out.put("executed", true);
        out.put("previewed", p.count());
        // 붙어 있던 브리지 세션을 내보냈으면 다시 붙기를 기다렸다가 보낸다. 끊겨 있던 세션이면 기다리지 않는다
        out.put("rebirth", rebirthAll(clientId.equals(props.bridgeId()) && c.path("connected").asBoolean() ? kickedAt : 0));
        AuditService.detail(clientId, "session purge executed reason=" + reason + " discarded=" + (queued + inflight) + " (queued " + queued
                + ", inflight " + inflight + ") rebirth=" + out.get("rebirth"));
        return out;
    }

    /** 온라인 엣지 전체에 Rebirth. 브리지 세션을 비웠으면 브리지가 다시 붙을 때까지(최대 20초) 기다린 뒤 보낸다. */
    private Map<String, Object> rebirthAll(long bridgeKickedAt) {
        List<String> requested = new ArrayList<>(), skipped = new ArrayList<>();
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            if (bridgeKickedAt > 0) {
                boolean back = false;
                for (int i = 0; i < 40 && !back; i++) {
                    Thread.sleep(500);
                    JsonNode st = bridge.statusOrNull();
                    back = st != null && st.path("mqtt").path("connected").asBoolean() && st.path("mqtt").path("connectedAt").asLong(0) >= bridgeKickedAt;
                }
                out.put("bridgeReconnected", back);
            }
            for (JsonNode e : bridge.get("/admin/edges")) {
                if (!e.path("online").asBoolean()) continue;
                String edge = e.path("edgeNodeId").asText();
                JsonNode r = bridge.post("/admin/edges/{e}/rebirth?force=true", edge);
                (r != null && r.path("requested").asBoolean() ? requested : skipped).add(edge);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException e) {
            out.put("error", "브리지에 Rebirth를 요청하지 못했습니다 (브리지가 다시 뜨면 BIRTH 없이 온 메시지를 보고 스스로 Rebirth를 요청합니다): " + e.getMessage());
        }
        out.put("requested", requested);
        out.put("skipped", skipped);
        return out;
    }

    // ---- 버전·라이선스 ----

    public License license() {
        JsonNode node = emqx.get("/nodes").get(0);
        JsonNode lic;
        try {
            lic = emqx.getOrNull("/license");
        } catch (RuntimeException e) {
            lic = null; // 오픈소스판은 이 경로가 없다(404). 본문이 JSON이 아닐 때도 여기로 온다
        }
        long connections = emqx.aggregate("/stats").path("live_connections.count").asLong(node.path("live_connections").asLong(0));
        Map<String, String> v = site.values();
        return License.of(node.path("version").asText(null), node.path("edition").asText(null), lic,
                v.get("broker.licenseOverride.expiresAt"), v.get("broker.licenseOverride.maxConnections"), connections, System.currentTimeMillis());
    }
}
