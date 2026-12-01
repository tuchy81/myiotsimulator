package com.myiot.site.console;

import com.fasterxml.jackson.databind.JsonNode;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

/** 브리지 관리 API(스펙 04 §5.3)와 어댑터 관리 API 클라이언트. 엣지의 헬스·저널 상태는 여기서 받는다(콘솔은 해석하지 않는다). */
@Component
public class BridgeClient {
    private final RestClient bridge;
    private final RestClient ext;
    private volatile long edgesAt;
    private volatile Map<String, JsonNode> edges = Map.of();

    public BridgeClient(ConsoleProperties props) {
        JdkClientHttpRequestFactory rf = new JdkClientHttpRequestFactory(HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build());
        rf.setReadTimeout(Duration.ofSeconds(5));
        this.bridge = RestClient.builder().baseUrl(props.bridge().adminUrl()).requestFactory(rf)
                .defaultHeader("X-Admin-Token", props.bridge().adminToken()).build();
        this.ext = RestClient.builder().baseUrl(props.ext().adminUrl()).requestFactory(rf).build();
    }

    public JsonNode get(String path, Object... vars) {
        return bridge.get().uri(path, vars).retrieve().body(JsonNode.class);
    }

    public JsonNode post(String path, Object... vars) {
        return bridge.post().uri(path, vars).retrieve()
                .onStatus(s -> s.value() == 409, (req, res) -> { })
                .body(JsonNode.class);
    }

    /** 상태 코드와 본문을 그대로 돌려준다 (4xx도 예외로 바꾸지 않는다). 추적의 "6번째 엣지 거부(409)"를 그대로 전하려고 쓴다. */
    public org.springframework.http.ResponseEntity<JsonNode> exchange(org.springframework.http.HttpMethod method, String path, Object... vars) {
        return bridge.method(method).uri(path, vars).retrieve()
                .onStatus(s -> s.is4xxClientError(), (req, res) -> { })
                .toEntity(JsonNode.class);
    }

    public JsonNode statusOrNull() {
        try {
            return get("/admin/status");
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** 엣지 ID → 브리지가 본 상태. 2초 캐시. 브리지에 닿지 않으면 빈 맵. */
    public Map<String, JsonNode> edges() {
        long now = System.currentTimeMillis();
        if (now - edgesAt < 2000) return edges;
        Map<String, JsonNode> m = new LinkedHashMap<>();
        try {
            for (JsonNode n : get("/admin/edges")) m.put(n.path("edgeNodeId").asText(), n);
        } catch (RuntimeException e) {
            // 브리지 불통: 빈 값으로 화면을 그린다
        }
        edges = m;
        edgesAt = now;
        return m;
    }

    public JsonNode edgeOrNull(String edge) {
        try {
            return get("/admin/edges/{e}", edge);
        } catch (RuntimeException e) {
            return null;
        }
    }

    public JsonNode extStatusOrNull() {
        try {
            return ext.get().uri("/admin/status").retrieve().body(JsonNode.class);
        } catch (RuntimeException e) {
            return null;
        }
    }
}
