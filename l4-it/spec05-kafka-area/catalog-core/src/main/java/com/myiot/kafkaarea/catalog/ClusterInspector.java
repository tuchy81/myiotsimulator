package com.myiot.kafkaarea.catalog;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AlterConfigOp;
import org.apache.kafka.clients.admin.ConfigEntry;
import org.apache.kafka.clients.admin.NewPartitions;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.admin.TopicDescription;
import org.apache.kafka.common.acl.AclBinding;
import org.apache.kafka.common.acl.AclBindingFilter;
import org.apache.kafka.common.config.ConfigResource;
import org.apache.kafka.common.errors.UnknownTopicOrPartitionException;

/** 클러스터의 토픽·ACL 을 읽고 카탈로그대로 고친다. 콘솔 API 와 카탈로그 검사기가 같이 쓴다. */
public class ClusterInspector {
    private static final int TIMEOUT_S = 15;
    private final Admin admin;

    public ClusterInspector(Admin admin) {
        this.admin = admin;
    }

    public List<ActualTopic> actualTopics() throws Exception {
        Set<String> names = admin.listTopics().names().get(TIMEOUT_S, TimeUnit.SECONDS);
        if (names.isEmpty()) return List.of();
        Map<String, TopicDescription> d = describeTopics(admin, names);
        List<ConfigResource> res = d.keySet().stream().map(n -> new ConfigResource(ConfigResource.Type.TOPIC, n)).toList();
        Map<String, Map<String, String>> cfg = new HashMap<>();
        for (var e : admin.describeConfigs(res).values().entrySet()) {
            try {
                Map<String, String> m = new HashMap<>();
                for (ConfigEntry ce : e.getValue().get(TIMEOUT_S, TimeUnit.SECONDS).entries()) m.put(ce.name(), ce.value());
                cfg.put(e.getKey().name(), m);
            } catch (ExecutionException ex) {
                if (!(ex.getCause() instanceof UnknownTopicOrPartitionException)) throw ex;
            }
        }
        List<ActualTopic> out = new ArrayList<>();
        for (String n : new TreeSet<>(d.keySet())) {
            TopicDescription td = d.get(n);
            Map<String, String> m = cfg.get(n);
            if (m == null) continue;   // 방금 만들어져 아직 전파되지 않은 토픽. 다음 조회에 나온다
            int rf = td.partitions().isEmpty() ? 0 : td.partitions().get(0).replicas().size();
            out.add(new ActualTopic(n, td.partitions().size(), rf, m));
        }
        return out;
    }

    /**
     * 토픽 설명. 브로커가 여럿이면 방금 만든(또는 지운) 토픽이 응답한 브로커에 아직 전파되지 않았을 수 있다.
     * 그런 토픽(UnknownTopicOrPartition)은 실패로 보지 않고 결과에서 뺀다.
     */
    public static Map<String, TopicDescription> describeTopics(Admin admin, Collection<String> names) throws Exception {
        Map<String, TopicDescription> out = new HashMap<>();
        if (names.isEmpty()) return out;
        for (var e : admin.describeTopics(names).topicNameValues().entrySet()) {
            try {
                out.put(e.getKey(), e.getValue().get(TIMEOUT_S, TimeUnit.SECONDS));
            } catch (ExecutionException ex) {
                if (!(ex.getCause() instanceof UnknownTopicOrPartitionException)) throw ex;
            }
        }
        return out;
    }

    public Set<AclRule> actualAcls() throws Exception {
        Set<AclRule> out = new TreeSet<>();
        for (AclBinding b : admin.describeAcls(AclBindingFilter.ANY).values().get(TIMEOUT_S, TimeUnit.SECONDS)) out.add(AclRule.of(b));
        return out;
    }

    public void createTopic(TopicSpec s) throws Exception {
        admin.createTopics(List.of(new NewTopic(s.name(), s.partitions(), s.replicationFactor()).configs(s.configs())))
                .all().get(TIMEOUT_S * 2, TimeUnit.SECONDS);
    }

    public void setConfig(String topic, String key, String value) throws Exception {
        admin.incrementalAlterConfigs(Map.of(new ConfigResource(ConfigResource.Type.TOPIC, topic),
                List.of(new AlterConfigOp(new ConfigEntry(key, value), AlterConfigOp.OpType.SET)))).all().get(TIMEOUT_S, TimeUnit.SECONDS);
    }

    /** 파티션은 늘릴 수만 있다. */
    public void increasePartitions(String topic, int total) throws Exception {
        admin.createPartitions(Map.of(topic, NewPartitions.increaseTo(total))).all().get(TIMEOUT_S * 2, TimeUnit.SECONDS);
    }

    public void createAcls(Collection<AclRule> rules) throws Exception {
        if (rules.isEmpty()) return;
        admin.createAcls(rules.stream().map(AclRule::toBinding).toList()).all().get(TIMEOUT_S, TimeUnit.SECONDS);
    }

    public void deleteAcls(Collection<AclRule> rules) throws Exception {
        if (rules.isEmpty()) return;
        admin.deleteAcls(rules.stream().map(r -> r.toBinding().toFilter()).toList()).all().get(TIMEOUT_S, TimeUnit.SECONDS);
    }

    public static String rootMessage(Throwable e) {
        Throwable t = e;
        while (t.getCause() != null) t = t.getCause();
        return t.getClass().getSimpleName() + ": " + t.getMessage();
    }
}
