package com.myiot.site.console;

import com.myiot.contracts.IdRules;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("console")
public record ConsoleProperties(String site, String siteFile, String templatesDir, int tokenTtlHours, String internalToken,
                                String postflightEdge, Emqx emqx, Bridge bridge, Est est, Ext ext, Mqtt mqtt,
                                Registry registry, Signing signing, Kafka kafka, Drivers drivers, List<String> users) {

    public record Emqx(String apiUrl, String apiKey, String apiSecret) {}
    public record Bridge(String adminUrl, String adminToken) {}
    /** caCert: C20 서버 인증서를 발급한 CA 인증서(PEM). 등록 꾸러미의 raCaSha256 = 이 인증서 DER의 SHA-256 (B14 (2)). */
    public record Est(String url, String healthUrl, String mode, String pkiUrl, String caCert) {}
    public record Ext(String adminUrl, boolean enabled) {}
    public record Mqtt(String url, String edgeUrl, String cert, String key, String ca) {}
    public record Registry(String url, String refHost, String upstream) {}
    public record Signing(String key, String pub) {}
    public record Kafka(String packageFile) {}
    /** 드라이버 카탈로그 D11 (B05): 드라이버 서명 공개키 디렉터리(trust/driver-sign-*.pub), 미러 조회 캐시 시간. */
    public record Drivers(String trustDir, long cacheMs) {}

    public ConsoleProperties {
        IdRules.requireNodeId(site, "CONSOLE_SITE");
        if (tokenTtlHours <= 0) tokenTtlHours = 24;
        if (drivers == null) drivers = new Drivers("/trust", 30000);
    }

    public String bridgeId() { return "bridge-" + site; }
    public String consoleId() { return "site-console-" + site; }
    public String extAdapterId() { return "ext-adapter-" + site; }
}
