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

    private final Map<String, Binding> byDeviceKey = new HashMap<>();
    private final Map<String, Binding> byAssetKey = new HashMap<>();

    @Autowired
    public Bindings(StubProperties props) throws Exception {
        this(Files.readString(Path.of(props.bindings())));
    }

    Bindings(String yaml) {
        File f = Yaml.read(yaml, File.class);
        if (f.bindings() != null) for (Binding b : f.bindings()) {
            byDeviceKey.put(deviceKey(b.site(), b.edgeNodeId(), b.deviceId(), b.tag()), b);
            byAssetKey.put(b.assetId() + "/" + b.metricId(), b);
        }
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
