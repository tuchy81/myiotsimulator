package com.myiot.hub.c11;

import com.myiot.contracts.KafkaHeaderNames;
import com.myiot.contracts.KafkaTopics;
import com.myiot.hub.common.ConsumerLoop;
import com.myiot.hub.common.HubHeaders;
import com.myiot.hub.common.HubWebConfig;
import com.myiot.hub.common.KafkaClients;
import com.myiot.hub.common.KafkaSettings;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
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

/** C11 장치 레지스트리·섀도 (구현 사양서 B09). */
@SpringBootApplication
@EnableConfigurationProperties(KafkaSettings.class)
@Import(HubWebConfig.class)
public class C11Application {
    private static final Logger log = LoggerFactory.getLogger(C11Application.class);

    public static void main(String[] args) {
        SpringApplication.run(C11Application.class, args);
    }

    @Bean JdbcEdgeRegistry edgeRegistry(JdbcTemplate jdbc) { return new JdbcEdgeRegistry(jdbc); }

    @Bean ShadowService shadowService(JdbcTemplate jdbc, @Value("${hub.c11.shadow-allowed:scanIntervalMs,logLevel}") String allowed) {
        return new ShadowService(new JdbcShadowStore(jdbc), Set.of(allowed.split(",")), System::currentTimeMillis);
    }

    @Bean KafkaClients kafkaClients(KafkaSettings s) { return new KafkaClients(s, "c11-registry"); }

    /** reported 소비 루프 + desired 아웃박스 발행 루프. */
    @EventListener(ApplicationReadyEvent.class)
    public void ready(ApplicationReadyEvent ev) {
        var ctx = ev.getApplicationContext();
        ShadowService shadow = ctx.getBean(ShadowService.class);
        KafkaClients clients = ctx.getBean(KafkaClients.class);
        MeterRegistry meters = ctx.getBean(MeterRegistry.class);
        new ConsumerLoop("c11-shadow-reported", () -> clients.consumer("c11-registry"),
                c -> c.subscribe(List.of(KafkaTopics.SHADOW_REPORTED)), batch -> {
            for (ConsumerRecord<String, byte[]> r : batch) {
                try {
                    shadow.onReported(HubHeaders.get(r.headers(), KafkaHeaderNames.SITE), r.key(), r.value());
                    Counter.builder("iiot.c11.shadow.reported").register(meters).increment();
                } catch (RuntimeException e) {
                    Counter.builder("iiot.c11.parse.errors").register(meters).increment();
                }
            }
        }, true).start();
        Thread t = new Thread(() -> {
            while (true) {
                try (KafkaProducer<String, byte[]> p = clients.producer()) {
                    while (true) {
                        List<ProducerRecord<String, byte[]>> pending = shadow.pending();
                        for (ProducerRecord<String, byte[]> r : pending) {
                            p.send(r).get(15, TimeUnit.SECONDS);
                            long version = com.myiot.contracts.Json.read(r.value(), com.fasterxml.jackson.databind.JsonNode.class).path("version").asLong();
                            shadow.published(r.key(), version);
                            Counter.builder("iiot.c11.shadow.desired.published").register(meters).increment();
                        }
                        ConsumerLoop.sleep(pending.isEmpty() ? 1000 : 10);
                    }
                } catch (Exception e) {
                    log.warn("shadow desired 발행 실패: {} — 5초 뒤 다시", e.toString());
                    ConsumerLoop.sleep(5000);
                }
            }
        }, "c11-desired-publisher");
        t.setDaemon(true);
        t.start();
    }
}
