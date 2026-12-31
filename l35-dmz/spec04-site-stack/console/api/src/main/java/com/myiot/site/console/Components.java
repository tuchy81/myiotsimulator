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

/**
 * 구성요소 상태와 버전 (D1, D2).
 * 버전은 빌드 정보에서 읽는다 (점검 B-18): 콘솔은 자기 jar의 META-INF/build-info.properties(Gradle {@code springBoot.buildInfo()}),
 * 브리지·C20·예외 어댑터는 각자의 {@code /actuator/info} 의 build.version. 읽지 못하면 null(화면은 "-").
 */
@Component
public class Components {
    private final ConsoleProperties props;
    private final EmqxClient emqx;
    private final BridgeClient bridge;
    private final Db db;
    private final BrokerOpsService ops;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
    private final String ownVersion;
    /** info URL → 읽은 버전. 버전은 프로세스가 다시 뜨기 전에는 바뀌지 않으므로 5분 캐시. */
    private final Map<String, Object[]> versions = new java.util.concurrent.ConcurrentHashMap<>();
    static final long VERSION_TTL_MS = 300_000;

    public Components(ConsoleProperties props, EmqxClient emqx, BridgeClient bridge, Db db, BrokerOpsService ops,
                      org.springframework.beans.factory.ObjectProvider<org.springframework.boot.info.BuildProperties> build) {
        org.springframework.boot.info.BuildProperties bp = build.getIfAvailable();
        this.ownVersion = bp == null ? null : bp.getVersion();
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
            out.add(c("bridge", "C07 사이트 브리지", ok ? "UP" : "DOWN", detail, buildVersion(props.bridge().adminUrl() + "/actuator/info")));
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
        out.add(c("console", "사이트 콘솔", "UP", "API", ownVersion));
        return out;
    }

    private Map<String, Object> probe(String name, String label, String url, String detail) {
        try {
            HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(3)).GET().build(), HttpResponse.BodyHandlers.ofString());
            boolean up = r.statusCode() == 200;
            return c(name, label, up ? "UP" : "DOWN", up ? detail : "HTTP " + r.statusCode(), up ? buildVersion(infoUrl(url)) : null);
        } catch (Exception e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            return c(name, label, "DOWN", e.getClass().getSimpleName() + ": " + e.getMessage(), null);
        }
    }

    /** …/actuator/health[/…] → …/actuator/info. 그 꼴이 아니면 null. */
    static String infoUrl(String healthUrl) {
        int i = healthUrl == null ? -1 : healthUrl.indexOf("/actuator/health");
        return i < 0 ? null : healthUrl.substring(0, i) + "/actuator/info";
    }

    /** {"build":{"version":"2.0.0",…}} 에서 버전을 꺼낸다. 없으면 null. */
    static String versionOf(String infoJson) {
        try {
            JsonNode v = com.myiot.contracts.Json.MAPPER.readTree(infoJson).path("build").path("version");
            return v.isTextual() && !v.asText().isBlank() ? v.asText() : null;
        } catch (Exception e) {
            return null;
        }
    }

    /** 구성요소의 /actuator/info 에서 빌드 버전을 읽는다 (5분 캐시). 닿지 않거나 빌드 정보가 없는 옛 이미지면 null. */
    String buildVersion(String infoUrl) {
        if (infoUrl == null) return null;
        long now = System.currentTimeMillis();
        Object[] hit = versions.get(infoUrl);
        if (hit != null && now - (Long) hit[0] < VERSION_TTL_MS) return (String) hit[1];
        String v = null;
        try {
            HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(infoUrl)).timeout(Duration.ofSeconds(2)).GET().build(), HttpResponse.BodyHandlers.ofString());
            if (r.statusCode() == 200) v = versionOf(r.body());
        } catch (Exception e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
        }
        if (v != null) versions.put(infoUrl, new Object[]{now, v}); // 못 읽은 것은 캐시하지 않는다 (다음 조회에서 다시 시도)
        return v;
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
