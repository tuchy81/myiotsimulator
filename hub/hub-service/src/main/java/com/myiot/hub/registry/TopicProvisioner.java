package com.myiot.hub.registry;

import com.myiot.contracts.KafkaTopics;
import com.myiot.hub.common.HubProperties;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.admin.AdminClient;
import org.apache.kafka.clients.admin.AlterConfigOp;
import org.apache.kafka.clients.admin.Config;
import org.apache.kafka.clients.admin.ConfigEntry;
import org.apache.kafka.common.config.ConfigResource;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.admin.TopicDescription;
import org.apache.kafka.common.config.TopicConfig;
import org.springframework.kafka.core.KafkaAdmin;
import org.springframework.stereotype.Component;

/** 토픽 생성·검증 (01-hub-kafka §1.2). 자동 생성은 꺼져 있으므로 허브가 만든다. */
@Component
public class TopicProvisioner {
    public record TopicSpec(String name, int partitions, Map<String, String> configs) {}

    public record Result(String topic, String status, String detail) {}

    private static final long DAY = Duration.ofDays(1).toMillis();
    private final KafkaAdmin kafkaAdmin;
    private final short rf;

    public TopicProvisioner(KafkaAdmin kafkaAdmin, HubProperties props) {
        this.kafkaAdmin = kafkaAdmin;
        this.rf = (short) Math.max(1, props.replicationFactor());
    }

    public static List<TopicSpec> commonTopics() {
        return List.of(
                new TopicSpec(KafkaTopics.LIFECYCLE, 6, retention(30)),
                new TopicSpec(KafkaTopics.HEALTH, 3, retention(7)),
                new TopicSpec(KafkaTopics.CMD_RESULT, 3, retention(30)),
                new TopicSpec(KafkaTopics.DEVICE_STATE, 3, Map.of(TopicConfig.CLEANUP_POLICY_CONFIG, TopicConfig.CLEANUP_POLICY_COMPACT)),
                new TopicSpec(KafkaTopics.CMD_AUDIT, 3, retention(365)));
    }

    public static List<TopicSpec> siteTopics(String site) {
        return List.of(
                new TopicSpec(KafkaTopics.raw(site), 6, retention(7)),
                new TopicSpec(KafkaTopics.cmdRequest(site), 3, retention(1)),
                new TopicSpec(KafkaTopics.std(site), 6, retention(30)),
                new TopicSpec(KafkaTopics.dlq(site), 3, retention(14)));
    }

    private static Map<String, String> retention(int days) {
        return Map.of(TopicConfig.RETENTION_MS_CONFIG, String.valueOf(days * DAY));
    }

    /** 없는 토픽은 만들고, 있는 토픽은 파티션 수만 검증한다. */
    public List<Result> ensure(List<TopicSpec> specs) {
        List<Result> out = new ArrayList<>();
        try (AdminClient admin = AdminClient.create(kafkaAdmin.getConfigurationProperties())) {
            Set<String> existing = admin.listTopics().names().get(10, TimeUnit.SECONDS);
            List<NewTopic> create = new ArrayList<>();
            List<String> check = new ArrayList<>();
            for (TopicSpec s : specs) {
                if (existing.contains(s.name())) check.add(s.name());
                else create.add(new NewTopic(s.name(), s.partitions(), rf).configs(s.configs()));
            }
            if (!create.isEmpty()) {
                var r = admin.createTopics(create);
                for (NewTopic t : create) {
                    try {
                        r.values().get(t.name()).get(15, TimeUnit.SECONDS);
                        out.add(new Result(t.name(), "CREATED", t.numPartitions() + " partitions, RF " + rf));
                    } catch (Exception e) {
                        out.add(new Result(t.name(), "FAILED", rootMessage(e)));
                    }
                }
            }
            if (!check.isEmpty()) {
                Map<String, TopicDescription> d = admin.describeTopics(check).allTopicNames().get(10, TimeUnit.SECONDS);
                List<ConfigResource> res = check.stream().map(n -> new ConfigResource(ConfigResource.Type.TOPIC, n)).toList();
                Map<ConfigResource, Config> current = admin.describeConfigs(res).all().get(10, TimeUnit.SECONDS);
                for (TopicSpec s : specs) {
                    TopicDescription td = d.get(s.name());
                    if (td == null) continue;
                    int p = td.partitions().size();
                    // 보존·정리 정책이 다르면 맞춘다 (다른 주체가 기본값으로 먼저 만든 경우)
                    Config cur = current.get(new ConfigResource(ConfigResource.Type.TOPIC, s.name()));
                    List<AlterConfigOp> ops = new ArrayList<>();
                    s.configs().forEach((k, v) -> {
                        ConfigEntry e = cur == null ? null : cur.get(k);
                        if (e == null || !v.equals(e.value())) ops.add(new AlterConfigOp(new ConfigEntry(k, v), AlterConfigOp.OpType.SET));
                    });
                    String fixed = "";
                    if (!ops.isEmpty()) {
                        try {
                            admin.incrementalAlterConfigs(Map.of(new ConfigResource(ConfigResource.Type.TOPIC, s.name()), ops)).all().get(10, TimeUnit.SECONDS);
                            fixed = ", configs updated";
                        } catch (Exception e) {
                            fixed = ", config update failed: " + rootMessage(e);
                        }
                    }
                    out.add(new Result(s.name(), p == s.partitions() ? (fixed.isEmpty() ? "OK" : "UPDATED") : "MISMATCH",
                            (p == s.partitions() ? p + " partitions" : "expected " + s.partitions() + " partitions, found " + p) + fixed));
                }
            }
        } catch (Exception e) {
            for (TopicSpec s : specs) out.add(new Result(s.name(), "FAILED", rootMessage(e)));
        }
        return out;
    }

    public static boolean allOk(List<Result> r) {
        return r.stream().noneMatch(x -> x.status().equals("FAILED"));
    }

    static String rootMessage(Throwable e) {
        Throwable t = e;
        while (t.getCause() != null) t = t.getCause();
        return t.getClass().getSimpleName() + ": " + t.getMessage();
    }
}
