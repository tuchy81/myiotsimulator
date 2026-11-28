package com.myiot.site.bridge;

import com.myiot.contracts.IdRules;
import com.myiot.contracts.Topics;
import java.net.URI;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("bridge")
public record BridgeProperties(
        String site,
        String mqttUrl,
        String kafkaBootstrap,
        String cert,
        String key,
        String ca,
        String adminToken,
        int internalQueueMax,
        long rebirthMinIntervalMs) {

    public BridgeProperties {
        IdRules.requireNodeId(site, "BRIDGE_SITE");
    }

    /** MVP는 site = group_id. */
    public String group() {
        return site;
    }

    /** Sparkplug host_id = bridge-{G}. */
    public String hostId() {
        return Topics.Sparkplug.hostId(group());
    }

    public URI mqttUri() {
        return URI.create(mqttUrl);
    }
}
