package com.myiot.hub.c13;

import com.myiot.hub.common.ConsumerLoop;
import com.myiot.hub.common.HubWebConfig;
import com.myiot.hub.common.KafkaClients;
import com.myiot.hub.common.KafkaSettings;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.nio.file.Files;
import java.nio.file.Path;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;

/** C13 자산·태그 레지스트리 (구현 사양서 B09). */
@SpringBootApplication
@EnableConfigurationProperties(KafkaSettings.class)
@Import(HubWebConfig.class)
public class C13Application {
    private static final Logger log = LoggerFactory.getLogger(C13Application.class);

    public static void main(String[] args) {
        SpringApplication.run(C13Application.class, args);
    }

    @Bean
    RegistryStore registryStore(JdbcTemplate jdbc) {
        return new JdbcRegistryStore(jdbc);
    }

    @Bean
    RegistryService registryService(RegistryStore store, @Value("${hub.c13.read-only:false}") boolean readOnly, MeterRegistry meters) {
        Gauge.builder("iiot.c13.bindings", store, s -> s.countBindings()).description("metric_binding 행 수").register(meters);
        return new RegistryService(store, System::currentTimeMillis, readOnly);
    }

    @Bean
    ChangePublisher changePublisher(RegistryStore store, MeterRegistry meters) {
        return new ChangePublisher(store, meters);
    }

    @Bean
    KafkaClients kafkaClients(KafkaSettings s) {
        return new KafkaClients(s, "c13-registry");
    }

    /** 초기 데이터 넣기 → 아웃박스 발행 루프 시작. */
    @EventListener(ApplicationReadyEvent.class)
    public void ready(ApplicationReadyEvent ev) {
        var ctx = ev.getApplicationContext();
        RegistryService svc = ctx.getBean(RegistryService.class);
        String seed = ctx.getEnvironment().getProperty("hub.c13.seed-file", "/etc/iiot-hub/bindings.yaml");
        try {
            if (svc.store().countBindings() == 0 && Files.isRegularFile(Path.of(seed))) {
                SeedImporter.Result r = SeedImporter.importYaml(Files.readString(Path.of(seed)), svc, "seed");
                log.info("초기 데이터 {}: 바인딩 {}건, 건너뜀 {}", seed, r.imported(), r.skipped());
            }
        } catch (Exception e) {
            log.warn("초기 데이터를 넣지 못했습니다 ({}): {}", seed, e.toString());
        }
        ChangePublisher pub = ctx.getBean(ChangePublisher.class);
        KafkaClients clients = ctx.getBean(KafkaClients.class);
        Thread t = new Thread(() -> {
            while (true) {
                try (KafkaProducer<String, byte[]> p = clients.producer()) {
                    while (true) {
                        if (pub.publishOnce(p, System.currentTimeMillis()) == 0) ConsumerLoop.sleep(1000);
                    }
                } catch (Exception e) {
                    log.warn("iiot.registry.change 발행 실패: {} — 5초 뒤 다시", e.toString());
                    ConsumerLoop.sleep(5000);
                }
            }
        }, "c13-change-publisher");
        t.setDaemon(true);
        t.start();
    }
}
