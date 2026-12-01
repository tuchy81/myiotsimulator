package com.myiot.site.console;

import com.fasterxml.jackson.databind.JsonNode;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

/** 구성요소 상태와 버전 (D1, D2). */
@Component
public class Components {
    private final ConsoleProperties props;
    private final EmqxClient emqx;
    private final BridgeClient bridge;
    private final Db db;
    private final BrokerOpsService ops;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();

    public Components(ConsoleProperties props, EmqxClient emqx, BridgeClient bridge, Db db, BrokerOpsService ops) {
        this.props = props;
        this.emqx = emqx;
        this.bridge = bridge;
        this.db = db;
        this.ops = ops;
    }

    public List<Map<String, Object>> status() {
        List<Map<String, Object>> out = new ArrayList<>();
        try {
            JsonNode node = emqx.get("/nodes").get(0);
            String lic;
            try {
                License l = ops.license();
                lic = ", 라이선스 " + (l.expiryAt() == null ? l.editionLabel() : "만료 " + java.time.Instant.ofEpochMilli(l.expiryAt()).toString().substring(0, 10) + " (" + l.daysLeft() + "일 남음)");
            } catch (RuntimeException e) {
                lic = "";
            }
            out.add(c("broker", "C06 사이트 브로커", "UP", "EMQX " + node.path("edition").asText("") + ", 접속 " + node.path("connections").asLong(0) + lic, node.path("version").asText(null)));
        } catch (RuntimeException e) {
            out.add(c("broker", "C06 사이트 브로커", "DOWN", e.getMessage(), null));
        }
        JsonNode st = bridge.statusOrNull();
        if (st == null) out.add(c("bridge", "C07 사이트 브리지", "DOWN", "관리 API에 닿지 않음", null));
        else {
            boolean ok = "RUNNING".equals(st.path("phase").asText()) && st.path("state").path("online").asBoolean();
            String detail = st.path("phase").asText() + (st.path("phaseDetail").isNull() ? "" : " — " + st.path("phaseDetail").asText())
                    + ", STATE " + (st.path("state").path("online").asBoolean() ? "online" : "offline");
            out.add(c("bridge", "C07 사이트 브리지", ok ? "UP" : "DOWN", detail, "1.1.0"));
        }
        out.add(probe("est-proxy", "C20 인증서 등록 프록시", props.est().healthUrl(), "ra.mode=" + props.est().mode()));
        if (props.ext().enabled()) out.add(probe("ext-adapter", "C08 예외 어댑터", props.ext().adminUrl() + "/actuator/health", null));
        else out.add(c("ext-adapter", "C08 예외 어댑터", "UNKNOWN", "ext.enabled=false (설치하지 않음)", null));
        out.add(probe("registry", "Harbor 미러", props.registry().url() + "/v2/", props.registry().refHost()));
        try {
            out.add(c("console-db", "콘솔 DB", "UP", "PostgreSQL", (String) db.row("select current_setting('server_version') as v").get("v")));
        } catch (RuntimeException e) {
            out.add(c("console-db", "콘솔 DB", "DOWN", e.getMessage(), null));
        }
        out.add(c("console", "사이트 콘솔", "UP", "API", "1.1.0"));
        return out;
    }

    private Map<String, Object> probe(String name, String label, String url, String detail) {
        try {
            HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(3)).GET().build(), HttpResponse.BodyHandlers.ofString());
            return c(name, label, r.statusCode() == 200 ? "UP" : "DOWN", r.statusCode() == 200 ? detail : "HTTP " + r.statusCode(), null);
        } catch (Exception e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            return c(name, label, "DOWN", e.getClass().getSimpleName() + ": " + e.getMessage(), null);
        }
    }

    private static Map<String, Object> c(String name, String label, String status, String detail, String version) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", name);
        m.put("label", label);
        m.put("status", status);
        m.put("detail", detail);
        m.put("version", version);
        return m;
    }
}
