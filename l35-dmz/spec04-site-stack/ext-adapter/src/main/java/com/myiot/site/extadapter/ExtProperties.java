package com.myiot.site.extadapter;

import com.myiot.contracts.IdRules;
import java.net.URI;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** 환경변수 EXT_* 설정 (application.yml에서 기본값을 준다). */
@ConfigurationProperties("ext")
public record ExtProperties(
        String site,
        String mqttUrl,
        String cert,
        String key,
        String ca,
        String consoleUrl,
        String consoleToken,
        String sourcesFile,
        long sourcesPollMs,
        String spoolDir,
        long spoolMaxBytes,
        long spoolMaxAgeMs,
        int replayPerSec,
        long healthPeriodMs) {

    public ExtProperties {
        IdRules.requireNodeId(site, "EXT_SITE");
    }

    /** MVP는 site = group_id. */
    public String group() {
        return site;
    }

    public URI mqttUri() {
        return URI.create(mqttUrl);
    }

    /** 구독 연결의 client id. 가상 엣지별 발행 연결은 뒤에 -{virtualEdge}가 붙는다. */
    public String clientId() {
        return "ext-adapter-" + site;
    }
}
