package com.myiot.kafkaarea.catalog;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** 카탈로그와 실제 클러스터의 토픽 차이 (스펙 05 §6.2 K3, S5-05). */
public final class CatalogDiff {
    public enum Kind {
        /** 카탈로그에 있는데 클러스터에 없음. 적용하면 만든다. */
        MISSING,
        /** 설정값이 다름. 적용하면 카탈로그 값으로 맞춘다. */
        CONFIG_DIFF,
        /** 실제 파티션이 카탈로그보다 적음. 늘릴 수만 있고, 승인(확인)이 있어야 적용한다. */
        PARTITION_INCREASE,
        /** 실제 파티션이 카탈로그보다 많음. 줄일 수 없으므로 카탈로그 파일을 고쳐야 한다. */
        PARTITION_EXCEEDS,
        /** 복제 계수가 기준과 다름. 자동 적용하지 않는다 (재할당 필요). */
        RF_DIFF,
        /** 카탈로그 밖 토픽 (손으로 만든 토픽). 지우지 않고 표시만 한다. */
        EXTRA
    }

    public record Drift(String topic, Kind kind, String key, String expected, String actual, boolean applicable,
                        boolean needsConfirm) {}

    private CatalogDiff() {}

    /** 내부 토픽("__"로 시작)은 비교하지 않는다. */
    public static List<Drift> topics(Collection<TopicSpec> expected, Collection<ActualTopic> actual) {
        Map<String, ActualTopic> act = new TreeMap<>();
        for (ActualTopic a : actual) if (!a.name().startsWith("__")) act.put(a.name(), a);
        Map<String, TopicSpec> exp = new LinkedHashMap<>();
        for (TopicSpec s : expected) exp.put(s.name(), s);

        List<Drift> out = new ArrayList<>();
        for (TopicSpec s : exp.values()) {
            ActualTopic a = act.get(s.name());
            if (a == null) {
                out.add(new Drift(s.name(), Kind.MISSING, null, s.partitions() + " partitions, RF " + s.replicationFactor(), null, true, false));
                continue;
            }
            if (a.partitions() < s.partitions()) {
                out.add(new Drift(s.name(), Kind.PARTITION_INCREASE, "partitions", String.valueOf(s.partitions()), String.valueOf(a.partitions()), true, true));
            } else if (a.partitions() > s.partitions()) {
                out.add(new Drift(s.name(), Kind.PARTITION_EXCEEDS, "partitions", String.valueOf(s.partitions()), String.valueOf(a.partitions()), false, false));
            }
            if (a.replicationFactor() != s.replicationFactor()) {
                out.add(new Drift(s.name(), Kind.RF_DIFF, "replication.factor", String.valueOf(s.replicationFactor()), String.valueOf(a.replicationFactor()), false, false));
            }
            s.configs().forEach((k, v) -> {
                String cur = a.configs() == null ? null : a.configs().get(k);
                if (!v.equals(cur)) out.add(new Drift(s.name(), Kind.CONFIG_DIFF, k, v, cur, true, false));
            });
        }
        for (ActualTopic a : act.values()) {
            if (!exp.containsKey(a.name())) {
                out.add(new Drift(a.name(), Kind.EXTRA, null, null, a.partitions() + " partitions, RF " + a.replicationFactor(), false, false));
            }
        }
        out.sort(Comparator.comparing(Drift::topic).thenComparing(Drift::kind));
        return out;
    }
}
