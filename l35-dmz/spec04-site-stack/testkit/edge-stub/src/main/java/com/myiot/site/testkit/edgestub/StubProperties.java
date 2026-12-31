package com.myiot.site.testkit.edgestub;

import com.myiot.contracts.IdRules;
import java.net.URI;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** 환경변수 STUB_* 설정 (application.yml에서 기본값을 준다). */
@ConfigurationProperties("stub")
public record StubProperties(
        String site,
        String brokerUrl,
        String caCert,
        String caKey,
        String certMode,
        String certDir,
        String estUrl,
        String estTokens,
        int edges,
        String edgePrefix,
        int edgeStart,
        int devices,
        int tags,
        long periodMs,
        long healthPeriodMs,
        boolean autostart,
        double connectRate,
        int rewindSeconds,
        int replayFactor,
        int bufferMaxSamples,
        Boolean jid) {

    public StubProperties {
        IdRules.requireNodeId(site, "STUB_SITE");
        if (jid == null) jid = true;
    }

    /** MVP는 site = group_id. */
    public String group() {
        return site;
    }

    public URI brokerUri() {
        return URI.create(brokerUrl);
    }

    public LoadShape initialShape() {
        return new LoadShape(edges, devices, tags, periodMs);
    }
}
