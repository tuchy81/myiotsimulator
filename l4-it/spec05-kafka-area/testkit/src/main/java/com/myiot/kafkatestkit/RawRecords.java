package com.myiot.kafkatestkit;

import com.myiot.contracts.ContractVersion;
import com.myiot.contracts.Json;
import com.myiot.contracts.KafkaHeaderNames;
import com.myiot.contracts.KafkaTopics;
import com.myiot.contracts.MsgType;
import com.myiot.contracts.SysMetrics;
import com.myiot.contracts.payload.Health;
import com.myiot.contracts.payload.Lifecycle;
import com.myiot.contracts.payload.Quality;
import com.myiot.contracts.sparkplug.SparkplugCodec;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.eclipse.tahu.protobuf.SparkplugBProto.DataType;
import org.eclipse.tahu.protobuf.SparkplugBProto.Payload;
import org.eclipse.tahu.protobuf.SparkplugBProto.Payload.Metric;

/**
 * 브리지가 쓰는 것과 같은 모양의 레코드를 만든다 (스펙 00 §6.1 라우팅, §6.2 헤더, §6.3 JSON 값).
 * 토픽·키·헤더 문자열은 계약 라이브러리로만 만든다.
 */
final class RawRecords {
    private RawRecords() {}

    static String tagName(int i) {
        return String.format("gen/tag_%04d", i);
    }

    /** 공통 헤더. deviceId 는 노드 메시지에서는 넣지 않는다. */
    static ProducerRecord<String, byte[]> record(String topic, String key, byte[] value, String site, String edge, String device,
                                                 MsgType type, long seq, long brokerRecvTs, String bridgeId) {
        ProducerRecord<String, byte[]> r = new ProducerRecord<>(topic, key, value);
        h(r, KafkaHeaderNames.SITE, site);
        h(r, KafkaHeaderNames.GROUP_ID, site);
        h(r, KafkaHeaderNames.EDGE_NODE_ID, edge);
        if (device != null) h(r, KafkaHeaderNames.DEVICE_ID, device);
        h(r, KafkaHeaderNames.MSG_TYPE, type.name());
        h(r, KafkaHeaderNames.SEQ, String.valueOf(seq));
        h(r, KafkaHeaderNames.BROKER_RECV_TS, String.valueOf(brokerRecvTs));
        h(r, KafkaHeaderNames.BRIDGE_ID, bridgeId);
        h(r, KafkaHeaderNames.CONTRACT_VER, ContractVersion.CURRENT);
        return r;
    }

    /** B02 헤더 jid(행 번호 하나)·tier=live 를 붙인다 (raw-gen --jid, jid-check 시험용). */
    static void jid(ProducerRecord<String, byte[]> r, long jid) {
        h(r, KafkaHeaderNames.JID, String.valueOf(jid));
        h(r, KafkaHeaderNames.TIER, "live");
    }

    private static void h(ProducerRecord<String, byte[]> r, String k, String v) {
        r.headers().add(k, v.getBytes(StandardCharsets.UTF_8));
    }

    /** NBIRTH: bdSeq 와 _sys 메트릭 정의. */
    static byte[] nbirth(long bdSeq, long ts) {
        Payload.Builder p = Payload.newBuilder().setTimestamp(ts).setSeq(0);
        p.addMetrics(SparkplugCodec.bdSeqMetric(bdSeq, ts));
        p.addMetrics(SparkplugCodec.setValue(Metric.newBuilder().setName(SparkplugCodec.REBIRTH).setTimestamp(ts), DataType.Boolean, false));
        p.addMetrics(SparkplugCodec.setValue(Metric.newBuilder().setName(SysMetrics.sparkplugName(SysMetrics.CPU_PCT)).setAlias(1).setTimestamp(ts), DataType.Float, 10.0f));
        p.addMetrics(SparkplugCodec.setValue(Metric.newBuilder().setName(SysMetrics.sparkplugName(SysMetrics.BUFFER_BYTES)).setAlias(2).setTimestamp(ts), DataType.Int64, 0L));
        p.addMetrics(SparkplugCodec.setValue(Metric.newBuilder().setName(SysMetrics.sparkplugName(SysMetrics.JOURNAL_STATE)).setAlias(3).setTimestamp(ts), DataType.String, "LIVE"));
        p.addMetrics(SparkplugCodec.setValue(Metric.newBuilder().setName(SysMetrics.sparkplugName(SysMetrics.CONTRACT_VER)).setAlias(4).setTimestamp(ts), DataType.String, ContractVersion.CURRENT));
        return p.build().toByteArray();
    }

    /** DBIRTH: 모든 태그의 이름 + alias + 초기값. alias 는 1 부터. */
    static byte[] dbirth(int tags, long seq, long ts) {
        Payload.Builder p = Payload.newBuilder().setTimestamp(ts).setSeq(seq);
        for (int i = 1; i <= tags; i++) {
            p.addMetrics(SparkplugCodec.setValue(Metric.newBuilder().setName(tagName(i)).setAlias(i).setTimestamp(ts), DataType.Float, 0.0f)
                    .setProperties(SparkplugCodec.properties(Quality.GOOD, "A")));
        }
        return p.build().toByteArray();
    }

    /** DDATA: alias 만 싣는다 (이름 없음). */
    static byte[] ddata(int tags, long seq, long ts, long tick) {
        Payload.Builder p = Payload.newBuilder().setTimestamp(ts).setSeq(seq);
        for (int i = 1; i <= tags; i++) {
            float v = (float) (100 + 50 * Math.sin((tick + i) / 10.0));
            p.addMetrics(SparkplugCodec.setValue(Metric.newBuilder().setAlias(i).setTimestamp(ts), DataType.Float, v));
        }
        return p.build().toByteArray();
    }

    static byte[] lifecycle(MsgType type, String site, String edge, String device, Long bdSeq, long ts) {
        return Json.write(new Lifecycle(type.name(), site, edge, device, bdSeq, ts));
    }

    static byte[] health(String edge, long ts, long tick) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put(SysMetrics.CPU_PCT, Math.round((10 + 5 * Math.sin(tick / 5.0)) * 10) / 10.0);
        m.put(SysMetrics.MEM_PCT, 41.5);
        m.put(SysMetrics.BUFFER_BYTES, 0);
        m.put(SysMetrics.JOURNAL_STATE, "LIVE");
        m.put(SysMetrics.CERT_DAYS_LEFT, 334);
        m.put(SysMetrics.CONTRACT_VER, ContractVersion.CURRENT);
        return Json.write(new Health(edge, ts, m));
    }

    static String rawTopic(String site) { return KafkaTopics.raw(site); }

    static String birthTopic(String site) { return KafkaTopics.birth(site); }
}
