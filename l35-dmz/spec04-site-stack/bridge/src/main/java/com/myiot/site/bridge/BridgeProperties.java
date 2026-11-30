package com.myiot.site.bridge;

import com.myiot.contracts.IdRules;
import com.myiot.contracts.Topics;
import java.net.URI;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** 브리지 설정 (스펙 04 §3.2 site.yaml의 bridge.*). */
@ConfigurationProperties("bridge")
public record BridgeProperties(
        String site,
        String hostId,
        String mqttUrl,
        String cert,
        String key,
        String ca,
        String adminToken,
        int internalQueueMax,
        long rebirthMinIntervalMs,
        long kafkaOfflineAfterMs,
        long kafkaRecoverAfterMs,
        Kafka kafka) {

    /** packageFile: Kafka 콘솔이 내보낸 접속 패키지 (스펙 00 §6.5). cert·key: auth=mtls일 때 쓰는 PEM. */
    public record Kafka(String packageFile, String cert, String key) {}

    public BridgeProperties {
        IdRules.requireNodeId(site, "BRIDGE_SITE");
        if (hostId == null || hostId.isBlank()) hostId = Topics.Sparkplug.hostId(site);
        if (!hostId.equals(Topics.Sparkplug.hostId(site))) {
            throw new IllegalArgumentException("bridge.hostId must be " + Topics.Sparkplug.hostId(site) + " (스펙 00 §2)");
        }
        if (rebirthMinIntervalMs <= 0) rebirthMinIntervalMs = 60_000;
        if (kafkaOfflineAfterMs <= 0) kafkaOfflineAfterMs = 5_000;
        if (kafkaRecoverAfterMs <= 0) kafkaRecoverAfterMs = 10_000;
        if (internalQueueMax <= 0) internalQueueMax = 50_000;
    }

    /** 1차 개발은 site = group_id. */
    public String group() {
        return site;
    }

    public URI mqttUri() {
        return URI.create(mqttUrl);
    }
}
