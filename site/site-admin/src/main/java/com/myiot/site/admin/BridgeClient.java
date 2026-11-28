package com.myiot.site.admin;

import com.fasterxml.jackson.databind.JsonNode;
import java.net.http.HttpClient;
import java.time.Duration;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

/** 브리지 Admin API 클라이언트 (X-Admin-Token). */
@Component
public class BridgeClient {
    private final RestClient http;

    public BridgeClient(SiteAdminProperties props) {
        JdkClientHttpRequestFactory rf = new JdkClientHttpRequestFactory(HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build());
        rf.setReadTimeout(Duration.ofSeconds(5));
        this.http = RestClient.builder()
                .baseUrl(props.bridgeAdminUrl())
                .requestFactory(rf)
                .defaultHeader("X-Admin-Token", props.bridgeAdminToken())
                .build();
    }

    public JsonNode get(String path, Object... vars) {
        return http.get().uri(path, vars).retrieve().body(JsonNode.class);
    }

    public JsonNode post(String path, Object... vars) {
        return http.post().uri(path, vars).retrieve().body(JsonNode.class);
    }
}
