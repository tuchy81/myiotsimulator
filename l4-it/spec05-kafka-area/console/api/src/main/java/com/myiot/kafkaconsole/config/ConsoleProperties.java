package com.myiot.kafkaconsole.config;

import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("iiot.console")
public record ConsoleProperties(String areaFile, String catalogDir, String overlays, String bootstrap,
                                String adminCert, String adminKey, String viewerCert, String viewerKey,
                                String maintCert, String maintKey, String caCert,
                                String schemaDir, String schemaRegistryUrl, int recordMax, int recordWindowMinutes,
                                int driftIntervalSeconds, int usageSampleSeconds, int usageMinSamples, long usageMinBytes,
                                int certWarnDays, String bridgeCertPaths, long retireIdleSeconds, long decommissionQuietSeconds,
                                String adminAuditDir, String adminPrincipal, int adminUseHoldHours, String kafkaImage,
                                List<User> users) {
    public record User(String username, String password, String role) {}

    public List<String> overlayList() {
        return csv(overlays);
    }

    public List<String> bridgeCertPathList() {
        return csv(bridgeCertPaths);
    }

    private static List<String> csv(String s) {
        if (s == null || s.isBlank()) return List.of();
        return java.util.Arrays.stream(s.split(",")).map(String::trim).filter(x -> !x.isEmpty()).toList();
    }
}
