package com.myiot.edge.driver.opcua;

import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;

import com.myiot.edge.driver.cmdarea.CommandAreaDriver;
import com.myiot.edge.spi.CollectorDriver;
import com.myiot.edge.spi.CommandWrite;
import com.myiot.edge.spi.DriverContext;
import com.myiot.edge.spi.DriverException;
import com.myiot.edge.spi.DriverHealth;
import com.myiot.edge.spi.SampleSink;
import com.myiot.edge.spi.TagDescriptor;
import com.myiot.edge.spi.TagSample;
import com.myiot.edge.spi.WriteOutcome;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.eclipse.milo.opcua.sdk.client.OpcUaClient;
import org.eclipse.milo.opcua.sdk.client.api.subscriptions.UaMonitoredItem;
import org.eclipse.milo.opcua.sdk.client.api.subscriptions.UaSubscription;
import org.eclipse.milo.opcua.stack.core.AttributeId;
import org.eclipse.milo.opcua.stack.core.Identifiers;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.QualifiedName;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UNumber;
import org.eclipse.milo.opcua.stack.core.types.enumerated.MonitoringMode;
import org.eclipse.milo.opcua.stack.core.types.enumerated.TimestampsToReturn;
import org.eclipse.milo.opcua.stack.core.types.structured.MonitoredItemCreateRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.MonitoringParameters;
import org.eclipse.milo.opcua.stack.core.types.structured.ReadValueId;

/**
 * OPC UA 드라이버 (스펙 03 §5.2, B05로 팩 분리). 구독형: MonitoredItem의 samplingInterval = scanIntervalMs.
 * 값 변환·변경분 판정·토픽은 호스트가 한다. 구독은 값이 안 바뀌면 조용하므로 5초마다 서버 상태를 읽어 세션을 확인하고,
 * 실패하면 sink.disconnected()로 알린다 (호스트가 다시 연결). 명령 영역 쓰기는 수집 세션과 따로 연결한다.
 */
final class OpcUaDriver implements CollectorDriver {
    static final long LIVENESS_MS = 5000;

    private final DriverContext ctx;
    private final AtomicLong errors = new AtomicLong();
    private final Deque<TagSample> early = new ArrayDeque<>();
    private final CommandAreaDriver cmd;
    private volatile OpcUaClient client;
    private volatile SampleSink sink;
    private volatile String reason;
    private ScheduledExecutorService liveness;

    OpcUaDriver(DriverContext ctx) {
        this.ctx = ctx;
        this.cmd = new CommandAreaDriver(() -> {
            try {
                return OpcUaCmdLink.open(ctx.endpoint(), ctx.commandBase(), ctx.deviceId());
            } catch (DriverException e) {
                throw new IllegalStateException(e);
            }
        });
    }

    @Override
    public void connect() throws DriverException {
        Object sec = ctx.params().get("security");
        if (sec != null && !"none".equalsIgnoreCase(String.valueOf(sec))) {
            throw new DriverException("security", "OPC UA security '" + sec + "' is not supported in this build");
        }
        OpcUaClient c = OpcUaConnect.connect(ctx.endpoint(), "iiot-driver-opcua", "urn:iiot:driver:opcua:" + ctx.deviceId(), 5000);
        client = c;
        try {
            int scanMs = ctx.scanIntervalMs();
            UaSubscription sub = c.getSubscriptionManager().createSubscription(scanMs).get(10, TimeUnit.SECONDS);
            List<MonitoredItemCreateRequest> reqs = new ArrayList<>();
            List<DriverContext.TagConfig> tags = ctx.tags();
            for (int i = 0; i < tags.size(); i++) {
                ReadValueId rv = new ReadValueId(NodeId.parse(tags.get(i).nodeId()), AttributeId.Value.uid(), null, QualifiedName.NULL_VALUE);
                reqs.add(new MonitoredItemCreateRequest(rv, MonitoringMode.Reporting,
                        new MonitoringParameters(uint(i + 1), (double) scanMs, null, uint(1), true)));
            }
            List<UaMonitoredItem> items = sub.createMonitoredItems(TimestampsToReturn.Both, reqs, (item, idx) -> {
                String tag = tags.get(idx).tag();
                item.setValueConsumer(v -> deliver(toSample(tag, v, System.currentTimeMillis())));
            }).get(15, TimeUnit.SECONDS);
            for (int i = 0; i < items.size(); i++) {
                // 만들지 못한 항목(없는 노드 등)은 BAD로 한 번 알린다
                if (items.get(i).getStatusCode().isBad()) deliver(new TagSample(tags.get(i).tag(), null, "BAD", System.currentTimeMillis()));
            }
            reason = null;
        } catch (Exception e) {
            errors.incrementAndGet();
            close();
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            throw new DriverException("subscribe", "subscription failed: " + e.getMessage(), e);
        }
    }

    /** StatusCode 상위 2비트 → 품질 (스펙 00 §3.1). ts는 PLC 시각이 아니라 엣지 수신 시각이다. Milo 부호 없는 정수는 long으로. */
    static TagSample toSample(String tag, DataValue dv, long recvTs) {
        long sc = dv.getStatusCode() == null ? 0 : dv.getStatusCode().getValue();
        int top = (int) ((sc >>> 30) & 0x3);
        String q = top == 0 ? "GOOD" : top == 1 ? "UNCERTAIN" : "BAD";
        Object raw = dv.getValue() == null ? null : dv.getValue().getValue();
        if (raw instanceof UNumber u) raw = u.longValue();
        if ("BAD".equals(q)) raw = null;
        return new TagSample(tag, raw, q, recvTs);
    }

    private void deliver(TagSample s) {
        SampleSink k;
        synchronized (early) {
            k = sink;
            if (k == null) {
                early.add(s);
                return;
            }
        }
        if ("BAD".equals(s.quality())) errors.incrementAndGet();
        k.accept(s);
    }

    @Override
    public List<TagDescriptor> describe() {
        return ctx.tags().stream().map(t -> new TagDescriptor(t.tag(), t.type(), t.engUnit())).toList();
    }

    @Override
    public Mode mode() {
        return Mode.SUBSCRIBE;
    }

    @Override
    public void subscribe(SampleSink s) throws DriverException {
        if (client == null) throw new DriverException("state", "not connected");
        List<TagSample> pending;
        synchronized (early) {
            pending = new ArrayList<>(early);
            early.clear();
            sink = s;
        }
        pending.forEach(s::accept);
        liveness = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "opcua-liveness-" + ctx.deviceId());
            t.setDaemon(true);
            return t;
        });
        liveness.scheduleWithFixedDelay(this::checkLiveness, LIVENESS_MS, LIVENESS_MS, TimeUnit.MILLISECONDS);
    }

    private void checkLiveness() {
        OpcUaClient c = client;
        if (c == null) return;
        try {
            c.readValue(0, TimestampsToReturn.Neither, Identifiers.Server_ServerStatus_State).get(3, TimeUnit.SECONDS);
        } catch (Exception e) {
            errors.incrementAndGet();
            reason = "session lost: " + e.getMessage();
            SampleSink k = sink;
            if (k != null) k.disconnected(reason);
        }
    }

    @Override
    public WriteOutcome write(CommandWrite c) throws DriverException {
        return cmd.write(c);
    }

    @Override
    public void heartbeat(long counter) throws DriverException {
        cmd.heartbeat(counter);
    }

    @Override
    public DriverHealth health() {
        return new DriverHealth(client != null && reason == null, reason, errors.get(), OpcUaDriverFactory.VERSION);
    }

    @Override
    public void close() {
        if (liveness != null) liveness.shutdownNow();
        liveness = null;
        sink = null;
        OpcUaClient c = client;
        client = null;
        OpcUaConnect.disconnect(c);
        cmd.close();
    }
}
