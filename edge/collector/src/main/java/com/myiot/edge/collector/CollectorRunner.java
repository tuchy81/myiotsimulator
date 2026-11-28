package com.myiot.edge.collector;

import jakarta.annotation.PreDestroy;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.CommandLineRunner;
import org.springframework.stereotype.Component;

/** 설정을 읽고 장치마다 전용 스레드를 띄운다. 설정 오류면 기동 실패. */
@Component
public class CollectorRunner implements CommandLineRunner {
    private static final Logger log = LoggerFactory.getLogger(CollectorRunner.class);

    private final String configPath;
    private final String busUrl;
    private final String busUser;
    private final String busPassword;
    private final List<DeviceWorker> workers = new ArrayList<>();
    private LocalBus bus;

    public CollectorRunner(@Value("${collector.config}") String configPath,
                           @Value("${collector.local-bus.url}") String busUrl,
                           @Value("${collector.local-bus.user}") String busUser,
                           @Value("${collector.local-bus.password}") String busPassword) {
        this.configPath = configPath;
        this.busUrl = busUrl;
        this.busUser = busUser;
        this.busPassword = busPassword;
    }

    @Override
    public void run(String... args) throws Exception {
        CollectorConfig cfg = CollectorConfig.load(Path.of(configPath));
        bus = new LocalBus(busUrl, busUser, busPassword);
        for (CollectorConfig.DeviceConfig d : cfg.devices()) {
            DeviceWorker w = new DeviceWorker(d, bus);
            workers.add(w);
            Thread t = new Thread(w, "device-" + d.deviceId()); // 비데몬: JVM을 살려 둔다
            t.start();
        }
        log.info("collector started: {} devices, {} tags", cfg.devices().size(),
                cfg.devices().stream().mapToInt(d -> d.tags().size()).sum());
    }

    @PreDestroy
    void stop() {
        workers.forEach(DeviceWorker::stop);
        if (bus != null) bus.close();
    }
}
