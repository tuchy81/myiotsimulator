package com.myiot.site.console;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.myiot.contracts.Json;
import java.net.http.HttpClient;
import java.time.Duration;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;
import org.springframework.web.util.DefaultUriBuilderFactory;

/** EMQX REST API v5 클라이언트 (API Key 기본 인증). 관리 API는 내부 전용이다 (스펙 04 §2). */
@Component
public class EmqxClient {
    private final RestClient http;

    public EmqxClient(ConsoleProperties props) {
        DefaultUriBuilderFactory f = new DefaultUriBuilderFactory(props.emqx().apiUrl());
        f.setEncodingMode(DefaultUriBuilderFactory.EncodingMode.VALUES_ONLY);
        JdkClientHttpRequestFactory rf = new JdkClientHttpRequestFactory(HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build());
        rf.setReadTimeout(Duration.ofSeconds(8));
        this.http = RestClient.builder().uriBuilderFactory(f).requestFactory(rf)
                .defaultHeaders(h -> h.setBasicAuth(props.emqx().apiKey(), props.emqx().apiSecret())).build();
    }

    public JsonNode get(String path, Object... vars) {
        return http.get().uri(path, vars).retrieve().body(JsonNode.class);
    }

    public JsonNode getOrNull(String path, Object... vars) {
        try {
            return get(path, vars);
        } catch (HttpClientErrorException.NotFound e) {
            return null;
        }
    }

    public void delete(String path, Object... vars) {
        http.delete().uri(path, vars).retrieve().toBodilessEntity();
    }

    public JsonNode post(String path, Object body, Object... vars) {
        return http.post().uri(path, vars).contentType(MediaType.APPLICATION_JSON).body(body).retrieve().body(JsonNode.class);
    }

    public JsonNode put(String path, Object body, Object... vars) {
        return http.put().uri(path, vars).contentType(MediaType.APPLICATION_JSON).body(body).retrieve().body(JsonNode.class);
    }

    /** aggregate=true 응답이 객체 또는 원소 1개 배열이므로 객체로 맞춘다. */
    public ObjectNode aggregate(String path) {
        JsonNode n = get(path + "?aggregate=true");
        if (n != null && n.isArray()) n = n.size() > 0 ? n.get(0) : Json.MAPPER.createObjectNode();
        return n instanceof ObjectNode o ? o : Json.MAPPER.createObjectNode();
    }
}
