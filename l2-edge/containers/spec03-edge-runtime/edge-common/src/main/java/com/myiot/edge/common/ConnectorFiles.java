package com.myiot.edge.common;

import com.myiot.contracts.IdRules;
import com.myiot.contracts.Yaml;
import com.myiot.contracts.edgeconfig.EdgeConfig;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 커넥터 설정 읽기 (스펙 00 §9). C15가 {@code /opt/iiot/current/render/connectors/{deviceId}.yaml}에
 * 장치 하나당 파일 하나를 쓴다. 내용은 edge-config.yaml의 devices[] 원소 그대로다.
 */
public final class ConnectorFiles {
    private static final Logger log = LoggerFactory.getLogger(ConnectorFiles.class);

    private ConnectorFiles() {}

    /** 디렉터리의 *.yaml, *.yml을 이름 순으로 읽는다. 형식이 틀린 파일은 건너뛰고 경고를 남긴다. */
    public static List<EdgeConfig.Device> load(Path dir) {
        List<EdgeConfig.Device> out = new ArrayList<>();
        if (!Files.isDirectory(dir)) {
            log.warn("connector config directory {} does not exist", dir);
            return out;
        }
        try (Stream<Path> s = Files.list(dir)) {
            for (Path p : s.filter(f -> f.toString().endsWith(".yaml") || f.toString().endsWith(".yml")).sorted().toList()) {
                try {
                    EdgeConfig.Device d = Yaml.read(Files.readString(p), EdgeConfig.Device.class);
                    String name = p.getFileName().toString().replaceFirst("\\.ya?ml$", "");
                    if (!IdRules.isNodeId(d.deviceId())) {
                        log.warn("{}: invalid deviceId {}, skipped", p, d.deviceId());
                    } else if (!name.equals(d.deviceId())) {
                        log.warn("{}: file name does not match deviceId {}, skipped", p, d.deviceId());
                    } else if (d.connector() == null) {
                        log.warn("{}: connector missing, skipped", p);
                    } else {
                        out.add(d);
                    }
                } catch (RuntimeException e) {
                    log.warn("{}: {}", p, e.getMessage());
                }
            }
        } catch (IOException e) {
            log.warn("cannot list {}: {}", dir, e.toString());
        }
        return out;
    }

    public static int scanIntervalMs(EdgeConfig.Device d) {
        return d.scanIntervalMs() == null ? 1000 : Math.max(100, d.scanIntervalMs());
    }
}
