package com.myiot.site.bridge;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.hivemq.client.mqtt.datatypes.MqttTopic;
import com.hivemq.client.mqtt.mqtt5.datatypes.Mqtt5UserProperties;
import com.hivemq.client.mqtt.mqtt5.message.publish.Mqtt5Publish;
import com.myiot.contracts.KafkaHeaderNames;
import com.myiot.contracts.KafkaTopics;
import com.myiot.contracts.MsgType;
import com.myiot.contracts.Topics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.header.Header;
import org.eclipse.tahu.protobuf.SparkplugBProto.Payload;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * B02 상향 처리: jid·tier → Kafka 헤더, Kafka 성공 뒤 ack, BIRTH 없는 DDATA는 발행·ack 안 함 + 재정렬 대기 뒤 Rebirth,
 * N-1(jid 없음) DDATA는 지금처럼 처리하고 ack 없음.
 */
class BirthlessDdataTest {
    static final String SITE = "HHI-D01-P03";
    static final String E = "WELD-EDGE-012";

    final AtomicLong now = new AtomicLong(5_000_000);
    final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    final List<String> rebirths = new ArrayList<>();
    final List<String> ackTopics = new ArrayList<>();
    final List<String> ackBodies = new ArrayList<>();
    KafkaUplink kafka;
    EdgeSessions sessions;
    DataAckAggregator acks;
    UplinkRouter router;
    int seq;

    @BeforeEach
    void setUp() {
        BridgeProperties props = new BridgeProperties(SITE, null, "mqtts://localhost:8884", "c", "k", "ca", "t", 1000, 60_000, 5000, 10_000,
                new BridgeProperties.Kafka("p", "c", "k"), null, null);
        BridgeEvents events = new BridgeEvents();
        kafka = new KafkaUplink(props, events, meters);
        sessions = new EdgeSessions(60_000, 5_000, (edge, ts) -> rebirths.add(edge), events, meters, now::get);
        BackfillGovernor gov = new BackfillGovernor(props.uplink(), now::get, meters);
        acks = new DataAckAggregator(SITE, 1000, 1000, (topic, payload) -> {
            ackTopics.add(topic);
            ackBodies.add(new String(payload, StandardCharsets.UTF_8));
            return true;
        }, gov, now::get, meters);
        router = new UplinkRouter(props, kafka, sessions, meters, new MessageTrace(60_000, now::get), acks, gov, events);
    }

    Mqtt5Publish publish(MsgType type, String device, String jid, String tier) {
        String topic = device == null ? Topics.Sparkplug.node(SITE, type, E) : Topics.Sparkplug.device(SITE, type, E, device);
        Payload.Builder pb = Payload.newBuilder().setTimestamp(now.get()).setSeq(seq++ % 256);
        if (type == MsgType.NBIRTH) pb.setSeq(0);
        Mqtt5Publish p = mock(Mqtt5Publish.class);
        when(p.getTopic()).thenReturn(MqttTopic.of(topic));
        when(p.getPayloadAsBytes()).thenReturn(pb.build().toByteArray());
        var up = Mqtt5UserProperties.builder();
        if (jid != null) up.add("jid", jid);
        if (tier != null) up.add("tier", tier);
        when(p.getUserProperties()).thenReturn(up.build());
        return p;
    }

    void birth() {
        seq = 0;
        router.handle(publish(MsgType.NBIRTH, null, null, null));
        router.handle(publish(MsgType.DBIRTH, "PLC-03", null, null));
        drain();
    }

    /** 큐의 레코드를 Kafka 성공으로 처리한다. 마지막 묶음의 레코드를 돌려준다. */
    List<ProducerRecord<String, byte[]>> drain() {
        List<ProducerRecord<String, byte[]>> last = List.of();
        KafkaUplink.Pending p;
        while ((p = kafka.pollQueued()) != null) {
            last = p.records();
            p.onDone().run();
        }
        return last;
    }

    static String header(ProducerRecord<String, byte[]> r, String name) {
        Header h = r.headers().lastHeader(name);
        return h == null ? null : new String(h.value(), StandardCharsets.UTF_8);
    }

    @Test
    void jidAndTierBecomeKafkaHeadersAndAckFollowsKafkaSuccess() {
        birth();
        Mqtt5Publish p = publish(MsgType.DDATA, "PLC-03", "1001-1050,1063", "live");
        router.handle(p);
        verify(p, never()).acknowledge();
        acks.flush();
        assertTrue(ackTopics.isEmpty(), "Kafka 성공 전에는 ack 집합에 들어가지 않는다");
        List<ProducerRecord<String, byte[]>> recs = drain();
        assertEquals(1, recs.size());
        assertEquals(KafkaTopics.raw(SITE), recs.get(0).topic());
        assertEquals("1001-1050,1063", header(recs.get(0), KafkaHeaderNames.JID));
        assertEquals("live", header(recs.get(0), KafkaHeaderNames.TIER));
        verify(p).acknowledge();
        acks.flush();
        assertTrue(ackTopics.isEmpty(), "병합 창(1초) 동안은 같은 jid의 조각이 더 올 수 있다");
        now.addAndGet(1000);
        acks.flush();
        assertEquals(List.of("iiot/v1/" + SITE + "/" + E + "/data/ack"), ackTopics);
        assertTrue(ackBodies.get(0).contains("\"ranges\":[[1001,1050],[1063,1063]]"), ackBodies.get(0));
    }

    @Test
    void ddataWithJidBeforeBirthIsNeitherPublishedNorAckedAndRebirthAfterReorderWait() {
        Mqtt5Publish p = publish(MsgType.DDATA, "PLC-03", "7-9", "live");
        router.handle(p);
        verify(p).acknowledge(); // MQTT PUBACK(QoS 0이면 의미 없음)만 하고
        assertNull(kafka.pollQueued(), "Kafka로 보내지 않는다");
        now.addAndGet(1000);
        acks.flush();
        assertTrue(ackTopics.isEmpty(), "ack하지 않는다");
        assertEquals(1.0, meters.get("iiot.bridge.ddata.without.birth").counter().count());
        assertTrue(rebirths.isEmpty(), "재정렬 대기 5초 동안은 Rebirth를 보내지 않는다");
        now.addAndGet(3_999); // 처음 DDATA 뒤 4.999초
        router.handle(publish(MsgType.DDATA, "PLC-03", "10", "live"));
        assertTrue(rebirths.isEmpty());
        now.addAndGet(1);
        sessions.tick();
        assertEquals(List.of(E), rebirths, "대기가 끝나면 Rebirth 1회");
        now.addAndGet(10_000);
        router.handle(publish(MsgType.DDATA, "PLC-03", "11", "live"));
        sessions.tick();
        assertEquals(List.of(E), rebirths, "60초 제한");
    }

    @Test
    void birthArrivingWithinReorderWaitCancelsRebirth() {
        router.handle(publish(MsgType.DDATA, "PLC-03", "7", "live"));
        now.addAndGet(2_000);
        birth();
        now.addAndGet(10_000);
        sessions.tick();
        assertTrue(rebirths.isEmpty());
        router.handle(publish(MsgType.DDATA, "PLC-03", "8", "live"));
        assertEquals(1, drain().size(), "BIRTH 뒤에는 정상 처리");
    }

    @Test
    void ddataForDeviceWithoutDbirthIsDropped() {
        birth();
        router.handle(publish(MsgType.DDATA, "PLC-99", "20", "live"));
        assertNull(kafka.pollQueued());
        assertEquals(1.0, meters.get("iiot.bridge.ddata.without.birth").counter().count());
    }

    @Test
    void ddataWithoutJidIsProcessedAsBeforeAndNotAcked() {
        // N-1 엣지: BIRTH 전이어도 지금처럼 보낸다(저널이 없어 버리면 유실). ack은 없다
        router.handle(publish(MsgType.DDATA, "PLC-03", null, null));
        List<ProducerRecord<String, byte[]>> recs = drain();
        assertEquals(1, recs.size());
        assertNull(header(recs.get(0), KafkaHeaderNames.JID));
        assertNull(header(recs.get(0), KafkaHeaderNames.TIER));
        birth();
        router.handle(publish(MsgType.DDATA, "PLC-03", null, null));
        assertEquals(1, drain().size());
        now.addAndGet(1000);
        acks.flush();
        assertTrue(ackTopics.isEmpty());
    }

    @Test
    void malformedJidIsTreatedAsMissing() {
        birth();
        router.handle(publish(MsgType.DDATA, "PLC-03", "abc", "live"));
        List<ProducerRecord<String, byte[]>> recs = drain();
        assertEquals(1, recs.size());
        assertNull(header(recs.get(0), KafkaHeaderNames.JID));
        now.addAndGet(1000);
        acks.flush();
        assertTrue(ackTopics.isEmpty());
    }

    @Test
    void chunkOfSameJidDroppedForMissingBirthPoisonsTheJid() {
        birth();
        // 같은 jid 500의 두 조각: PLC-03(BIRTH 있음) 조각은 Kafka로, PLC-99(DBIRTH 없음) 조각은 버려진다
        router.handle(publish(MsgType.DDATA, "PLC-03", "500", "live"));
        router.handle(publish(MsgType.DDATA, "PLC-99", "500", "live"));
        assertEquals(1, drain().size());
        now.addAndGet(1000);
        acks.flush();
        assertTrue(ackTopics.isEmpty(), "조각 하나라도 버렸으면 그 jid는 ack하지 않는다");
    }
}
