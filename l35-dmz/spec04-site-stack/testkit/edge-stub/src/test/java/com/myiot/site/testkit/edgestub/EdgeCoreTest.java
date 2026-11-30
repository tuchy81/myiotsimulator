package com.myiot.site.testkit.edgestub;

import static org.assertj.core.api.Assertions.assertThat;

import com.myiot.contracts.MsgType;
import com.myiot.contracts.SysMetrics;
import com.myiot.contracts.Topics;
import com.myiot.contracts.payload.Quality;
import com.myiot.contracts.sparkplug.SparkplugCodec;
import java.util.ArrayList;
import java.util.List;
import org.eclipse.tahu.protobuf.SparkplugBProto.DataType;
import org.eclipse.tahu.protobuf.SparkplugBProto.Payload;
import org.eclipse.tahu.protobuf.SparkplugBProto.Payload.Metric;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class EdgeCoreTest {
    private static final String G = "HHI-D01-P03";
    private static final String E = "STUB-EDGE-001";

    record Sent(MsgType type, String device, Payload payload) {}

    private final List<Sent> sent = new ArrayList<>();
    private EdgeModel model;
    private EdgePayloads payloads;
    private EdgeCore core;

    @BeforeEach
    void setUp() {
        init(2, 10, 5, 10_000);
    }

    private void init(int devices, int tags, int replayFactor, int bufferMax) {
        sent.clear();
        model = new EdgeModel(G, E, devices, tags);
        payloads = new EdgePayloads(model);
        core = new EdgeCore(model, payloads, (topic, payload, qos1) -> {
            try {
                var t = Topics.Sparkplug.parse(topic).orElseThrow();
                sent.add(new Sent(t.type(), t.deviceId(), SparkplugCodec.decode(payload)));
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }, new EdgeCore.Settings(1000, 10_000, replayFactor, bufferMax));
    }

    private Payload connectAndGoOnline(long now) throws Exception {
        Payload will = SparkplugCodec.decode(core.newWill(now));
        core.onConnected();
        core.onState(true, now, now);
        return will;
    }

    private static Metric metric(Payload p, String name) {
        return p.getMetricsList().stream().filter(m -> m.getName().equals(name)).findFirst().orElseThrow();
    }

    @Test
    void birthSequenceAndPayloadShape() throws Exception {
        Payload will = connectAndGoOnline(1000);
        assertThat(sent).extracting(Sent::type).containsExactly(MsgType.NBIRTH, MsgType.DBIRTH, MsgType.DBIRTH);

        Payload nbirth = sent.get(0).payload();
        assertThat(nbirth.getSeq()).isZero();
        assertThat(SparkplugCodec.bdSeq(nbirth)).isEqualTo(0L);
        // Will(NDEATH)의 bdSeq는 NBIRTH와 같고, seq는 없다 (스펙 00 §5.1)
        assertThat(SparkplugCodec.bdSeq(will)).isEqualTo(SparkplugCodec.bdSeq(nbirth));
        assertThat(will.hasSeq()).isFalse();
        assertThat(metric(nbirth, SparkplugCodec.REBIRTH).getBooleanValue()).isFalse();
        assertThat(metric(nbirth, SysMetrics.sparkplugName(SysMetrics.JOURNAL_STATE)).getStringValue()).isEqualTo("LIVE");
        for (String k : List.of(SysMetrics.CERT_DAYS_LEFT, SysMetrics.CONTRACT_VER, SysMetrics.AGENT_VER, SysMetrics.DEPLOY_REV,
                SysMetrics.BUFFER_BYTES, SysMetrics.CPU_PCT, SysMetrics.MEM_PCT, SysMetrics.DISK_PCT)) {
            assertThat(metric(nbirth, SysMetrics.sparkplugName(k)).hasDatatype()).as(k).isTrue();
        }

        Payload dbirth = sent.get(1).payload();
        assertThat(sent.get(1).device()).isEqualTo("DEV-01");
        assertThat(dbirth.getSeq()).isEqualTo(1);
        assertThat(sent.get(2).payload().getSeq()).isEqualTo(2);
        assertThat(dbirth.getMetricsCount()).isEqualTo(10);
        Metric first = dbirth.getMetrics(0);
        assertThat(first.getName()).isEqualTo("t/0001");
        assertThat(first.getAlias()).isEqualTo(1);
        assertThat(first.getDatatype()).isEqualTo(DataType.Float.getNumber());
        assertThat(SparkplugCodec.engUnit(first)).isEqualTo("V");
        assertThat(dbirth.getMetrics(3).getDatatype()).isEqualTo(DataType.Int32.getNumber());
        assertThat(dbirth.getMetrics(6).getDatatype()).isEqualTo(DataType.Boolean.getNumber());
        assertThat(dbirth.getMetrics(9).getDatatype()).isEqualTo(DataType.String.getNumber());
        // 두 번째 장치의 alias는 겹치지 않는다
        assertThat(sent.get(2).payload().getMetrics(0).getAlias()).isEqualTo(11);
    }

    @Test
    void dataUsesAliasOnlyWithQualityAndTimestamp() throws Exception {
        connectAndGoOnline(1000);
        sent.clear();
        core.tick(2000);
        assertThat(sent).extracting(Sent::type).containsExactly(MsgType.DDATA, MsgType.DDATA);
        Payload d = sent.get(0).payload();
        assertThat(d.getSeq()).isEqualTo(3);
        assertThat(d.getTimestamp()).isEqualTo(2000);
        assertThat(d.getMetricsCount()).isEqualTo(10);
        for (int i = 0; i < 10; i++) {
            Metric m = d.getMetrics(i);
            assertThat(m.hasName()).isFalse();
            assertThat(m.getAlias()).isEqualTo(i + 1);
            assertThat(m.getTimestamp()).isEqualTo(2000);
            assertThat(m.getIsHistorical()).isFalse();
            assertThat(SparkplugCodec.quality(m)).isEqualTo(Quality.GOOD);
            assertThat(m.getProperties().getKeysList()).containsExactly(SparkplugCodec.PROP_QUALITY);
            assertThat(SparkplugCodec.getValue(m)).isEqualTo(EdgeModel.value(model.tags.get(i), 1));
        }
        assertThat(d.getMetrics(0).getValueCase()).isEqualTo(Metric.ValueCase.FLOAT_VALUE);
        assertThat(d.getMetrics(3).getValueCase()).isEqualTo(Metric.ValueCase.INT_VALUE);
        assertThat(d.getMetrics(6).getValueCase()).isEqualTo(Metric.ValueCase.BOOLEAN_VALUE);
        assertThat(d.getMetrics(9).getValueCase()).isEqualTo(Metric.ValueCase.STRING_VALUE);
    }

    @Test
    void seqWrapsAt255AndResetsOnBirth() throws Exception {
        init(1, 3, 5, 1000);
        connectAndGoOnline(0); // NBIRTH 0, DBIRTH 1
        sent.clear();
        for (int i = 0; i < 300; i++) core.tick(1000 + i);
        for (int i = 0; i < 300; i++) assertThat(sent.get(i).payload().getSeq()).isEqualTo((2 + i) % 256);
        assertThat(sent.stream().map(s -> s.payload().getSeq()).max(Long::compare).orElseThrow()).isEqualTo(255L);

        // Rebirth: 같은 bdSeq, seq는 0부터 (스펙 00 §5.3, §5.4)
        sent.clear();
        core.onRebirthRequest(5000);
        assertThat(sent).extracting(Sent::type).containsExactly(MsgType.NBIRTH, MsgType.DBIRTH);
        assertThat(sent.get(0).payload().getSeq()).isZero();
        assertThat(SparkplugCodec.bdSeq(sent.get(0).payload())).isEqualTo(0L);
        assertThat(sent.get(1).payload().getSeq()).isEqualTo(1);
        core.tick(6000);
        assertThat(sent.get(2).payload().getSeq()).isEqualTo(2);
    }

    @Test
    void seqGapInjectionSkipsOnce() throws Exception {
        init(1, 3, 5, 1000);
        connectAndGoOnline(0);
        core.tick(1000); // seq 2
        core.skipSeq(2);
        sent.clear();
        core.tick(2000);
        core.tick(3000);
        assertThat(sent.get(0).payload().getSeq()).isEqualTo(5);
        assertThat(sent.get(1).payload().getSeq()).isEqualTo(6);
    }

    @Test
    void nothingIsPublishedUntilStateOnline() throws Exception {
        core.newWill(0);
        core.onConnected();
        core.tick(1000);
        core.healthTick(1000);
        assertThat(sent).isEmpty();
        assertThat(core.journal()).isEqualTo(EdgeCore.Journal.HOLD);
        assertThat(core.buffered()).isEqualTo(2);

        core.onState(false, 500, 1500);
        core.tick(2000);
        assertThat(sent).isEmpty();

        // 더 오래된 timestamp의 STATE는 무시한다
        core.onState(true, 100, 2500);
        assertThat(sent).isEmpty();

        core.onState(true, 600, 3000);
        assertThat(sent).extracting(Sent::type).containsExactly(MsgType.NBIRTH, MsgType.DBIRTH, MsgType.DBIRTH);
        assertThat(core.journal()).isEqualTo(EdgeCore.Journal.REPLAY);
    }

    @Test
    void stateOfflineStopsPublishingAndBuffers() throws Exception {
        connectAndGoOnline(0);
        core.tick(1000);
        sent.clear();
        core.onState(false, 10, 1500);
        assertThat(core.journal()).isEqualTo(EdgeCore.Journal.HOLD);
        core.tick(2000);
        core.tick(3000);
        core.healthTick(3000);
        assertThat(sent).isEmpty();
        // 직전 10초분(1 tick × 2장치) + 멈춘 동안 2 tick × 2장치
        assertThat(core.buffered()).isEqualTo(6);
    }

    @Test
    void replayIsHistoricalRateCappedAndOrdered() throws Exception {
        init(2, 4, 5, 10_000);
        connectAndGoOnline(0);
        for (int i = 1; i <= 3; i++) core.tick(i * 1000L);
        core.onDisconnected(3500);
        assertThat(core.journal()).isEqualTo(EdgeCore.Journal.HOLD);
        for (int i = 4; i <= 23; i++) core.tick(i * 1000L); // 20 tick 동안 끊김
        int backlog = core.buffered();
        assertThat(backlog).isEqualTo((3 + 20) * 2);

        sent.clear();
        Payload will = connectAndGoOnline(24_000);
        assertThat(SparkplugCodec.bdSeq(will)).isEqualTo(1L); // 재접속마다 bdSeq 증가
        assertThat(SparkplugCodec.bdSeq(sent.get(0).payload())).isEqualTo(1L);
        assertThat(core.journal()).isEqualTo(EdgeCore.Journal.REPLAY);
        // BIRTH 직후에는 재전송을 쏟아 내지 않는다: tick마다 나눠 보낸다
        assertThat(sent).hasSize(3);

        long lastHistTs = 0;
        int totalHist = 0;
        int ticks = 0;
        while (core.journal() == EdgeCore.Journal.REPLAY) {
            sent.clear();
            core.tick(25_000 + ticks * 1000L);
            ticks++;
            List<Sent> hist = sent.stream().filter(s -> s.payload().getMetrics(0).getIsHistorical()).toList();
            List<Sent> live = sent.stream().filter(s -> !s.payload().getMetrics(0).getIsHistorical()).toList();
            // 실시간(장치 2건)의 5배 이하 (스펙 00 §5.4)
            assertThat(hist.size()).isLessThanOrEqualTo(5 * 2);
            assertThat(live).hasSize(2);
            for (Sent s : hist) {
                assertThat(s.type()).isEqualTo(MsgType.DDATA);
                assertThat(s.payload().getMetricsList()).allMatch(Metric::getIsHistorical);
                assertThat(s.payload().getTimestamp()).isGreaterThanOrEqualTo(lastHistTs); // 오래된 것부터
                assertThat(s.payload().getTimestamp()).isLessThan(24_000);
                lastHistTs = s.payload().getTimestamp();
            }
            totalHist += hist.size();
        }
        assertThat(totalHist).isEqualTo(backlog);
        assertThat(ticks).isEqualTo((int) Math.ceil(backlog / 10.0));
        assertThat(core.buffered()).isZero();
        assertThat(core.journal()).isEqualTo(EdgeCore.Journal.LIVE);
    }

    @Test
    void rewindOnlyCoversLastTenSeconds() throws Exception {
        init(1, 2, 5, 10_000);
        connectAndGoOnline(0);
        for (int i = 1; i <= 30; i++) core.tick(i * 1000L);
        core.onDisconnected(30_500);
        // 20.5초 이후에 보낸 것만: 21..30초 = 10건
        assertThat(core.buffered()).isEqualTo(10);
    }

    @Test
    void bufferIsBounded() throws Exception {
        init(1, 2, 5, 5);
        core.newWill(0);
        core.onConnected();
        for (int i = 1; i <= 8; i++) core.tick(i * 1000L);
        assertThat(core.buffered()).isEqualTo(5);
        assertThat(core.status().get("bufferDropped")).isEqualTo(3L);
    }

    @Test
    void healthNdataCarriesSysMetrics() throws Exception {
        connectAndGoOnline(0);
        sent.clear();
        core.healthTick(60_000);
        assertThat(sent).extracting(Sent::type).containsExactly(MsgType.NDATA);
        Payload p = sent.get(0).payload();
        assertThat(p.getSeq()).isEqualTo(3);
        assertThat(p.getMetricsList()).allMatch(m -> m.getName().startsWith(SysMetrics.PREFIX));
        assertThat(metric(p, SysMetrics.sparkplugName(SysMetrics.JOURNAL_STATE)).getStringValue()).isIn(SysMetrics.JOURNAL_STATES);
    }
}
