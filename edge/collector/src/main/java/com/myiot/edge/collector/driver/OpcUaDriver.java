package com.myiot.edge.collector.driver;

import com.myiot.contracts.payload.LocalTagValue;
import com.myiot.contracts.payload.Quality;
import com.myiot.edge.collector.CollectorConfig.DeviceConfig;
import com.myiot.edge.collector.CollectorConfig.TagConfig;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.eclipse.milo.opcua.sdk.client.OpcUaClient;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.enumerated.TimestampsToReturn;

/**
 * OPC UA 드라이버 (Eclipse Milo). MVP는 samplingMs 주기 폴링 읽기(Read 서비스)다. 구독(MonitoredItem)은 2차.
 * 보안 정책 None만 지원한다(security: none).
 */
public class OpcUaDriver implements ProtocolDriver {
    private OpcUaClient client;
    private volatile boolean connected;

    @Override
    public String protocol() {
        return "opcua";
    }

    @Override
    public void connect(DeviceConfig cfg) throws Exception {
        if (cfg.security() != null && !cfg.security().equalsIgnoreCase("none")) {
            throw new IllegalArgumentException("OPC UA security '" + cfg.security() + "' not supported in MVP");
        }
        client = OpcUaClient.create(cfg.endpoint());
        client.connect().get(10, TimeUnit.SECONDS);
        connected = true;
    }

    @Override
    public List<LocalTagValue> read(List<TagConfig> tags) throws Exception {
        List<NodeId> ids = new ArrayList<>();
        for (TagConfig t : tags) ids.add(NodeId.parse(t.nodeId()));
        List<DataValue> values;
        try {
            values = client.readValues(0.0, TimestampsToReturn.Both, ids).get(5, TimeUnit.SECONDS);
        } catch (Exception e) {
            connected = false;
            throw e;
        }
        long now = System.currentTimeMillis();
        List<LocalTagValue> out = new ArrayList<>(tags.size());
        for (int i = 0; i < tags.size(); i++) {
            TagConfig t = tags.get(i);
            DataValue dv = values.get(i);
            StatusCode sc = dv.getStatusCode();
            Quality q = sc == null || sc.isGood() ? Quality.GOOD : sc.isUncertain() ? Quality.UNCERTAIN : Quality.BAD;
            Object raw = dv.getValue() == null ? null : dv.getValue().getValue();
            long ts = dv.getSourceTime() != null ? dv.getSourceTime().getJavaTime() : now;
            if (ts <= 0) ts = now;
            out.add(new LocalTagValue(t.name(), ts, q == Quality.BAD ? null : ProtocolDriver.normalize(t, raw), raw == null ? Quality.BAD : q));
        }
        return out;
    }

    @Override
    public boolean isConnected() {
        return client != null && connected;
    }

    @Override
    public void close() {
        connected = false;
        if (client != null) {
            try {
                client.disconnect().get(3, TimeUnit.SECONDS);
            } catch (Exception ignored) {
                // 이미 끊김
            }
            client = null;
        }
    }
}
