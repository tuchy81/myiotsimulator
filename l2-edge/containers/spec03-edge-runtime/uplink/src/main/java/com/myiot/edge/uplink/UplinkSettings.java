package com.myiot.edge.uplink;

import com.fasterxml.jackson.databind.JsonNode;
import com.myiot.contracts.Yaml;
import com.myiot.contracts.edgeconfig.EdgeConfig;
import java.nio.file.Files;
import java.nio.file.Path;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 업링크 설정 파일 (B02 config.uplink). 엣지 설정의 uplink 블록(subscribeCmd, tagGroups)만 담은 YAML이거나
 * edge-config.yaml 전체(uplink 키를 찾는다)다. 파일이 없으면 기본값(명령 구독, 태그 그룹 없음 = 모두 realtime).
 */
final class UplinkSettings {
    private static final Logger log = LoggerFactory.getLogger(UplinkSettings.class);

    private UplinkSettings() {}

    static EdgeConfig.Uplink load(String file) {
        if (file == null || file.isBlank()) return null;
        Path p = Path.of(file);
        if (!Files.isReadable(p)) {
            log.info("uplink settings {} not found, using defaults", file);
            return null;
        }
        try {
            JsonNode n = Yaml.MAPPER.readTree(Files.readString(p));
            if (n == null || n.isNull()) return null;
            if (n.has("uplink")) n = n.get("uplink");
            EdgeConfig.Uplink u = Yaml.MAPPER.treeToValue(n, EdgeConfig.Uplink.class);
            log.info("uplink settings from {}: subscribeCmd={}, tagGroups={}", file, u.subscribeCmd(),
                    u.tagGroups() == null ? 0 : u.tagGroups().size());
            return u;
        } catch (Exception e) {
            log.warn("invalid uplink settings {}: {} (using defaults)", file, e.toString());
            return null;
        }
    }
}
