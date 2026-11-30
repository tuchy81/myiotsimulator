package com.myiot.site.extadapter;

import static org.assertj.core.api.Assertions.assertThat;

import com.myiot.contracts.MsgType;
import com.myiot.contracts.SysMetrics;
import com.myiot.contracts.Topics;
import com.myiot.contracts.payload.Quality;
import com.myiot.contracts.payload.TagType;
import com.myiot.contracts.sparkplug.SparkplugCodec;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.eclipse.tahu.protobuf.SparkplugBProto.DataType;
import org.eclipse.tahu.protobuf.SparkplugBProto.Payload;
import org.eclipse.tahu.protobuf.SparkplugBProto.Payload.Metric;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class VirtualEdgeTest {
    private static final String G = "HHI-D01-P03";
    private static final String E = "EXT-LORA01-01";

    record Sent(String topic, MsgType type, String edge, String device, Payload payload) {}

    @TempDir
    Path dir;

    private final List<Sent> sent = new ArrayList<>();
    private final List<String> events = new ArrayList<>();
    private VirtualEdge edge;

    private static ExtSource source(ExtSource.TagMapping... m) {
        return new ExtSource("lora01", "ext-lora01", E, "DEV-01", true, List.of(m));
    }

    private static final ExtSource.TagMapping TEMP = new ExtSource.TagMapping("$.temp", "env/temp", TagType.FLOAT, "C");
    private static final ExtSource.TagMapping CNT = new ExtSource.TagMapping("$.cnt", "cnt", TagType.INT32, null);
    private static final ExtSource.TagMapping HUM = new ExtSource.TagMapping("$.hum", "env/hum", TagType.DOUBLE, "%");

    @BeforeEach
    void setUp() throws Exception {
        Spool spool = new Spool(dir, E, 1 << 20, 86_400_000L);
        edge = new VirtualEdge(G, source(TEMP, CNT), (topic, payload) -> {
            try {
                var t = Topics.Sparkplug.parse(topic).orElseThrow();
                sent.add(new Sent(topic, t.type(), t.edgeNodeId(), t.deviceId(), SparkplugCodec.decode(payload)));
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }, spool, new VirtualEdge.Listener() {
            @Override public void published(boolean historical) { events.add(historical ? "hist" : "live"); }
            @Override public void spooled() { events.add("spool"); }
            @Override public void error(String message) { events.add("error:" + message); }
        });
    }

    private static Sample sample(long ts, Object temp, Object cnt) {
        List<Sample.Value> v = new ArrayList<>();
        v.add(new Sample.Value("env/temp", temp, temp == null ? Quality.BAD : Quality.GOOD));
        if (cnt != null) v.add(new Sample.Value("cnt", cnt, Quality.GOOD));
        return new Sample(ts, v);
    }

    private static Metric metric(Payload p, String name) {
        return p.getMetricsList().stream().filter(m -> m.getName().equals(name)).findFirst().orElseThrow();
    }

    @Test
    void birthThenDataWithSeqAliasAndBdSeq() throws Exception {
        Payload will = SparkplugCodec.decode(edge.newWill(100));
        edge.onConnected(100);
        // STATE online 전에는 아무것도 발행하지 않는다
        assertThat(sent).isEmpty();
        edge.onState(true, 50, 200);

        assertThat(sent).extracting(Sent::type).containsExactly(MsgType.NBIRTH, MsgType.DBIRTH);
        Payload nbirth = sent.get(0).payload();
        assertThat(sent.get(0).topic()).isEqualTo("spBv1.0/" + G + "/NBIRTH/" + E);
        assertThat(nbirth.getSeq()).isZero();
        assertThat(SparkplugCodec.bdSeq(nbirth)).isEqualTo(0L);
        assertThat(SparkplugCodec.bdSeq(will)).isEqualTo(0L);
        assertThat(will.hasSeq()).isFalse();
        assertThat(metric(nbirth, SparkplugCodec.REBIRTH).getBooleanValue()).isFalse();
        assertThat(metric(nbirth, SysMetrics.sparkplugName(SysMetrics.JOURNAL_STATE)).getStringValue()).isEqualTo("LIVE");

        Payload dbirth = sent.get(1).payload();
        assertThat(sent.get(1).device()).isEqualTo("DEV-01");
        assertThat(dbirth.getSeq()).isEqualTo(1);
        assertThat(dbirth.getMetricsCount()).isEqualTo(2);
        assertThat(dbirth.getMetrics(0).getName()).isEqualTo("env/temp");
        assertThat(dbirth.getMetrics(0).getAlias()).isEqualTo(1);
        assertThat(dbirth.getMetrics(0).getDatatype()).isEqualTo(DataType.Float.getNumber());
        assertThat(SparkplugCodec.engUnit(dbirth.getMetrics(0))).isEqualTo("C");
        assertThat(dbirth.getMetrics(0).getIsNull()).isTrue(); // 아직 받은 값이 없다
        assertThat(dbirth.getMetrics(1).getName()).isEqualTo("cnt");
        assertThat(dbirth.getMetrics(1).getAlias()).isEqualTo(2);
        assertThat(dbirth.getMetrics(1).getDatatype()).isEqualTo(DataType.Int32.getNumber());
        assertThat(SparkplugCodec.engUnit(dbirth.getMetrics(1))).isNull();

        sent.clear();
        edge.onSample(sample(1000, 21.5f, 7), 1000);
        edge.onSample(sample(2000, null, null), 2000); // 타입이 틀렸던 값: BAD, 값 없음
        assertThat(sent).extracting(Sent::type).containsExactly(MsgType.DDATA, MsgType.DDATA);
        Payload d1 = sent.get(0).payload();
        assertThat(d1.getSeq()).isEqualTo(2);
        assertThat(d1.getTimestamp()).isEqualTo(1000);
        assertThat(d1.getMetricsCount()).isEqualTo(2);
        Metric m = d1.getMetrics(0);
        assertThat(m.hasName()).isFalse();
        assertThat(m.getAlias()).isEqualTo(1);
        assertThat(m.getTimestamp()).isEqualTo(1000); // 받은 시각
        assertThat(m.getFloatValue()).isEqualTo(21.5f);
        assertThat(m.getIsHistorical()).isFalse();
        assertThat(SparkplugCodec.quality(m)).isEqualTo(Quality.GOOD);
        assertThat(d1.getMetrics(1).getAlias()).isEqualTo(2);
        assertThat(SparkplugCodec.getValue(d1.getMetrics(1))).isEqualTo(7);

        Payload d2 = sent.get(1).payload();
        assertThat(d2.getSeq()).isEqualTo(3);
        assertThat(d2.getMetricsCount()).isEqualTo(1);
        assertThat(d2.getMetrics(0).getIsNull()).isTrue();
        assertThat(SparkplugCodec.quality(d2.getMetrics(0))).isEqualTo(Quality.BAD);
        assertThat(events).containsExactly("live", "live");
    }

    @Test
    void seqWrapsAndRebirthKeepsBdSeq() {
        edge.newWill(0);
        edge.onConnected(0);
        edge.onState(true, 1, 1);
        sent.clear();
        for (int i = 0; i < 260; i++) edge.onSample(sample(10 + i, 1.0f, i), 10 + i);
        for (int i = 0; i < 260; i++) assertThat(sent.get(i).payload().getSeq()).isEqualTo((2 + i) % 256);

        sent.clear();
        edge.onRebirthRequest(5000);
        assertThat(sent).extracting(Sent::type).containsExactly(MsgType.NBIRTH, MsgType.DBIRTH);
        assertThat(sent.get(0).payload().getSeq()).isZero();
        assertThat(SparkplugCodec.bdSeq(sent.get(0).payload())).isEqualTo(0L);
        // 다시 BIRTH 할 때는 마지막으로 받은 값을 싣는다
        assertThat(SparkplugCodec.getValue(sent.get(1).payload().getMetrics(1))).isEqualTo(259);
        edge.onSample(sample(6000, 2.0f, 1), 6000);
        assertThat(sent.get(2).payload().getSeq()).isEqualTo(2);
    }

    @Test
    void mappingChangeTriggersRebirthWithNewAliases() {
        edge.newWill(0);
        edge.onConnected(0);
        edge.onState(true, 1, 1);
        sent.clear();

        edge.updateSource(source(TEMP, CNT), 10); // 바뀐 것이 없으면 BIRTH 하지 않는다
        assertThat(sent).isEmpty();

        edge.updateSource(source(HUM, TEMP), 20);
        assertThat(sent).extracting(Sent::type).containsExactly(MsgType.NBIRTH, MsgType.DBIRTH);
        Payload dbirth = sent.get(1).payload();
        assertThat(dbirth.getMetricsList()).extracting(Metric::getName).containsExactly("env/hum", "env/temp");
        assertThat(dbirth.getMetrics(1).getAlias()).isEqualTo(2);

        sent.clear();
        // 예전 매핑의 태그(cnt)는 빠지고 env/temp는 새 alias로 나간다
        edge.onSample(sample(30, 20.0f, 5), 30);
        assertThat(sent).hasSize(1);
        assertThat(sent.get(0).payload().getMetricsList()).extracting(Metric::getAlias).containsExactly(2L);
    }

    @Test
    void offlineSpoolsThenReplaysHistoricalBeforeLive() {
        edge.newWill(0);
        edge.onConnected(0);
        edge.onState(true, 1, 1);
        edge.onSample(sample(100, 1.0f, 1), 100);
        sent.clear();
        events.clear();

        edge.onState(false, 2, 150);
        assertThat(edge.journal()).isEqualTo(VirtualEdge.Journal.HOLD);
        for (int i = 0; i < 5; i++) edge.onSample(sample(200 + i, 2.0f + i, 10 + i), 200 + i);
        assertThat(sent).isEmpty();
        assertThat(events).containsOnly("spool").hasSize(5);
        assertThat(edge.drain(300, 100)).isZero(); // offline 동안에는 재전송도 하지 않는다

        // 더 오래된 STATE는 무시
        edge.onState(true, 1, 310);
        assertThat(sent).isEmpty();

        edge.onState(true, 3, 400);
        assertThat(sent).extracting(Sent::type).containsExactly(MsgType.NBIRTH, MsgType.DBIRTH);
        assertThat(metric(sent.get(0).payload(), SysMetrics.sparkplugName(SysMetrics.JOURNAL_STATE)).getStringValue()).isEqualTo("REPLAY");
        assertThat(edge.journal()).isEqualTo(VirtualEdge.Journal.REPLAY);

        // 스풀이 남아 있는 동안 들어온 실시간 값은 순서를 지키려고 스풀 뒤에 붙는다
        sent.clear();
        edge.onSample(sample(500, 9.0f, 99), 500);
        assertThat(sent).isEmpty();

        assertThat(edge.drain(600, 4)).isEqualTo(4);
        assertThat(edge.drain(600, 4)).isEqualTo(2);
        assertThat(edge.journal()).isEqualTo(VirtualEdge.Journal.LIVE);
        assertThat(sent).hasSize(6);
        assertThat(sent).extracting(s -> s.payload().getTimestamp()).containsExactly(200L, 201L, 202L, 203L, 204L, 500L);
        for (int i = 0; i < 6; i++) {
            Payload p = sent.get(i).payload();
            assertThat(p.getSeq()).isEqualTo(2 + i);
            assertThat(p.getMetricsList()).allMatch(Metric::getIsHistorical);
            assertThat(p.getMetrics(0).getAlias()).isEqualTo(1);
            assertThat(p.getMetrics(0).getTimestamp()).isEqualTo(p.getTimestamp());
        }
        assertThat(sent.get(0).payload().getMetrics(0).getFloatValue()).isEqualTo(2.0f);
        assertThat(SparkplugCodec.getValue(sent.get(0).payload().getMetrics(1))).isEqualTo(10);

        // 다 비운 뒤에는 실시간
        sent.clear();
        edge.onSample(sample(700, 3.0f, 3), 700);
        assertThat(sent).hasSize(1);
        assertThat(sent.get(0).payload().getMetrics(0).getIsHistorical()).isFalse();
        assertThat(sent.get(0).payload().getSeq()).isEqualTo(8);
    }

    @Test
    void disconnectSpoolsAndReconnectBumpsBdSeq() throws Exception {
        edge.newWill(0);
        edge.onConnected(0);
        edge.onState(true, 1, 1);
        sent.clear();

        edge.onDisconnected();
        edge.onSample(sample(100, 1.0f, 1), 100);
        assertThat(sent).isEmpty();

        Payload will = SparkplugCodec.decode(edge.newWill(200));
        assertThat(SparkplugCodec.bdSeq(will)).isEqualTo(1L);
        edge.onConnected(200); // STATE는 이미 online이다
        assertThat(sent).extracting(Sent::type).containsExactly(MsgType.NBIRTH, MsgType.DBIRTH);
        assertThat(SparkplugCodec.bdSeq(sent.get(0).payload())).isEqualTo(1L);
        assertThat(edge.drain(300, 10)).isEqualTo(1);
        assertThat(sent.get(2).payload().getMetrics(0).getIsHistorical()).isTrue();

        // 구독 연결이 끊겨 STATE를 모르게 되면 멈춘다
        sent.clear();
        edge.onStateUnknown();
        edge.onSample(sample(400, 1.0f, 1), 400);
        edge.healthTick(400);
        assertThat(sent).isEmpty();
        assertThat(edge.journal()).isEqualTo(VirtualEdge.Journal.HOLD);
    }

    @Test
    void healthNdataOnlyWhenBorn() {
        edge.healthTick(10);
        assertThat(sent).isEmpty();
        edge.newWill(0);
        edge.onConnected(0);
        edge.onState(true, 1, 1);
        sent.clear();
        edge.healthTick(60_000);
        assertThat(sent).extracting(Sent::type).containsExactly(MsgType.NDATA);
        assertThat(sent.get(0).payload().getSeq()).isEqualTo(2);
        assertThat(sent.get(0).payload().getMetricsList()).allMatch(m -> m.getName().startsWith(SysMetrics.PREFIX));
    }
}
