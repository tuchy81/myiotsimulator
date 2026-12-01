package com.myiot.kafkaarea.catalog;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 클러스터 기준과 실제 브로커 설정의 차이 (스펙 05 §3.3, §5.1). 원본은 kafka-area.yaml 이다.
 * 동적 설정(kafka-configs 로 바꾼 값)은 지우면 설치 기준으로 돌아간다. 정적 설정(server.properties)이 다르면
 * 콘솔이 되돌릴 수 없고 설치 설정으로 다시 설치(재시작)해야 한다.
 */
public final class ClusterBaseline {
    public static final String AUTO_CREATE = "auto.create.topics.enable";
    public static final String MIN_ISR = "min.insync.replicas";
    public static final String DEFAULT_RF = "default.replication.factor";
    public static final String AUTHORIZER = "authorizer.class.name";
    public static final String CLIENT_AUTH = "ssl.client.auth";
    public static final String STANDARD_AUTHORIZER = "org.apache.kafka.metadata.authorizer.StandardAuthorizer";
    /** AdminClient 가 알려 주는 출처 중 동적 설정. */
    private static final Set<String> DYNAMIC_SOURCES = Set.of("DYNAMIC_BROKER_CONFIG", "DYNAMIC_DEFAULT_BROKER_CONFIG");

    /** 브로커 설정 하나: 유효 값과 출처 (ConfigEntry.ConfigSource 이름). */
    public record Entry(String value, String source) {}

    /**
     * 어긋남 한 건. revertible = 동적 설정이라 콘솔이 지워서 되돌릴 수 있음.
     * scope = BROKER(그 브로커에만 건 값) | CLUSTER_DEFAULT(entity-default) | STATIC(server.properties).
     */
    public record Drift(String key, String expected, String actual, int brokerId, String source, String scope, boolean revertible,
                        String hint) {}

    private ClusterBaseline() {}

    /** kafka-area.yaml → 기대하는 브로커 설정. */
    public static Map<String, String> expected(KafkaAreaConfig area) {
        Map<String, String> m = new LinkedHashMap<>();
        m.put(AUTO_CREATE, "false");
        m.put(MIN_ISR, String.valueOf(area.cluster().defaults().minInsyncReplicas()));
        m.put(DEFAULT_RF, String.valueOf(area.cluster().defaults().replicationFactor()));
        m.put(AUTHORIZER, STANDARD_AUTHORIZER);
        m.put(CLIENT_AUTH, "required");
        return m;
    }

    public static List<Drift> diff(Map<String, String> expected, Map<Integer, Map<String, Entry>> actualByBroker) {
        List<Drift> out = new ArrayList<>();
        actualByBroker.forEach((id, cfg) -> expected.forEach((k, want) -> {
            Entry e = cfg.get(k);
            String have = e == null ? null : e.value();
            if (want.equals(have)) return;
            String source = e == null ? null : e.source();
            boolean dynamic = source != null && DYNAMIC_SOURCES.contains(source);
            String scope = !dynamic ? "STATIC" : "DYNAMIC_BROKER_CONFIG".equals(source) ? "BROKER" : "CLUSTER_DEFAULT";
            out.add(new Drift(k, want, have, id, source, scope, dynamic, dynamic
                    ? "동적 설정으로 바뀌어 있습니다. 되돌리면 이 값을 지워 설치 기준(" + want + ")으로 돌아갑니다"
                    : "브로커의 정적 설정이 기준과 다릅니다. 콘솔이 되돌릴 수 없습니다. kafka-area.yaml 로 다시 설치(재시작)하세요"));
        }));
        return out;
    }
}
