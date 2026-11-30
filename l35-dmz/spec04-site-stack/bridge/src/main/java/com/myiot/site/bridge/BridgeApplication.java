package com.myiot.site.bridge;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.scheduling.annotation.EnableScheduling;

/** C07 사이트 브리지: Sparkplug Primary Host, MQTT ↔ Kafka 양방향 중계 (02 문서 §2). */
@SpringBootApplication
@ConfigurationPropertiesScan
@EnableScheduling
public class BridgeApplication {
    public static void main(String[] args) {
        SpringApplication.run(BridgeApplication.class, args);
    }
}
