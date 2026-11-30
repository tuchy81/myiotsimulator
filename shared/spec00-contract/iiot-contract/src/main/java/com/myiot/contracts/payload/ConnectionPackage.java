package com.myiot.contracts.payload;

import com.myiot.contracts.KafkaTopics;
import java.util.List;

/** Kafka 접속 패키지 (스펙 00 §6.5). Kafka 콘솔이 내보내고 사이트 콘솔·브리지가 가져온다. */
public record ConnectionPackage(String site, String bootstrapServers, String principal, String auth,
                                TopicSet topics, String caCert, String contractVer) {

    public record TopicSet(List<String> write, List<String> read) {}

    /** 계약이 정한 브리지의 쓰기·읽기 토픽. */
    public static TopicSet bridgeTopics(String site) {
        return new TopicSet(
                List.of(KafkaTopics.raw(site), KafkaTopics.birth(site), KafkaTopics.LIFECYCLE, KafkaTopics.HEALTH,
                        KafkaTopics.CMD_RESULT, KafkaTopics.SHADOW_REPORTED),
                List.of(KafkaTopics.cmdRequest(site), KafkaTopics.shadowDesired(site)));
    }
}
