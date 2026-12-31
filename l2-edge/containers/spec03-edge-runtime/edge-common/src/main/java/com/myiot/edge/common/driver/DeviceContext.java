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
 * 커넥터 파일의 장치 1대(계약 2.0 v2 Device) → 수집 SPI 2 {@link DriverContext} (B16-5, INTERFACES-v2.3 §5).
 * 정규화하지 않고 그대로 옮긴다 (옛 필드는 설정에 존재할 수 없다). 드라이버에는 계약 클래스가 보이지 않으므로 JDK 타입으로만 옮긴다.
 * 명령 영역(command)은 수집 드라이버에 넘기지 않는다 (읽기 전용, 쓰기는 C04 명령 링크).
 */
public record DeviceContext(String deviceId, String endpoint, int scanIntervalMs, Map<String, Object> params,
                            List<TagConfig> tags, Path workDir, DriverLogger log) implements DriverContext {

    public static DeviceContext of(EdgeConfig.Device d, int scanIntervalMs, Path workRoot) {
        List<TagConfig> tags = new ArrayList<>();
        if (d.tags() != null) for (EdgeConfig.Tag t : d.tags()) {
            tags.add(new TagConfig(t.tag(), t.type(), t.engUnit(), t.addr(), copy(t.params())));
        }
        Path work = workRoot == null ? null : workRoot.resolve(d.deviceId());
        if (work != null) {
            try {
                Files.createDirectories(work);
            } catch (IOException e) {
                LoggerFactory.getLogger(DeviceContext.class).warn("cannot create driver work dir {}: {}", work, e.toString());
            }
        }
        return new DeviceContext(d.deviceId(), d.endpoint(), scanIntervalMs, copy(d.params()), List.copyOf(tags), work,
                new Slf4jLogger(LoggerFactory.getLogger("driver." + d.connector()), d.deviceId()));
    }

    public static DeviceContext of(EdgeConfig.Device d, Path workRoot) {
        return of(d, ConnectorFiles.scanIntervalMs(d), workRoot);
    }

    private static Map<String, Object> copy(Map<String, Object> m) {
        return m == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(m));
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
