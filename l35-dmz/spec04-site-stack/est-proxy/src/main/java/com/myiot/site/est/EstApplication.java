package com.myiot.site.est;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

/** C20 인증서 등록 프록시: EST(RFC 7030) 3개 경로 (스펙 00 §7, 스펙 04 §6). */
@SpringBootApplication
@ConfigurationPropertiesScan
public class EstApplication {
    public static void main(String[] args) {
        SpringApplication.run(EstApplication.class, args);
    }
}
