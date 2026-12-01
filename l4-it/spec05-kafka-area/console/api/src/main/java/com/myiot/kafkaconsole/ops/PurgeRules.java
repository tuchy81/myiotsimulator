package com.myiot.kafkaconsole.ops;

import com.myiot.contracts.KafkaTopics;

/** 레코드 삭제의 조건 (스펙 05 §6.6): iiot.dlq.*, iiot.unmapped.* 만, 지정 시각 이전만. 순수 함수만 둔다. */
public final class PurgeRules {
    public static final String DLQ_PREFIX = "iiot.dlq.", UNMAPPED_PREFIX = "iiot.unmapped.";

    private PurgeRules() {}

    /** 레코드를 지울 수 있는 토픽인지. 그 밖의 토픽은 삭제할 수 없다. */
    public static boolean purgeable(String topic) {
        return topic != null && (topic.startsWith(DLQ_PREFIX) && topic.length() > DLQ_PREFIX.length()
                || topic.startsWith(UNMAPPED_PREFIX) && topic.length() > UNMAPPED_PREFIX.length());
    }

    /** kind(dlq|unmapped)와 사이트로 정한 토픽. topic 을 직접 주면 그 토픽이 kind·site 와 맞아야 한다. */
    public static String topicFor(String kind, String site, String topic) {
        String expected = site == null || site.isBlank() ? null : "dlq".equals(kind) ? KafkaTopics.dlq(site) : KafkaTopics.unmapped(site);
        if (topic == null || topic.isBlank()) return expected;
        return topic.trim();
    }

    /** 거부 사유. 없으면 null. */
    public static String problem(String kind, String site, String topic, Long before, long nowMs) {
        String t = topicFor(kind, site, topic);
        if (t == null) return "사이트를 지정하세요";
        if (!purgeable(t)) return "레코드 삭제는 iiot.dlq.*, iiot.unmapped.* 토픽에서만 할 수 있습니다: " + t;
        String prefix = "dlq".equals(kind) ? DLQ_PREFIX : UNMAPPED_PREFIX;
        if (!t.startsWith(prefix)) return "이 요청으로는 " + prefix + "* 토픽만 지울 수 있습니다: " + t;
        if (site != null && !site.isBlank() && !t.equals(prefix + site)) return "토픽이 사이트와 맞지 않습니다: " + t + " (사이트 " + site + ")";
        if (before == null) return "어느 시각 이전을 지울지(before) 지정하세요";
        if (before > nowMs) return "before 는 지금보다 뒤일 수 없습니다 (지정 시각 이전의 레코드만 지웁니다)";
        return null;
    }
}
