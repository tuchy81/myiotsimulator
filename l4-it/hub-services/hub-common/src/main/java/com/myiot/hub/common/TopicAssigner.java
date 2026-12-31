package com.myiot.hub.common;

import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.common.PartitionInfo;
import org.apache.kafka.common.TopicPartition;

/**
 * 그룹 없이 토픽을 "표처럼" 읽을 때 쓰는 배정기 (C09 의 birth·registry.change). 조건에 맞는 토픽의 모든 파티션을 assign 한다.
 * 컨슈머 그룹을 쓰지 않으므로 인스턴스가 여럿이어도 저마다 전 파티션을 읽고, 컨테이너를 다시 만들어도 그룹이 남지 않는다.
 * <ul>
 *   <li>첫 배정: BEGINNING 이면 처음부터, END 이면 그 시점의 끝부터 (끝 위치는 배정할 때 바로 확정한다).</li>
 *   <li>그 뒤 {@link #refresh} 를 주기적으로 부르면 새 토픽(사이트 추가)·늘어난 파티션을 더한다. 새로 생긴 파티션은 항상 처음부터 읽는다
 *       (배정 뒤에 생긴 것이므로 빠뜨리면 안 된다). 이미 읽던 파티션의 위치는 그대로다. 없어진 토픽(사이트 폐기)은 뺀다.</li>
 * </ul>
 * 컨슈머 하나에 인스턴스 하나를 쓴다 (다시 연결하면 새로 만든다).
 */
public final class TopicAssigner {
    public enum Start { BEGINNING, END }

    private final Predicate<String> topics;
    private final Start initial;
    private Set<TopicPartition> known = Set.of();
    private boolean first = true;

    public TopicAssigner(Predicate<String> topics, Start initial) {
        this.topics = topics;
        this.initial = initial;
    }

    /** 지금 배정된 파티션. */
    public Set<TopicPartition> assigned() { return known; }

    /** 토픽 목록을 다시 보고 배정을 맞춘다. @return 이번에 새로 더한 파티션 (없으면 빈 집합) */
    public Set<TopicPartition> refresh(Consumer<String, byte[]> c) {
        Set<TopicPartition> now = new HashSet<>();
        for (Map.Entry<String, List<PartitionInfo>> e : c.listTopics(Duration.ofSeconds(15)).entrySet()) {
            if (!topics.test(e.getKey())) continue;
            for (PartitionInfo pi : e.getValue()) now.add(new TopicPartition(e.getKey(), pi.partition()));
        }
        boolean wasFirst = first;
        first = false;
        if (now.equals(known)) return Set.of();
        Set<TopicPartition> added = new HashSet<>(now);
        added.removeAll(known);
        c.assign(now);
        if (!added.isEmpty()) {
            if (wasFirst && initial == Start.END) {
                c.seekToEnd(added);
                for (TopicPartition tp : added) c.position(tp);   // seekToEnd 는 늦게 풀린다. 끝 위치를 지금 확정해 이 뒤의 변경을 놓치지 않는다
            } else {
                c.seekToBeginning(added);
            }
        }
        known = Set.copyOf(now);
        return added;
    }
}
