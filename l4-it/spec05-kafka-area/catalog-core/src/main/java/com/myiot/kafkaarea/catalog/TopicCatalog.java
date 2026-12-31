package com.myiot.kafkaarea.catalog;

import com.myiot.contracts.IdRules;
import com.myiot.contracts.KafkaTopics;
import com.myiot.contracts.Yaml;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 토픽 카탈로그 `catalog/topics.yaml` (스펙 05 §4). */
public record TopicCatalog(String contractVer, List<TopicDef> shared, List<TopicDef> perSite) {
    public static final String SITE_VAR = "{site}";
    private static final Set<String> SHARED_NAMES = Set.of(KafkaTopics.LIFECYCLE, KafkaTopics.HEALTH,
            KafkaTopics.DEVICE_STATE, KafkaTopics.SHADOW_REPORTED, KafkaTopics.CMD_RESULT, KafkaTopics.CMD_AUDIT,
            KafkaTopics.UNS_STATE, KafkaTopics.REGISTRY_CHANGE);

    public record TopicDef(String name, int partitions, String retention, String cleanup) {}

    public TopicCatalog {
        shared = shared == null ? List.of() : List.copyOf(shared);
        perSite = perSite == null ? List.of() : List.copyOf(perSite);
    }

    public static TopicCatalog parse(String yaml) {
        TopicCatalog c = Yaml.read(yaml, TopicCatalog.class);
        c.validate();
        return c;
    }

    public static TopicCatalog load(Path file) throws IOException {
        return parse(Files.readString(file));
    }

    /** 형식 검사. 토픽 이름은 계약 라이브러리(KafkaTopics)가 아는 것이어야 한다. */
    public void validate() {
        if (contractVer == null || contractVer.isBlank()) throw new IllegalArgumentException("topics.yaml: contractVer missing");
        for (TopicDef d : shared) {
            check(d);
            if (d.name().contains(SITE_VAR)) throw new IllegalArgumentException("shared topic must not contain {site}: " + d.name());
            if (!SHARED_NAMES.contains(d.name())) throw new IllegalArgumentException("shared topic is not in the contract (KafkaTopics): " + d.name());
        }
        for (TopicDef d : perSite) {
            check(d);
            if (!d.name().endsWith(SITE_VAR)) throw new IllegalArgumentException("perSite topic must end with {site}: " + d.name());
            String prefix = d.name().substring(0, d.name().length() - SITE_VAR.length());
            if (!KafkaTopics.PER_SITE_PREFIXES.contains(prefix)) {
                throw new IllegalArgumentException("perSite topic is not in the contract (KafkaTopics): " + d.name());
            }
        }
    }

    private static void check(TopicDef d) {
        if (d.name() == null || d.name().isBlank()) throw new IllegalArgumentException("topic name missing");
        if (d.partitions() <= 0) throw new IllegalArgumentException(d.name() + ": partitions must be > 0");
        if (!"delete".equals(d.cleanup()) && !"compact".equals(d.cleanup())) {
            throw new IllegalArgumentException(d.name() + ": cleanup must be delete or compact");
        }
        if ("delete".equals(d.cleanup()) && d.retention() == null) throw new IllegalArgumentException(d.name() + ": retention missing");
        if (d.retention() != null) Retention.toMillis(d.retention());
    }

    public List<TopicSpec> sharedTopics(short rf) {
        List<TopicSpec> out = new ArrayList<>();
        for (TopicDef d : shared) out.add(spec(d.name(), d, rf));
        return out;
    }

    /** 사이트 하나의 토픽 (v1.1: 8개, B03 리더 선출 토픽 포함). */
    public List<TopicSpec> siteTopics(String site, short rf) {
        IdRules.requireNodeId(site, "site");
        List<TopicSpec> out = new ArrayList<>();
        for (TopicDef d : perSite) out.add(spec(d.name().replace(SITE_VAR, site), d, rf));
        return out;
    }

    /** 공용 토픽 + 주어진 사이트들의 토픽. */
    public List<TopicSpec> expand(Collection<String> sites, short rf) {
        List<TopicSpec> out = new ArrayList<>(sharedTopics(rf));
        for (String s : sites) out.addAll(siteTopics(s, rf));
        return out;
    }

    private static TopicSpec spec(String name, TopicDef d, short rf) {
        Map<String, String> cfg = new LinkedHashMap<>();
        cfg.put("cleanup.policy", d.cleanup());
        if (d.retention() != null) cfg.put("retention.ms", String.valueOf(Retention.toMillis(d.retention())));
        return new TopicSpec(name, d.partitions(), rf, cfg);
    }
}
