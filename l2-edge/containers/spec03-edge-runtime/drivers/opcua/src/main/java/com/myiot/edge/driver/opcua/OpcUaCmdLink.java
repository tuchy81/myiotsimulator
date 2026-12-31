package com.myiot.edge.driver.opcua;

import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;
import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.ushort;

import com.myiot.edge.driver.cmdarea.CmdField;
import com.myiot.edge.driver.cmdarea.CmdLink;
import com.myiot.edge.spi.DriverException;
import java.util.EnumMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.eclipse.milo.opcua.sdk.client.OpcUaClient;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant;
import org.eclipse.milo.opcua.stack.core.types.enumerated.TimestampsToReturn;

/**
 * OPC UA 명령 영역 (C04 cmd-agent의 OpcUaPlcLink를 옮김): 베이스 노드 아래 같은 이름의 노드 ({@code base."CMD_REQ"}).
 * 정수 노드 타입이 서버마다 달라(UInt16, Int16, Int32, UInt32) 맞지 않으면 다른 타입으로 다시 쓴다.
 */
final class OpcUaCmdLink implements CmdLink {
    private final String base;
    private final Map<CmdField, Integer> intKind = new EnumMap<>(CmdField.class);
    private OpcUaClient client;

    private OpcUaCmdLink(String base, OpcUaClient client) {
        this.base = base;
        this.client = client;
    }

    static OpcUaCmdLink open(String endpoint, String base, String deviceId) throws DriverException {
        if (base == null || base.isBlank()) throw new DriverException("config", "command.base missing");
        return new OpcUaCmdLink(base, OpcUaConnect.connect(endpoint, "iiot-driver-opcua-cmd", "urn:iiot:driver:opcua:cmd:" + deviceId, 2000));
    }

    private NodeId node(CmdField f) {
        return NodeId.parse(base + ".\"" + f.name() + "\"");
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
        if (write(node(f), v).isGood()) return;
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
    public synchronized void close() {
        OpcUaConnect.disconnect(client);
        client = null;
    }
}
