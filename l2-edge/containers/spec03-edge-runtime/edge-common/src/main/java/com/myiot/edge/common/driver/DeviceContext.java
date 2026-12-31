package com.myiot.edge.common.driver;

import com.myiot.contracts.edgeconfig.EdgeConfig;
import com.myiot.edge.common.ConnectorFiles;
import com.myiot.edge.spi.DriverContext;
import com.myiot.edge.spi.DriverLogger;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 커넥터 파일의 장치 1대 → SPI {@link DriverContext} (B05 (2)). 드라이버에는 계약 클래스가 보이지 않으므로 JDK 타입으로만 옮긴다.
 * 표준 항목(endpoint, host, port, unitId, scanIntervalMs) 밖의 내장 키(security, brokerUrl, topicFilter, devEui, expectedIntervalSec)는
 * params에 넣는다 (params에 같은 키가 있으면 params가 이긴다). 명령 영역 옵션은 params의 {@value #COMMAND_OPTIONS}.
 */
public record DeviceContext(String deviceId, String endpoint, String host, Integer port, Integer unitId, int scanIntervalMs,
                            List<TagConfig> tags, Map<String, Object> params, String commandBase, Path workDir,
                            DriverLogger log) implements DriverContext {
    public static final String COMMAND_OPTIONS = "commandOptions";

    public static DeviceContext of(EdgeConfig.Device d, int scanIntervalMs, Path workRoot) {
        List<TagConfig> tags = new ArrayList<>();
        if (d.tags() != null) for (EdgeConfig.Tag t : d.tags()) {
            tags.add(new TagConfig(t.tag(), t.type(), t.engUnit(), t.nodeId(), t.address(), t.words(), t.field(), t.addr(),
                    t.params() == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(t.params()))));
        }
        Map<String, Object> p = new LinkedHashMap<>();
        putIf(p, "security", d.security());
        putIf(p, "brokerUrl", d.brokerUrl());
        putIf(p, "topicFilter", d.topicFilter());
        putIf(p, "devEui", d.devEui());
        putIf(p, "expectedIntervalSec", d.expectedIntervalSec());
        if (d.command() != null && d.command().options() != null) p.put(COMMAND_OPTIONS, Collections.unmodifiableMap(new LinkedHashMap<>(d.command().options())));
        if (d.params() != null) p.putAll(d.params());
        Path work = workRoot == null ? null : workRoot.resolve(d.deviceId());
        if (work != null) {
            try {
                Files.createDirectories(work);
            } catch (IOException e) {
                LoggerFactory.getLogger(DeviceContext.class).warn("cannot create driver work dir {}: {}", work, e.toString());
            }
        }
        return new DeviceContext(d.deviceId(), d.endpoint(), d.host(), d.port(), d.unitId(), scanIntervalMs,
                List.copyOf(tags), Collections.unmodifiableMap(p), d.command() == null ? null : d.command().base(), work,
                new Slf4jLogger(LoggerFactory.getLogger("driver." + d.connector()), d.deviceId()));
    }

    public static DeviceContext of(EdgeConfig.Device d, Path workRoot) {
        return of(d, ConnectorFiles.scanIntervalMs(d), workRoot);
    }

    private static void putIf(Map<String, Object> m, String k, Object v) {
        if (v != null) m.put(k, v);
    }

    /** 드라이버 로그에 장치 ID를 붙인다. */
    public record Slf4jLogger(Logger log, String deviceId) implements DriverLogger {
        @Override
        public void info(String msg) { log.info("{} {}", deviceId, msg); }

        @Override
        public void warn(String msg, Throwable t) {
            if (t == null) log.warn("{} {}", deviceId, msg);
            else log.warn("{} {}: {}", deviceId, msg, t.toString());
        }

        @Override
        public void debug(String msg) { log.debug("{} {}", deviceId, msg); }
    }
}
