package com.myiot.hub.c09;

import com.fasterxml.jackson.core.type.TypeReference;
import com.myiot.contracts.Json;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;

/** C13 GET /api/bindings/export 를 읽는다 (조회는 인증 없이 허용되는 개발 기본값, 필요하면 Basic). */
public class BindingLoader {
    private final String baseUrl;
    private final String basicAuth;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    public BindingLoader(String baseUrl, String user, String password) {
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        this.basicAuth = user == null || user.isBlank() ? null
                : "Basic " + java.util.Base64.getEncoder().encodeToString((user + ":" + password).getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    public List<Binding> load() throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(baseUrl + "/api/bindings/export")).timeout(Duration.ofSeconds(10)).GET();
        if (basicAuth != null) b.header("Authorization", basicAuth);
        HttpResponse<byte[]> r = http.send(b.build(), HttpResponse.BodyHandlers.ofByteArray());
        if (r.statusCode() != 200) throw new IllegalStateException("C13 " + r.statusCode());
        return Json.MAPPER.readValue(r.body(), new TypeReference<List<Binding>>() {});
    }
}
