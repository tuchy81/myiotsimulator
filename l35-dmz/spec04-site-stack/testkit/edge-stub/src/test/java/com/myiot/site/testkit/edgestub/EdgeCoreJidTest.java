package com.myiot.site.testkit.edgestub;

import static org.assertj.core.api.Assertions.assertThat;

import com.myiot.contracts.MsgType;
import com.myiot.contracts.Topics;
import com.myiot.contracts.payload.DataAck;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** B02: DDATA에 User Property jid(단조 증가)·tier(live|backfill), data/ack로 미확인 집합 정리, N-1 모드는 프로퍼티 없음. */
class EdgeCoreJidTest {
    private static final String G = "HHI-D01-P03";
    private static final String E = "STUB-EDGE-001";

    record Sent(MsgType type, Map<String, String> props) {}

    final List<Sent> sent = new ArrayList<>();

    EdgeCore core(boolean jid) {
        EdgeModel model = new EdgeModel(G, E, 2, 5);
        return new EdgeCore(model, new EdgePayloads(model), new EdgeCore.Transport() {
            @Override
            public void publish(String topic, byte[] payload, boolean qos1) {
                sent.add(new Sent(Topics.Sparkplug.parse(topic).orElseThrow().type(), Map.of()));
            }

            @Override
            public void publish(String topic, byte[] payload, boolean qos1, Map<String, String> up) {
                sent.add(new Sent(Topics.Sparkplug.parse(topic).orElseThrow().type(), up));
            }
        }, new EdgeCore.Settings(1000, 10_000, 5, 10_000, jid));
    }

    @Test
    void ddataCarriesMonotonicJidAndLiveTierBirthsDoNot() {
        EdgeCore c = core(true);
        c.newWill(0);
        c.onConnected();
        c.onState(true, 0, 0);
        c.tick(1000);
        c.tick(2000);
        assertThat(sent.stream().filter(s -> s.type() != MsgType.DDATA)).allMatch(s -> s.props().isEmpty());
        List<Long> jids = sent.stream().filter(s -> s.type() == MsgType.DDATA).map(s -> Long.parseLong(s.props().get("jid"))).toList();
        assertThat(jids).hasSize(4);
        for (int i = 1; i < jids.size(); i++) assertThat(jids.get(i)).isEqualTo(jids.get(i - 1) + 1);
        assertThat(sent.stream().filter(s -> s.type() == MsgType.DDATA)).allMatch(s -> "live".equals(s.props().get("tier")));
        assertThat(c.jidUnacked()).isEqualTo(4);

        c.onDataAck(new DataAck(1, E, List.of(new long[] {jids.get(0), jids.get(2)}), 3000, new DataAck.Backfill(true, 256)), 3000);
        assertThat(c.jidUnacked()).isEqualTo(1);
        assertThat(c.jidAcked()).isEqualTo(3);
        assertThat(c.acksReceived()).isEqualTo(1);
        @SuppressWarnings("unchecked")
        Map<String, Object> up = (Map<String, Object>) c.status().get("uplink");
        assertThat(up.get("backfillAllowed")).isEqualTo(true);
        assertThat(up.get("backfillMaxKBps")).isEqualTo(256);
    }

    @Test
    void replayedSamplesUseBackfillTier() {
        EdgeCore c = core(true);
        c.newWill(0);
        c.onConnected();
        c.onState(true, 0, 0);
        c.tick(1000);
        c.onState(false, 1, 1500);   // HOLD
        c.tick(2000);
        sent.clear();
        c.onState(true, 2, 2500);    // BIRTH → REPLAY
        c.tick(3000);
        List<String> tiers = sent.stream().filter(s -> s.type() == MsgType.DDATA).map(s -> s.props().get("tier")).toList();
        assertThat(tiers).contains("backfill", "live");
        assertThat(tiers.indexOf("backfill")).isLessThan(tiers.indexOf("live"));
    }

    @Test
    void n1ModeSendsNoUserProperties() {
        EdgeCore c = core(false);
        c.newWill(0);
        c.onConnected();
        c.onState(true, 0, 0);
        c.tick(1000);
        assertThat(sent).allMatch(s -> s.props().isEmpty());
        assertThat(c.jidUnacked()).isZero();
    }
}
