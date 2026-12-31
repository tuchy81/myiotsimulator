package com.myiot.site.bridge;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicLong;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.CooperativeStickyAssignor;
import org.apache.kafka.clients.consumer.MockConsumer;
import org.apache.kafka.clients.consumer.OffsetResetStrategy;
import org.apache.kafka.common.TopicPartition;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Compose 리더 선출 상태 기계 (B03). 컨슈머 그룹 배정 = 액티브, 회수·분실·하트비트 지연·failover = 스탠바이. */
class KafkaGroupLeaderElectorTest {
    static final String TOPIC = "iiot.bridge.leader.HHI-D01-P03";
    static final TopicPartition TP = new TopicPartition(TOPIC, 0);

    final AtomicLong now = new AtomicLong(1_000_000);
    final AtomicLong heartbeatAge = new AtomicLong(-1);
    final List<Boolean> changes = new ArrayList<>();
    final BridgeProperties.Ha ha = new BridgeProperties.Ha("kafka", "bridge-a", 15_000, 10_000, 3_000, 15_000);
    MockConsumer<byte[], byte[]> consumer;
    KafkaGroupLeaderElector le;

    @BeforeEach
    void setUp() {
        consumer = new MockConsumer<>(OffsetResetStrategy.LATEST);
        consumer.updateBeginningOffsets(Map.of(TP, 0L));
        consumer.updateEndOffsets(Map.of(TP, 0L));
        le = new KafkaGroupLeaderElector(TOPIC, "bridge-HHI-D01-P03-leader", ha, new BridgeEvents());
        le.clock = now::get;
        le.heartbeatAgeMs = heartbeatAge::get;
        le.asyncNotify = false;
        le.addListener(changes::add);
        le.bindConsumer(consumer);
    }

    @Test
    void consumerSettingsFollowB03() {
        Properties p = KafkaGroupLeaderElector.consumerProps(new Properties(), "bridge-S-leader", "bridge-a-leader", ha);
        assertEquals("bridge-S-leader", p.get(ConsumerConfig.GROUP_ID_CONFIG));
        assertEquals(10_000, p.get(ConsumerConfig.SESSION_TIMEOUT_MS_CONFIG));
        assertEquals(3_000, p.get(ConsumerConfig.HEARTBEAT_INTERVAL_MS_CONFIG));
        assertEquals(15_000, p.get(ConsumerConfig.MAX_POLL_INTERVAL_MS_CONFIG));
        assertEquals(CooperativeStickyAssignor.class.getName(), p.get(ConsumerConfig.PARTITION_ASSIGNMENT_STRATEGY_CONFIG));
    }

    @Test
    void standbyUntilPartitionAssignedThenActive() {
        le.step();
        assertEquals(java.util.Set.of(TOPIC), consumer.subscription());
        assertFalse(le.isLeader());
        consumer.rebalance(List.of(TP));
        assertTrue(le.isLeader());
        assertEquals(List.of(true), changes);
        le.step();
        assertTrue(le.isLeader());
    }

    @Test
    void revokedPartitionMeansStandbyImmediately() {
        le.step();
        consumer.rebalance(List.of(TP));
        consumer.rebalance(List.of());
        assertFalse(le.isLeader());
        assertEquals(List.of(true, false), changes);
    }

    @Test
    void failoverLeavesGroupAndRejoinsAfterHold() {
        le.step();
        consumer.rebalance(List.of(TP));
        assertEquals(409, new KafkaGroupLeaderElector(TOPIC, "g", ha, new BridgeEvents()).failover().httpStatus(), "시작 전에는 409");
        le.requestFailover();
        le.step();
        assertFalse(le.isLeader());
        assertTrue(consumer.subscription().isEmpty(), "그룹에서 빠진다 (unsubscribe)");
        now.addAndGet(14_999);
        le.step();
        assertTrue(consumer.subscription().isEmpty(), "대기 시간 동안은 다시 들어가지 않는다");
        now.addAndGet(1);
        le.step();
        assertEquals(java.util.Set.of(TOPIC), consumer.subscription(), "스탠바이로 다시 참여");
        assertFalse(le.isLeader(), "다시 들어가도 배정 전에는 스탠바이");
        assertEquals(List.of(true, false), changes);
    }

    @Test
    void staleHeartbeatDemotesAndRejoins() {
        le.step();
        consumer.rebalance(List.of(TP));
        heartbeatAge.set(8_000); // lease = session 10000 − heartbeat 3000 = 7000
        le.step();
        assertTrue(le.isLeader(), "리더가 된 직후 lease 시간 동안은 이전 하트비트 시각을 보지 않는다");
        now.addAndGet(7_001);
        le.step();
        assertFalse(le.isLeader(), "하트비트가 lease보다 오래되면 스스로 내려온다");
        assertTrue(consumer.subscription().isEmpty());
        now.addAndGet(1_000);
        heartbeatAge.set(1_000);
        le.step();
        assertEquals(java.util.Set.of(TOPIC), consumer.subscription());
        assertEquals(List.of(true, false), changes);
    }

    @Test
    void healthyHeartbeatKeepsLeadership() {
        le.step();
        consumer.rebalance(List.of(TP));
        heartbeatAge.set(3_000);
        for (int i = 0; i < 20; i++) {
            now.addAndGet(1_000);
            le.step();
        }
        assertTrue(le.isLeader());
        assertEquals(List.of(true), changes);
    }

    @Test
    void lostPartitionsDemote() {
        le.step();
        consumer.rebalance(List.of(TP));
        le.rebalanceListener().onPartitionsLost(List.of(TP));
        assertFalse(le.isLeader());
    }

    @Test
    void standbyRefusesFailover() {
        // running이 아니면 409, 스탠바이도 409 (액티브에 요청해야 한다)
        assertEquals(409, le.failover().httpStatus());
    }

    @Test
    void heartbeatMetricParsing() {
        assertEquals(-1, KafkaGroupLeaderElector.heartbeatAge(Map.of()));
    }
}
