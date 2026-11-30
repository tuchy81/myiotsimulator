package com.myiot.kafkaconsole.config;

import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("iiot.console")
public record ConsoleProperties(String areaFile, String catalogDir, String overlays, String bootstrap,
                                String adminCert, String adminKey, String viewerCert, String viewerKey, String caCert,
                                String schemaDir, String schemaRegistryUrl, int recordMax, int recordWindowMinutes,
                                List<User> users) {
    public record User(String username, String password, String role) {}

    public List<String> overlayList() {
        if (overlays == null || overlays.isBlank()) return List.of();
        return java.util.Arrays.stream(overlays.split(",")).map(String::trim).filter(s -> !s.isEmpty()).toList();
    }
}
