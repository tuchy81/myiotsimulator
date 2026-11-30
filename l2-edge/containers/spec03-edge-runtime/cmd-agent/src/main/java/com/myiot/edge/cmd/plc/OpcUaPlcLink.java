package com.myiot.edge.cmd.plc;

import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;
import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.ushort;

import com.myiot.contracts.CommandArea;
import com.myiot.contracts.edgeconfig.EdgeConfig;
import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import org.eclipse.milo.opcua.sdk.client.OpcUaClient;
import org.eclipse.milo.opcua.sdk.client.api.config.OpcUaClientConfig;
import org.eclipse.milo.opcua.stack.client.DiscoveryClient;
import org.eclipse.milo.opcua.stack.core.security.SecurityPolicy;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant;
import org.eclipse.milo.opcua.stack.core.types.enumerated.TimestampsToReturn;
import org.eclipse.milo.opcua.stack.core.types.structured.EndpointDescription;
import org.eclipse.milo.opcua.stack.core.util.EndpointUtil;

/**
 * OPC UA 명령 영역: 베이스 노드 아래 같은 이름의 노드 (예: {@code ns=3;s="DB20"."Cmd"."CMD_REQ"}).
 * 서버마다 정수 노드의 타입이 다를 수 있어(UInt16, Int16, Int32 …) 맞지 않으면 다른 타입으로 다시 쓴다.
 */
public final class OpcUaPlcLink implements PlcLink {
    private final EdgeConfig.Device cfg;
    private final Map<CmdField, Integer> intKind = new ConcurrentHashMap<>();
    private OpcUaClient client;

    public OpcUaPlcLink(EdgeConfig.Device cfg) {
        this.cfg = cfg;
    }

    @Override
    public synchronized void connect() throws Exception {
        URI uri = URI.create(cfg.endpoint());
        List<EndpointDescription> endpoints = DiscoveryClient.getEndpoints(cfg.endpoint()).get(5, TimeUnit.SECONDS);
        EndpointDescription ep = endpoints.stream()
                .filter(e -> SecurityPolicy.None.getUri().equals(e.getSecurityPolicyUri())).findFirst()
                .orElseThrow(() -> new IllegalStateException("no SecurityPolicy None endpoint at " + cfg.endpoint()));
        ep = EndpointUtil.updateUrl(ep, uri.getHost(), uri.getPort() < 0 ? 4840 : uri.getPort());
        client = OpcUaClient.create(OpcUaClientConfig.builder().setEndpoint(ep)
                .setApplicationName(LocalizedText.english("iiot-cmd-agent"))
                .setApplicationUri("urn:iiot:cmd:" + cfg.deviceId())
                .setRequestTimeout(uint(2000)).build());
        client.connect().get(5, TimeUnit.SECONDS);
    }

    private NodeId node(CmdField f) {
        return NodeId.parse(CommandArea.node(cfg.command().base(), f.name()));
    }

    private StatusCode write(NodeId id, Object v) throws Exception {
        return client.writeValue(id, new DataValue(new Variant(v), null, null)).get(2, TimeUnit.SECONDS);
    }

    private Object read(NodeId id) throws Exception {
        DataValue dv = client.readValue(0, TimestampsToReturn.Neither, id).get(2, TimeUnit.SECONDS);
        if (dv.getStatusCode() != null && dv.getStatusCode().isBad()) throw new IllegalStateException("read " + id + ": " + dv.getStatusCode());
        return dv.getValue().getValue();
    }

    @Override
    public synchronized void writeU16(CmdField f, int v) throws Exception {
        NodeId id = node(f);
        int start = intKind.getOrDefault(f, 0);
        StatusCode sc = null;
        for (int k = 0; k < 4; k++) {
            int kind = (start + k) % 4;
            Object val = switch (kind) {
                case 0 -> ushort(v & 0xFFFF);
                case 1 -> (short) v;
                case 2 -> v;
                default -> uint(v);
            };
            sc = write(id, val);
            if (sc.isGood()) {
                intKind.put(f, kind);
                return;
            }
        }
        throw new IllegalStateException("write " + id + ": " + sc);
    }

    @Override
    public synchronized void writeReal(CmdField f, float v) throws Exception {
        StatusCode sc = write(node(f), v);
        if (!sc.isGood()) sc = write(node(f), (double) v);
        if (!sc.isGood()) throw new IllegalStateException("write " + node(f) + ": " + sc);
    }

    @Override
    public synchronized void writeBool(CmdField f, boolean v) throws Exception {
        StatusCode sc = write(node(f), v);
        if (sc.isGood()) return;
        writeU16(f, v ? 1 : 0);
    }

    @Override
    public synchronized int readU16(CmdField f) throws Exception {
        return ((Number) read(node(f))).intValue() & 0xFFFF;
    }

    @Override
    public synchronized boolean readBool(CmdField f) throws Exception {
        Object v = read(node(f));
        return v instanceof Boolean b ? b : ((Number) v).intValue() != 0;
    }

    @Override
    public synchronized float readReal(CmdField f) throws Exception {
        return ((Number) read(node(f))).floatValue();
    }

    @Override
    public synchronized double readTag(EdgeConfig.Tag tag) throws Exception {
        Object v = read(NodeId.parse(tag.nodeId()));
        if (v instanceof Boolean b) return b ? 1 : 0;
        return ((Number) v).doubleValue();
    }

    @Override
    public synchronized void close() {
        if (client != null) {
            try {
                client.disconnect().get(2, TimeUnit.SECONDS);
            } catch (Exception ignored) {
                // 이미 끊김
            }
            client = null;
        }
    }
}
