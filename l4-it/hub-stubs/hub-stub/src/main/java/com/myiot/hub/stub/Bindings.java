package com.myiot.hub.stub;

import com.myiot.contracts.Yaml;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/** C13(자산·태그 레지스트리) 대신 쓰는 정적 바인딩. 장비 키 → 자산 키, UNS 경로, AAS 참조 (아키텍처 §5). */
@Component
public class Bindings {
    public record Binding(String site, String edgeNodeId, String deviceId, String tag,
                          String assetId, String metricId, String unit, String unsPath, String aasIdShort) {}

    public record File(List<Binding> bindings) {}

    private volatile Map<String, Binding> byDeviceKey = new HashMap<>();
    private volatile Map<String, Binding> byAssetKey = new HashMap<>();
    private volatile String source = "file";

    @Autowired
    public Bindings(StubProperties props) throws Exception {
        this(Files.readString(Path.of(props.bindings())));
        if (props.hubServices() && props.c13Url() != null && !props.c13Url().isBlank()) startC13Refresh(props.c13Url());
    }

    Bindings(String yaml) {
        File f = Yaml.read(yaml, File.class);
        replace(f.bindings() == null ? List.of() : f.bindings(), "file");
    }

    synchronized void replace(List<Binding> list, String from) {
        Map<String, Binding> d = new HashMap<>();
        Map<String, Binding> a = new HashMap<>();
        for (Binding b : list) {
            d.put(deviceKey(b.site(), b.edgeNodeId(), b.deviceId(), b.tag()), b);
            a.put(b.assetId() + "/" + b.metricId(), b);
        }
        byDeviceKey = d;
        byAssetKey = a;
        source = from;
    }

    public String source() { return source; }

    /** C13 GET /api/bindings/export 한 줄 (stub 이 쓰는 필드만). */
    @com.fasterxml.jackson.annotation.JsonIgnoreProperties(ignoreUnknown = true)
    record C13Binding(String site, String edgeNodeId, String deviceId, String sourceMetric, String assetId, String metricId, String unit,
                      String unsPath, String aasIdShort, Long validTo) {}

    /** C13 의 풀어 쓴 바인딩 → stub 바인딩 (지금 유효한 것만). */
    static List<Binding> fromC13(byte[] json, long now) {
        List<Binding> out = new java.util.ArrayList<>();
        for (C13Binding c : com.myiot.contracts.Json.readList(json, C13Binding.class)) {
            if (c.validTo() != null && c.validTo() <= now) continue;
            out.add(new Binding(c.site(), c.edgeNodeId(), c.deviceId(), c.sourceMetric(), c.assetId(), c.metricId(), c.unit(), c.unsPath(),
                    c.aasIdShort()));
        }
        return out;
    }

    /** hub-services 모드: 30초마다 C13 에서 UNS 경로·AAS 참조를 다시 읽는다 (실패하면 지금 표를 유지). */
    private void startC13Refresh(String url) {
        Thread t = new Thread(() -> {
            java.net.http.HttpClient http = java.net.http.HttpClient.newHttpClient();
            while (true) {
                try {
                    var req = java.net.http.HttpRequest.newBuilder(java.net.URI.create(url.replaceAll("/$", "") + "/api/bindings/export"))
                            .timeout(java.time.Duration.ofSeconds(10)).build();
                    var res = http.send(req, java.net.http.HttpResponse.BodyHandlers.ofByteArray());
                    if (res.statusCode() == 200) replace(fromC13(res.body(), System.currentTimeMillis()), "c13");
                } catch (Exception e) {
                    // 다음 주기에 다시
                }
                IngestStub.sleep(30_000);
            }
        }, "stub-c13-bindings");
        t.setDaemon(true);
        t.start();
    }

    static String deviceKey(String site, String edge, String device, String tag) {
        return site + "/" + edge + "/" + device + "/" + tag;
    }

    public Binding find(String site, String edge, String device, String tag) {
        return byDeviceKey.get(deviceKey(site, edge, device, tag));
    }

    public Binding byAsset(String assetId, String metricId) {
        return byAssetKey.get(assetId + "/" + metricId);
    }

    public int size() { return byDeviceKey.size(); }
}
