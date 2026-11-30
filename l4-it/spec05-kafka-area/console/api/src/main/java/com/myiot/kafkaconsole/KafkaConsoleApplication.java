package com.myiot.kafkaconsole;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.scheduling.annotation.EnableScheduling;

/** Kafka 콘솔 API (스펙 05 §6). */
@SpringBootApplication
@EnableScheduling
@ConfigurationPropertiesScan
public class KafkaConsoleApplication {
    public static void main(String[] args) {
        SpringApplication.run(KafkaConsoleApplication.class, args);
    }
}
