package com.myiot.site.extadapter;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.scheduling.annotation.EnableScheduling;

/** C08 예외 어댑터 (MQTT 인입형): ext/v1/# → 가상 엣지 EXT-* 의 Sparkplug (스펙 04 §7). */
@SpringBootApplication
@ConfigurationPropertiesScan
@EnableScheduling
public class ExtAdapterApplication {
    public static void main(String[] args) {
        SpringApplication.run(ExtAdapterApplication.class, args);
    }
}
