package com.myiot.site.testkit.edgestub;

import com.google.protobuf.CodedOutputStream;
import com.myiot.contracts.MsgType;
import com.myiot.contracts.Topics;
import com.myiot.contracts.payload.Quality;
import com.myiot.contracts.sparkplug.SparkplugCodec;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Arrays;
import java.util.List;
import org.eclipse.tahu.protobuf.SparkplugBProto.DataType;
import org.eclipse.tahu.protobuf.SparkplugBProto.Payload;
import org.eclipse.tahu.protobuf.SparkplugBProto.Payload.Metric;

/**
 * 엣지 1대의 Sparkplug 페이로드와 토픽 (스펙 00 §5.2, §5.3).
 * BIRTH는 protobuf 빌더로 만든다. DDATA는 초당 수십만 메트릭까지 만들어야 하므로
 * 메트릭마다 바뀌지 않는 부분(alias, datatype, Quality property)을 미리 인코딩해 두고
 * timestamp와 값만 이어 붙인다 (protobuf 필드 순서는 해석에 영향이 없다).
 */
public final class EdgePayloads {
    /** NBIRTH·NDATA의 노드 메트릭 값. */
    public record Sys(String name, DataType type, Object value) {}

    private final EdgeModel model;
    private final String nbirthTopic;
    private final String ndataTopic;
    private final String ndeathTopic;
    private final String[] dbirthTopics;
    private final String[] ddataTopics;
    /** [장치][태그] 미리 인코딩한 메트릭 머리: alias(2) + datatype(4) + properties(9, Quality=GOOD). */
    private final byte[][][] heads;
    private final int maxHead;

    public EdgePayloads(EdgeModel model) {
        this.model = model;
        this.nbirthTopic = Topics.Sparkplug.node(model.group, MsgType.NBIRTH, model.edgeId);
        this.ndataTopic = Topics.Sparkplug.node(model.group, MsgType.NDATA, model.edgeId);
        this.ndeathTopic = Topics.Sparkplug.node(model.group, MsgType.NDEATH, model.edgeId);
        int dn = model.devices.size();
        this.dbirthTopics = new String[dn];
        this.ddataTopics = new String[dn];
        this.heads = new byte[dn][][];
        byte[] good = SparkplugCodec.properties(Quality.GOOD, null).toByteArray();
        int max = 0;
        for (int d = 0; d < dn; d++) {
            dbirthTopics[d] = Topics.Sparkplug.device(model.group, MsgType.DBIRTH, model.edgeId, model.devices.get(d));
            ddataTopics[d] = Topics.Sparkplug.device(model.group, MsgType.DDATA, model.edgeId, model.devices.get(d));
            heads[d] = new byte[model.tags.size()][];
            for (EdgeModel.Tag t : model.tags) {
                byte[] buf = new byte[32 + good.length];
                CodedOutputStream out = CodedOutputStream.newInstance(buf);
                try {
                    out.writeUInt64(Metric.ALIAS_FIELD_NUMBER, model.alias(d, t.index()));
                    out.writeUInt32(Metric.DATATYPE_FIELD_NUMBER, SparkplugCodec.dataType(t.type()).getNumber());
                    out.writeByteArray(Metric.PROPERTIES_FIELD_NUMBER, good);
                    heads[d][t.index()] = Arrays.copyOf(buf, out.getTotalBytesWritten());
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
                max = Math.max(max, heads[d][t.index()].length);
            }
        }
        this.maxHead = max;
    }

    public String nbirthTopic() { return nbirthTopic; }
    public String ndataTopic() { return ndataTopic; }
    public String ndeathTopic() { return ndeathTopic; }
    public String dbirthTopic(int device) { return dbirthTopics[device]; }
    public String ddataTopic(int device) { return ddataTopics[device]; }

    /** NBIRTH: bdSeq, Node Control/Rebirth, _sys/* 정의 (스펙 00 §5.2). */
    public byte[] nbirth(long now, long bdSeq, int seq, List<Sys> sys) {
        Payload.Builder p = Payload.newBuilder().setTimestamp(now).setSeq(seq);
        p.addMetrics(SparkplugCodec.bdSeqMetric(bdSeq, now));
        p.addMetrics(SparkplugCodec.setValue(Metric.newBuilder().setName(SparkplugCodec.REBIRTH).setTimestamp(now), DataType.Boolean, false));
        addSys(p, now, sys);
        return p.build().toByteArray();
    }

    /** NDEATH(Will): bdSeq만. seq는 없다. */
    public byte[] ndeath(long now, long bdSeq) {
        return Payload.newBuilder().setTimestamp(now).addMetrics(SparkplugCodec.bdSeqMetric(bdSeq, now)).build().toByteArray();
    }

    /** NDATA: _sys/* 헬스 (스펙 00 §5.6). 노드 메트릭은 alias 없이 이름으로 보낸다. */
    public byte[] ndata(long now, int seq, List<Sys> sys) {
        Payload.Builder p = Payload.newBuilder().setTimestamp(now).setSeq(seq);
        addSys(p, now, sys);
        return p.build().toByteArray();
    }

    private static void addSys(Payload.Builder p, long now, List<Sys> sys) {
        for (Sys s : sys) {
            p.addMetrics(SparkplugCodec.setValue(Metric.newBuilder().setName(s.name()).setTimestamp(now), s.type(), s.value()));
        }
    }

    /** DBIRTH: 장치의 모든 태그 정의 (이름, alias, datatype, engUnit, 현재 값). */
    public byte[] dbirth(int device, long now, int seq, long tick) {
        Payload.Builder p = Payload.newBuilder().setTimestamp(now).setSeq(seq);
        for (EdgeModel.Tag t : model.tags) {
            Metric.Builder m = Metric.newBuilder().setName(t.name()).setAlias(model.alias(device, t.index())).setTimestamp(now);
            SparkplugCodec.setValue(m, SparkplugCodec.dataType(t.type()), EdgeModel.value(t, tick));
            m.setProperties(SparkplugCodec.properties(Quality.GOOD, t.engUnit()));
            p.addMetrics(m);
        }
        return p.build().toByteArray();
    }

    /** DDATA: alias만 쓴다 (이름 없음). 재전송분은 메트릭마다 is_historical=true (스펙 00 §5.3). */
    public byte[] ddata(int device, long ts, int seq, long tick, boolean historical) {
        byte[][] head = heads[device];
        int common = CodedOutputStream.computeUInt64Size(Metric.TIMESTAMP_FIELD_NUMBER, ts)
                + (historical ? CodedOutputStream.computeBoolSize(Metric.IS_HISTORICAL_FIELD_NUMBER, true) : 0);
        byte[] buf = new byte[32 + head.length * (maxHead + common + 24)];
        CodedOutputStream out = CodedOutputStream.newInstance(buf);
        try {
            out.writeUInt64(Payload.TIMESTAMP_FIELD_NUMBER, ts);
            for (EdgeModel.Tag t : model.tags) {
                int i = t.index();
                switch (t.type()) {
                    case INT32 -> {
                        int v = EdgeModel.intValue(i, tick);
                        begin(out, head[i], common + CodedOutputStream.computeUInt32Size(Metric.INT_VALUE_FIELD_NUMBER, v), ts, historical);
                        out.writeUInt32(Metric.INT_VALUE_FIELD_NUMBER, v);
                    }
                    case BOOL -> {
                        boolean v = EdgeModel.boolValue(i, tick);
                        begin(out, head[i], common + CodedOutputStream.computeBoolSize(Metric.BOOLEAN_VALUE_FIELD_NUMBER, v), ts, historical);
                        out.writeBool(Metric.BOOLEAN_VALUE_FIELD_NUMBER, v);
                    }
                    case STRING -> {
                        String v = EdgeModel.stringValue(i, tick);
                        begin(out, head[i], common + CodedOutputStream.computeStringSize(Metric.STRING_VALUE_FIELD_NUMBER, v), ts, historical);
                        out.writeString(Metric.STRING_VALUE_FIELD_NUMBER, v);
                    }
                    default -> {
                        float v = EdgeModel.floatValue(i, tick);
                        begin(out, head[i], common + CodedOutputStream.computeFloatSize(Metric.FLOAT_VALUE_FIELD_NUMBER, v), ts, historical);
                        out.writeFloat(Metric.FLOAT_VALUE_FIELD_NUMBER, v);
                    }
                }
            }
            out.writeUInt64(Payload.SEQ_FIELD_NUMBER, seq);
            return Arrays.copyOf(buf, out.getTotalBytesWritten());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void begin(CodedOutputStream out, byte[] head, int rest, long ts, boolean historical) throws IOException {
        out.writeTag(Payload.METRICS_FIELD_NUMBER, com.google.protobuf.WireFormat.WIRETYPE_LENGTH_DELIMITED);
        out.writeUInt32NoTag(head.length + rest);
        out.writeRawBytes(head);
        out.writeUInt64(Metric.TIMESTAMP_FIELD_NUMBER, ts);
        if (historical) out.writeBool(Metric.IS_HISTORICAL_FIELD_NUMBER, true);
    }

    /** DDATA 1건의 대략적인 크기 (buffer_bytes 추정용). */
    public int approxDdataBytes() {
        return 16 + model.tags.size() * (maxHead + 14);
    }
}
