package com.myiot.hub.common;

import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("hub")
public record HubProperties(
        String caCert,
        String caKey,
        String cmdSigningKey,
        String cmdPublicKey,
        String cmdKid,
        int replicationFactor,
        Seed seed,
        List<User> users) {

    public record Seed(boolean enabled, String site, String edge, String brokerEndpoint) {}

    public record User(String username, String password, String role) {}

    /** 공개키 경로. 지정하지 않으면 개인키 파일 옆의 .pub. */
    public String cmdPublicKeyPath() {
        if (cmdPublicKey != null && !cmdPublicKey.isBlank()) return cmdPublicKey;
        return cmdSigningKey.endsWith(".key") ? cmdSigningKey.substring(0, cmdSigningKey.length() - 4) + ".pub" : cmdSigningKey + ".pub";
    }
}
