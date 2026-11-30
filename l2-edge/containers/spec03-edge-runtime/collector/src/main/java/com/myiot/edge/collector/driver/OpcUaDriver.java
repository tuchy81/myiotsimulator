package com.myiot.edge.collector.driver;

import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;

import com.myiot.contracts.edgeconfig.EdgeConfig;
import com.myiot.contracts.payload.LocalTagValue;
import com.myiot.contracts.payload.Quality;
import com.myiot.contracts.payload.TagType;
import com.myiot.edge.collector.Values;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import org.eclipse.milo.opcua.sdk.client.OpcUaClient;
import org.eclipse.milo.opcua.sdk.client.api.config.OpcUaClientConfig;
import org.eclipse.milo.opcua.sdk.client.api.subscriptions.UaMonitoredItem;
import org.eclipse.milo.opcua.sdk.client.api.subscriptions.UaSubscription;
import org.eclipse.milo.opcua.stack.client.DiscoveryClient;
import org.eclipse.milo.opcua.stack.core.AttributeId;
import org.eclipse.milo.opcua.stack.core.Identifiers;
import org.eclipse.milo.opcua.stack.core.security.SecurityPolicy;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.QualifiedName;
import org.eclipse.milo.opcua.stack.core.types.enumerated.MonitoringMode;
import org.eclipse.milo.opcua.stack.core.types.enumerated.TimestampsToReturn;
import org.eclipse.milo.opcua.stack.core.types.structured.EndpointDescription;
import org.eclipse.milo.opcua.stack.core.types.structured.MonitoredItemCreateRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.MonitoringParameters;
import org.eclipse.milo.opcua.stack.core.types.structured.ReadValueId;
import org.eclipse.milo.opcua.stack.core.util.EndpointUtil;

/**
 * OPC UA 드라이버 (Eclipse Milo). 구독(MonitoredItem) 방식이고 samplingInterval = scanIntervalMs다 (스펙 00 §3.1).
 * 개발 환경은 보안 정책 None만 쓴다. Basic256Sha256 + 사용자 인증은 통합 시험 단계에서 더한다.
 */
public final class OpcUaDriver implements Driver {
    private static final long LIVENESS_MS = 5000;

    private record Pending(DataValue value, long recvTs) {}

    private final EdgeConfig.Device cfg;
    private final int scanMs;
    private final Map<Integer, Pending> pending = new ConcurrentHashMap<>();
    private OpcUaClient client;
    private long lastLiveness;

    public OpcUaDriver(EdgeConfig.Device cfg, int scanMs) {
        this.cfg = cfg;
        this.scanMs = scanMs;
    }

    @Override
    public void connect() throws Exception {
        if (cfg.security() != null && !cfg.security().equalsIgnoreCase("none")) {
            throw new IllegalArgumentException("OPC UA security '" + cfg.security() + "' is not supported in this build");
        }
        URI uri = URI.create(cfg.endpoint());
        List<EndpointDescription> endpoints = DiscoveryClient.getEndpoints(cfg.endpoint()).get(10, TimeUnit.SECONDS);
        EndpointDescription ep = endpoints.stream()
                .filter(e -> SecurityPolicy.None.getUri().equals(e.getSecurityPolicyUri())).findFirst()
                .orElseThrow(() -> new IllegalStateException("no SecurityPolicy None endpoint at " + cfg.endpoint()));
        // 서버가 돌려주는 주소(자기 호스트 이름)가 아니라 설정한 주소로 붙는다
        ep = EndpointUtil.updateUrl(ep, uri.getHost(), uri.getPort() < 0 ? 4840 : uri.getPort());
        client = OpcUaClient.create(OpcUaClientConfig.builder()
                .setEndpoint(ep)
                .setApplicationName(LocalizedText.english("iiot-collector"))
                .setApplicationUri("urn:iiot:collector:" + cfg.deviceId())
                .setRequestTimeout(uint(5000))
                .build());
        client.connect().get(10, TimeUnit.SECONDS);

        UaSubscription sub = client.getSubscriptionManager().createSubscription(scanMs).get(10, TimeUnit.SECONDS);
        List<MonitoredItemCreateRequest> reqs = new ArrayList<>();
        for (int i = 0; i < cfg.tags().size(); i++) {
            ReadValueId rv = new ReadValueId(NodeId.parse(cfg.tags().get(i).nodeId()), AttributeId.Value.uid(), null, QualifiedName.NULL_VALUE);
            reqs.add(new MonitoredItemCreateRequest(rv, MonitoringMode.Reporting,
                    new MonitoringParameters(uint(i + 1), (double) scanMs, null, uint(1), true)));
        }
        long now = System.currentTimeMillis();
        List<UaMonitoredItem> items = sub.createMonitoredItems(TimestampsToReturn.Both, reqs, (item, idx) -> {
            final int i = idx;
            item.setValueConsumer(v -> pending.put(i, new Pending(v, System.currentTimeMillis())));
        }).get(15, TimeUnit.SECONDS);
        for (int i = 0; i < items.size(); i++) {
            // 만들지 못한 항목(없는 노드 등)은 BAD로 한 번 알린다
            if (items.get(i).getStatusCode().isBad()) pending.put(i, new Pending(new DataValue(items.get(i).getStatusCode()), now));
        }
        lastLiveness = now;
    }

    @Override
    public List<LocalTagValue> collect() throws Exception {
        long now = System.currentTimeMillis();
        if (now - lastLiveness >= LIVENESS_MS) {
            // 구독은 값이 안 바뀌면 조용하므로 세션이 살아 있는지 따로 확인한다. 실패하면 워커가 다시 연결한다
            client.readValue(0, TimestampsToReturn.Neither, Identifiers.Server_ServerStatus_State).get(3, TimeUnit.SECONDS);
            lastLiveness = now;
        }
        List<LocalTagValue> out = new ArrayList<>();
        for (int i = 0; i < cfg.tags().size(); i++) {
            Pending p = pending.remove(i);
            if (p == null) continue;
            EdgeConfig.Tag t = cfg.tags().get(i);
            out.add(toValue(t.tag(), TagType.of(t.type()), p.value(), p.recvTs()));
        }
        return out;
    }

    /** StatusCode 상위 2비트로 품질을 정한다 (스펙 00 §3.1). ts는 PLC 시각이 아니라 엣지 수신 시각이다. */
    public static LocalTagValue toValue(String tag, TagType type, DataValue dv, long recvTs) {
        Quality q = dv.getStatusCode() == null ? Quality.GOOD : Quality.fromOpcUaStatus(dv.getStatusCode().getValue());
        Object raw = dv.getValue() == null ? null : dv.getValue().getValue();
        return Values.of(tag, type, recvTs, raw, q);
    }

    @Override
    public void close() {
        if (client != null) {
            try {
                client.disconnect().get(3, TimeUnit.SECONDS);
            } catch (Exception ignored) {
                // 이미 끊김
            }
            client = null;
        }
        pending.clear();
    }
}
