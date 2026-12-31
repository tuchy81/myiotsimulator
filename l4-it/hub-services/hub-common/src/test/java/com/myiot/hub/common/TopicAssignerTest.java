package com.myiot.hub.common;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.apache.kafka.clients.consumer.MockConsumer;
import org.apache.kafka.clients.consumer.OffsetResetStrategy;
import org.apache.kafka.common.PartitionInfo;
import org.apache.kafka.common.TopicPartition;
import org.junit.jupiter.api.Test;

/** B-07·B-08: 그룹 없이 전 파티션 assign, 처음/끝에서 시작, 토픽·파티션이 늘면 따라간다. */
class TopicAssignerTest {
    static final String B3 = "iiot.device.birth.HHI-D01-P03", B9 = "iiot.device.birth.HHI-D01-P99";

    static List<PartitionInfo> parts(String topic, int n) {
        List<PartitionInfo> l = new ArrayList<>();
        for (int i = 0; i < n; i++) l.add(new PartitionInfo(topic, i, null, null, null));
        return l;
    }

    static void offsets(MockConsumer<String, byte[]> c, String topic, int n, long end) {
        for (int i = 0; i < n; i++) {
            TopicPartition tp = new TopicPartition(topic, i);
            c.updateBeginningOffsets(Map.of(tp, 0L));
            c.updateEndOffsets(Map.of(tp, end));
        }
    }

    @Test
    void assignsEveryPartitionFromBeginningAndFollowsNewTopicsAndPartitions() {
        MockConsumer<String, byte[]> c = new MockConsumer<>(OffsetResetStrategy.EARLIEST);
        c.updatePartitions(B3, parts(B3, 2));
        c.updatePartitions("iiot.raw.HHI-D01-P03", parts("iiot.raw.HHI-D01-P03", 3));
        offsets(c, B3, 2, 7);
        TopicAssigner a = new TopicAssigner(t -> t.startsWith("iiot.device.birth."), TopicAssigner.Start.BEGINNING);
        Set<TopicPartition> added = a.refresh(c);
        assertEquals(Set.of(new TopicPartition(B3, 0), new TopicPartition(B3, 1)), added, "그룹 없이 그 토픽의 전 파티션");
        assertEquals(added, c.assignment());
        assertTrue(c.subscription().isEmpty(), "subscribe(그룹)가 아니라 assign");
        assertEquals(0, c.position(new TopicPartition(B3, 0)), "처음부터");
        assertTrue(a.refresh(c).isEmpty(), "바뀐 게 없으면 그대로");

        // 읽던 위치는 유지하고, 늘어난 파티션과 새 사이트 토픽만 처음부터 더한다
        c.seek(new TopicPartition(B3, 0), 5);
        c.updatePartitions(B3, parts(B3, 3));
        c.updatePartitions(B9, parts(B9, 1));
        offsets(c, B3, 3, 7);
        offsets(c, B9, 1, 4);
        added = a.refresh(c);
        assertEquals(Set.of(new TopicPartition(B3, 2), new TopicPartition(B9, 0)), added);
        assertEquals(5, c.position(new TopicPartition(B3, 0)), "이미 읽던 파티션의 위치는 그대로");
        assertEquals(0, c.position(new TopicPartition(B9, 0)));
        assertEquals(4, c.assignment().size());
    }

    @Test
    void endStartPinsThePositionAtAssignmentAndLaterPartitionsStartFromBeginning() {
        MockConsumer<String, byte[]> c = new MockConsumer<>(OffsetResetStrategy.EARLIEST);
        String t = "iiot.registry.change";
        TopicAssigner a = new TopicAssigner(t::equals, TopicAssigner.Start.END);
        assertTrue(a.refresh(c).isEmpty(), "토픽이 아직 없으면 배정 없음");
        assertTrue(c.assignment().isEmpty());

        MockConsumer<String, byte[]> c2 = new MockConsumer<>(OffsetResetStrategy.EARLIEST);
        c2.updatePartitions(t, parts(t, 2));
        offsets(c2, t, 2, 40);
        TopicAssigner a2 = new TopicAssigner(t::equals, TopicAssigner.Start.END);
        assertEquals(2, a2.refresh(c2).size());
        assertEquals(40, c2.position(new TopicPartition(t, 0)), "끝에서 시작 (기동 때의 전체 적재가 그 앞을 덮는다)");
        // 배정 뒤에 생긴 파티션은 처음부터 (그 안의 변경은 모두 적재 뒤의 것)
        c2.updatePartitions(t, parts(t, 3));
        offsets(c2, t, 3, 40);
        assertEquals(Set.of(new TopicPartition(t, 2)), a2.refresh(c2));
        assertEquals(0, c2.position(new TopicPartition(t, 2)));
        assertEquals(40, c2.position(new TopicPartition(t, 1)));
    }
}
