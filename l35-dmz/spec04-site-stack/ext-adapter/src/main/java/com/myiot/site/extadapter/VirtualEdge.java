package com.myiot.site.extadapter;

import com.myiot.contracts.ContractVersion;
import com.myiot.contracts.MsgType;
import com.myiot.contracts.SysMetrics;
import com.myiot.contracts.Topics;
import com.myiot.contracts.payload.Quality;
import com.myiot.contracts.sparkplug.SparkplugCodec;
import java.io.IOException;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.eclipse.tahu.protobuf.SparkplugBProto.DataType;
import org.eclipse.tahu.protobuf.SparkplugBProto.Payload;
import org.eclipse.tahu.protobuf.SparkplugBProto.Payload.Metric;

/**
 * 가상 엣지 노드 1개의 Sparkplug 상태 기계. 엣지 C03와 같은 규칙이다 (스펙 04 §7, 스펙 00 §5.3–5.4).
 * <ul>
 *   <li>발행 연결이 붙고 STATE online을 확인한 뒤에만 NBIRTH(bdSeq, Rebirth) → DBIRTH(alias, 타입, engUnit) → DDATA(alias).</li>
 *   <li>seq 0–255 순환, NBIRTH에서 0. 매핑이 바뀌거나 NCMD Rebirth를 받으면 같은 bdSeq로 다시 BIRTH.</li>
 *   <li>STATE offline·연결 끊김이면 디스크 스풀에만 쓴다. 다시 online이 되면 스풀을 is_historical=true로 먼저 비우고
 *       (그동안 들어온 것도 순서를 지키려고 스풀 뒤에 붙인다) 그 다음부터 실시간으로 보낸다.</li>
 * </ul>
 * MQTT와 분리해 단위 테스트한다. 메서드는 모두 synchronized.
 */
public final class VirtualEdge {
    public enum Journal { LIVE, HOLD, REPLAY }

    public interface Transport {
        void publish(String topic, byte[] payload);
    }

    /** 소스별 집계(지표)로 가는 통지. */
    public interface Listener {
        void published(boolean historical);
        void spooled();
        void error(String message);
    }

    private record LastValue(Object value, Quality quality, long ts) {}

    private final String group;
    private final String edgeId;
    private final Transport transport;
    private final Spool spool;
    private final Listener listener;

    private ExtSource source;
    private Map<String, Integer> index = Map.of();
    private final Map<String, LastValue> last = new HashMap<>();

    private boolean connected;
    private boolean stateOnline;
    private long stateTs = Long.MIN_VALUE;
    private boolean born;
    private long bdSeq = -1;
    private int seq;
    private long births;
    private long rebirthsReceived;

    public VirtualEdge(String group, ExtSource source, Transport transport, Spool spool, Listener listener) {
        this.group = group;
        this.edgeId = source.virtualEdge();
        this.transport = transport;
        this.spool = spool;
        this.listener = listener;
        setSource(source);
    }

    public String edgeId() { return edgeId; }

    private void setSource(ExtSource s) {
        this.source = s;
        Map<String, Integer> idx = new HashMap<>();
        List<ExtSource.TagMapping> ms = s.mappings();
        for (int i = 0; i < ms.size(); i++) idx.put(ms.get(i).tag(), i);
        this.index = idx;
    }

    /** 접속 시도마다 bdSeq를 올리고 Will(NDEATH) 페이로드를 만든다 (스펙 00 §5.1). */
    public synchronized byte[] newWill(long now) {
        bdSeq = (bdSeq + 1) & 0xFF;
        return Payload.newBuilder().setTimestamp(now).addMetrics(SparkplugCodec.bdSeqMetric(bdSeq, now)).build().toByteArray();
    }

    public String ndeathTopic() {
        return Topics.Sparkplug.node(group, MsgType.NDEATH, edgeId);
    }

    public String ncmdTopic() {
        return Topics.Sparkplug.node(group, MsgType.NCMD, edgeId);
    }

    public synchronized void onConnected(long now) {
        connected = true;
        if (stateOnline && !born) birth(now);
    }

    public synchronized void onDisconnected() {
        connected = false;
        born = false;
    }

    /** STATE 수신 (구독 연결이 받아서 모든 가상 엣지에 전한다). 더 오래된 timestamp는 무시. */
    public synchronized void onState(boolean online, long ts, long now) {
        if (ts < stateTs) return;
        stateTs = ts;
        stateOnline = online;
        if (!online) born = false;
        else if (connected && !born) birth(now);
    }

    /** 구독 연결이 끊겨 STATE를 알 수 없다: 다시 받을 때까지 발행하지 않는다. */
    public synchronized void onStateUnknown() {
        stateOnline = false;
        stateTs = Long.MIN_VALUE;
        born = false;
    }

    /** NCMD Node Control/Rebirth. */
    public synchronized void onRebirthRequest(long now) {
        rebirthsReceived++;
        if (connected && stateOnline) birth(now);
    }

    /** 매핑·장치가 바뀌면 다시 BIRTH 한다. */
    public synchronized void updateSource(ExtSource s, long now) {
        boolean changed = !s.mappings().equals(source.mappings()) || !s.device().equals(source.device());
        setSource(s);
        if (changed && born) birth(now);
    }

    /** 매핑된 샘플 1건. 실시간으로 보내거나 스풀에 쓴다. */
    public synchronized void onSample(Sample s, long now) {
        for (Sample.Value v : s.values()) last.put(v.tag(), new LastValue(v.value(), v.quality(), s.ts()));
        if (born && spool.isEmpty()) {
            if (publishData(s, false)) listener.published(false);
            return;
        }
        try {
            spool.append(s, now);
            listener.spooled();
        } catch (IOException e) {
            listener.error("spool write failed: " + e.getMessage());
        }
    }

    /** 스풀 재전송. 한 번에 최대 budget건. 보낸 건수를 돌려준다. */
    public synchronized int drain(long now, int budget) {
        if (!born || spool.isEmpty()) return 0;
        int n = 0;
        try {
            for (Sample s : spool.poll(budget, now)) {
                if (publishData(s, true)) {
                    listener.published(true);
                    n++;
                }
            }
        } catch (IOException e) {
            listener.error("spool read failed: " + e.getMessage());
        }
        return n;
    }

    /** NDATA _sys/* (스펙 00 §5.6 중 어댑터에 뜻이 있는 것만). */
    public synchronized void healthTick(long now) {
        if (!born) return;
        Payload.Builder p = Payload.newBuilder().setTimestamp(now).setSeq(takeSeq());
        addSys(p, now, false);
        transport.publish(Topics.Sparkplug.node(group, MsgType.NDATA, edgeId), p.build().toByteArray());
    }

    private void birth(long now) {
        seq = 0;
        born = true;
        births++;
        Payload.Builder nb = Payload.newBuilder().setTimestamp(now).setSeq(takeSeq());
        nb.addMetrics(SparkplugCodec.bdSeqMetric(bdSeq, now));
        nb.addMetrics(SparkplugCodec.setValue(Metric.newBuilder().setName(SparkplugCodec.REBIRTH).setTimestamp(now), DataType.Boolean, false));
        addSys(nb, now, true);
        transport.publish(Topics.Sparkplug.node(group, MsgType.NBIRTH, edgeId), nb.build().toByteArray());

        Payload.Builder db = Payload.newBuilder().setTimestamp(now).setSeq(takeSeq());
        List<ExtSource.TagMapping> ms = source.mappings();
        for (int i = 0; i < ms.size(); i++) {
            ExtSource.TagMapping m = ms.get(i);
            LastValue lv = last.get(m.tag());
            Object v = lv == null ? null : Mapper.coerce(lv.value(), m.type());
            Metric.Builder mb = Metric.newBuilder().setName(m.tag()).setAlias(i + 1).setTimestamp(lv == null ? now : lv.ts());
            SparkplugCodec.setValue(mb, SparkplugCodec.dataType(m.type()), v);
            Quality q = lv == null ? Quality.UNCERTAIN : v == null ? Quality.BAD : lv.quality();
            mb.setProperties(SparkplugCodec.properties(q, m.engUnit() == null || m.engUnit().isEmpty() ? null : m.engUnit()));
            db.addMetrics(mb);
        }
        transport.publish(Topics.Sparkplug.device(group, MsgType.DBIRTH, edgeId, source.device()), db.build().toByteArray());
    }

    /** DDATA: alias, datatype, quality, timestamp = 받은 시각. 지금 매핑에 없는 태그는 뺀다. 보낼 것이 없으면 false. */
    private boolean publishData(Sample s, boolean historical) {
        List<ExtSource.TagMapping> ms = source.mappings();
        Payload.Builder p = Payload.newBuilder().setTimestamp(s.ts());
        for (Sample.Value v : s.values()) {
            Integer i = index.get(v.tag());
            if (i == null) continue;
            ExtSource.TagMapping m = ms.get(i);
            Object value = Mapper.coerce(v.value(), m.type());
            Metric.Builder mb = Metric.newBuilder().setAlias(i + 1).setTimestamp(s.ts());
            SparkplugCodec.setValue(mb, SparkplugCodec.dataType(m.type()), value);
            mb.setProperties(SparkplugCodec.properties(value == null ? Quality.BAD : v.quality() == null ? Quality.GOOD : v.quality(), null));
            if (historical) mb.setIsHistorical(true);
            p.addMetrics(mb);
        }
        if (p.getMetricsCount() == 0) return false;
        p.setSeq(takeSeq());
        transport.publish(Topics.Sparkplug.device(group, MsgType.DDATA, edgeId, source.device()), p.build().toByteArray());
        return true;
    }

    private void addSys(Payload.Builder p, long now, boolean birth) {
        sys(p, now, SysMetrics.JOURNAL_STATE, DataType.String, journal().name());
        sys(p, now, SysMetrics.BUFFER_BYTES, DataType.Int64, spool.pendingBytes());
        sys(p, now, SysMetrics.BUFFER_DROPPED_TOTAL, DataType.UInt64, spool.dropped() + spool.expired());
        if (birth) {
            sys(p, now, SysMetrics.CONTRACT_VER, DataType.String, ContractVersion.CURRENT);
            sys(p, now, SysMetrics.CONNECTOR_VER, DataType.String, "ext-adapter-1.0.0");
        }
    }

    private static void sys(Payload.Builder p, long now, String key, DataType type, Object value) {
        p.addMetrics(SparkplugCodec.setValue(Metric.newBuilder().setName(SysMetrics.sparkplugName(key)).setTimestamp(now), type, value));
    }

    private int takeSeq() {
        int s = seq;
        seq = (seq + 1) & 0xFF;
        return s;
    }

    public synchronized Journal journal() {
        return !born ? Journal.HOLD : spool.isEmpty() ? Journal.LIVE : Journal.REPLAY;
    }

    public synchronized boolean isBorn() { return born; }
    public synchronized boolean isConnected() { return connected; }
    public synchronized long bdSeq() { return bdSeq; }

    public synchronized Map<String, Object> status() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("connected", connected);
        m.put("born", born);
        m.put("journalState", journal().name());
        m.put("bdSeq", bdSeq < 0 ? null : bdSeq);
        m.put("seq", seq);
        m.put("births", births);
        m.put("rebirthsReceived", rebirthsReceived);
        m.put("spoolBytes", spool.pendingBytes());
        m.put("spoolDropped", spool.dropped());
        m.put("spoolExpired", spool.expired());
        return m;
    }
}
