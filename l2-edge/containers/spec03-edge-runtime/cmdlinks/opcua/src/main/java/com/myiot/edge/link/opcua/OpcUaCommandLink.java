package com.myiot.edge.link.opcua;

import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;
import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.ushort;

import com.myiot.edge.cmdlink.CommandField;
import com.myiot.edge.cmdlink.CommandLink;
import com.myiot.edge.cmdlink.LinkContext;
import com.myiot.edge.cmdlink.LinkException;
import com.myiot.edge.cmdlink.LinkHealth;
import java.net.ConnectException;
import java.net.URI;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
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
 * OPC UA 명령 영역 (v2.2 C04 OpcUaPlcLink와 drivers/cmdarea를 옮김, B16-6). 필드 노드는 command.base 노드 아래 같은 이름이다:
 * base {@code ns=3;s="DB20"."Cmd"} → {@code ns=3;s="DB20"."Cmd"."CMD_REQ"} (아키텍처 §10.1). 재읽기는 태그 addr(NodeId)를 읽는다.
 * 정수 노드 타입이 서버마다 달라(UInt16, Int16, Int32, UInt32) 맞지 않으면 다른 타입으로 다시 쓴다. 보안 정책은 None만 (스펙 03 §5.2).
 * 판정은 하지 않는다 (C04).
 */
final class OpcUaCommandLink implements CommandLink {
    private final LinkContext ctx;
    private final Map<CommandField, NodeId> nodes = new EnumMap<>(CommandField.class);
    private final Map<CommandField, Integer> intKind = new EnumMap<>(CommandField.class);
    private final int requestTimeoutMs;
    private OpcUaClient client;
    private volatile String reason = "not connected";
    private volatile long errors;

    OpcUaCommandLink(LinkContext ctx) {
        this.ctx = ctx;
        Object rt = ctx.params() == null ? null : ctx.params().get("requestTimeoutMs");
        this.requestTimeoutMs = rt instanceof Number n ? n.intValue() : 2000;
    }

    /** 필드 노드 문자열: base + ."이름" (계약 CommandArea.node와 같은 규칙). */
    static String nodeId(String base, CommandField f) {
        return base + ".\"" + f.name() + "\"";
    }

    private LinkException fail(String r, String msg, Throwable cause) {
        errors++;
        reason = r;
        return new LinkException(r, msg, cause);
    }

    @Override
    public synchronized void connect() throws LinkException {
        String endpoint = ctx.endpoint();
        if (endpoint == null || !endpoint.startsWith("opc.tcp://")) throw fail("config", "endpoint must be opc.tcp://…: " + endpoint, null);
        String base = ctx.commandBase();
        if (base == null || base.isBlank()) throw fail("config", "command.base missing", null);
        // 보안 정책: command.params → 장치 params (수집 드라이버와 같은 값, SPI LinkContext.deviceParams)
        Object sec = ctx.params() == null ? null : ctx.params().get("security");
        if (sec == null && ctx.deviceParams() != null) sec = ctx.deviceParams().get("security");
        if (sec != null && !"none".equalsIgnoreCase(String.valueOf(sec))) throw fail("security", "only security none is supported in this build", null);
        try {
            for (CommandField f : CommandField.values()) nodes.put(f, NodeId.parse(nodeId(base, f)));
        } catch (RuntimeException e) {
            throw fail("config", "command.base is not a NodeId: " + base, e);
        }
        close();
        OpcUaCommandLinkFactory.acquire();
        boolean ok = false;
        try {
            URI uri = URI.create(endpoint);
            List<EndpointDescription> eps = DiscoveryClient.getEndpoints(endpoint).get(10, TimeUnit.SECONDS);
            EndpointDescription ep = eps.stream().filter(e -> SecurityPolicy.None.getUri().equals(e.getSecurityPolicyUri())).findFirst()
                    .orElseThrow(() -> fail("security", "no SecurityPolicy None endpoint at " + endpoint, null));
            ep = EndpointUtil.updateUrl(ep, uri.getHost(), uri.getPort() < 0 ? 4840 : uri.getPort());
            OpcUaClient c = OpcUaClient.create(OpcUaClientConfig.builder().setEndpoint(ep)
                    .setApplicationName(LocalizedText.english("iiot-cmdlink-opcua"))
                    .setApplicationUri("urn:iiot:cmdlink:opcua:" + ctx.deviceId())
                    .setRequestTimeout(uint(requestTimeoutMs)).build());
            c.connect().get(10, TimeUnit.SECONDS);
            client = c;
            ok = true;
            reason = null;
            ctx.log().info("OPC UA command area " + endpoint + " " + base + " connected");
        } catch (LinkException e) {
            throw e;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw fail("interrupted", "connect interrupted", e);
        } catch (ExecutionException e) {
            Throwable c = e.getCause() == null ? e : e.getCause();
            throw fail(c instanceof ConnectException ? "refused" : "connect", String.valueOf(c.getMessage()), c);
        } catch (TimeoutException e) {
            throw fail("timeout", "connect timeout " + endpoint, e);
        } catch (Exception e) {
            throw fail("connect", String.valueOf(e.getMessage()), e);
        } finally {
            if (!ok) OpcUaCommandLinkFactory.release();
        }
    }

    private OpcUaClient client() throws LinkException {
        if (client == null) throw fail("state", "not connected", null);
        return client;
    }

    private StatusCode writeRaw(NodeId id, Object v) throws LinkException {
        try {
            return client().writeValue(id, new DataValue(new Variant(v), null, null)).get(requestTimeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw fail("interrupted", "write interrupted", e);
        } catch (ExecutionException | TimeoutException e) {
            throw fail("timeout", "write " + id + ": " + e, e);
        }
    }

    private Object readRaw(NodeId id) throws LinkException {
        DataValue dv;
        try {
            dv = client().readValue(0, TimestampsToReturn.Neither, id).get(requestTimeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw fail("interrupted", "read interrupted", e);
        } catch (ExecutionException | TimeoutException e) {
            throw fail("timeout", "read " + id + ": " + e, e);
        }
        if (dv.getStatusCode() != null && dv.getStatusCode().isBad()) throw fail("bad-status", "read " + id + ": " + dv.getStatusCode(), null);
        return dv.getValue().getValue();
    }

    @Override
    public synchronized void write(CommandField f, Object value) throws LinkException {
        if (f.dir() != CommandField.Dir.WRITE) throw fail("config", f + " is written by the PLC, not by the edge", null);
        NodeId id = nodes.get(f);
        switch (f.type()) {
            case UINT16 -> writeInt(f, id, ((Number) value).intValue());
            case REAL -> {
                float v = ((Number) value).floatValue();
                StatusCode sc = writeRaw(id, v);
                if (!sc.isGood()) sc = writeRaw(id, (double) v);
                if (!sc.isGood()) throw fail("bad-status", "write " + id + ": " + sc, null);
            }
            case BOOL -> {
                boolean v = value instanceof Boolean b ? b : ((Number) value).intValue() != 0;
                if (!writeRaw(id, v).isGood()) writeInt(f, id, v ? 1 : 0);
            }
        }
    }

    private void writeInt(CommandField f, NodeId id, int v) throws LinkException {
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
            sc = writeRaw(id, val);
            if (sc.isGood()) {
                intKind.put(f, kind);
                return;
            }
        }
        throw fail("bad-status", "write " + id + ": " + sc, null);
    }

    @Override
    public synchronized Object read(CommandField f) throws LinkException {
        if (f.dir() != CommandField.Dir.READ) throw fail("config", f + " is not a PLC-owned field", null);
        Object v = readRaw(nodes.get(f));
        return switch (f.type()) {
            case UINT16 -> v instanceof Number n ? (Object) (n.intValue() & 0xFFFF) : typeError(f, v);
            case REAL -> v instanceof Number n ? (Object) n.floatValue() : typeError(f, v);
            case BOOL -> v instanceof Boolean b ? b : v instanceof Number n ? (Object) (n.intValue() != 0) : typeError(f, v);
        };
    }

    private Object typeError(CommandField f, Object v) throws LinkException {
        throw fail("type", f + ": unexpected value " + v, null);
    }

    @Override
    public synchronized Object readTag(String tag) throws LinkException {
        LinkContext.Tag t = ctx.tags().stream().filter(x -> x.tag().equals(tag)).findFirst()
                .orElseThrow(() -> fail("config", "unknown tag " + tag, null));
        NodeId id;
        try {
            id = NodeId.parse(t.addr());
        } catch (RuntimeException e) {
            throw fail("config", tag + ": addr is not a NodeId: " + t.addr(), e);
        }
        Object v = readRaw(id);
        if (v instanceof Boolean || v instanceof String) return v;
        if (v instanceof Number n) return n instanceof Float || n instanceof Double ? n : (Object) n.longValue(); // Milo 부호 없는 정수 → JDK 타입
        throw fail("type", tag + ": unsupported value type " + (v == null ? null : v.getClass().getSimpleName()), null);
    }

    @Override
    public LinkHealth health() {
        return new LinkHealth(client != null, reason, errors, OpcUaCommandLinkFactory.VERSION);
    }

    @Override
    public synchronized void close() {
        OpcUaClient c = client;
        client = null;
        if (c == null) return;
        reason = "closed";
        try {
            c.disconnect().get(3, TimeUnit.SECONDS);
        } catch (Exception ignored) {
            // 이미 끊김
        } finally {
            OpcUaCommandLinkFactory.release();
        }
    }
}
