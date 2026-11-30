package com.myiot.site.testkit.edgestub;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

/** 엣지 스텁: Sparkplug 엣지 N대를 흉내 내고 부하 생성기를 겸한다 (스펙 00 §11, 스펙 04 §9). */
@SpringBootApplication
@ConfigurationPropertiesScan
public class EdgeStubApplication {
    public static void main(String[] args) {
        SpringApplication.run(EdgeStubApplication.class, args);
    }
}
