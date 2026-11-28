package com.myiot.site.admin;

import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("site-admin")
public record SiteAdminProperties(
        String site,
        String emqxApiUrl,
        String emqxApiKey,
        String emqxApiSecret,
        String bridgeAdminUrl,
        String bridgeAdminToken,
        String mqttUrl,
        String cert,
        String key,
        String ca,
        String aclFile,
        int maxTraceSessions,
        List<String> users) {

    public String group() {
        return site;
    }

    public String clientId() {
        return "site-admin-" + site;
    }
}
