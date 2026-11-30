package com.myiot.site.console;

import com.myiot.contracts.IdRules;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("console")
public record ConsoleProperties(String site, String siteFile, String templatesDir, int tokenTtlHours, String internalToken,
                                String postflightEdge, Emqx emqx, Bridge bridge, Est est, Ext ext, Mqtt mqtt,
                                Registry registry, Signing signing, Kafka kafka, List<String> users) {

    public record Emqx(String apiUrl, String apiKey, String apiSecret) {}
    public record Bridge(String adminUrl, String adminToken) {}
    public record Est(String url, String healthUrl, String mode, String pkiUrl) {}
    public record Ext(String adminUrl, boolean enabled) {}
    public record Mqtt(String url, String edgeUrl, String cert, String key, String ca) {}
    public record Registry(String url, String refHost, String upstream) {}
    public record Signing(String key, String pub) {}
    public record Kafka(String packageFile) {}

    public ConsoleProperties {
        IdRules.requireNodeId(site, "CONSOLE_SITE");
        if (tokenTtlHours <= 0) tokenTtlHours = 24;
    }

    public String bridgeId() { return "bridge-" + site; }
    public String consoleId() { return "site-console-" + site; }
    public String extAdapterId() { return "ext-adapter-" + site; }
}
