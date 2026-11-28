package com.myiot.site.admin;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.scheduling.annotation.EnableScheduling;

/** 사이트 콘솔 백엔드 (02 문서 §3.1). 브리지가 죽어도 브로커를 진단할 수 있도록 브리지와 분리된 서비스. */
@SpringBootApplication
@ConfigurationPropertiesScan
@EnableScheduling
public class SiteAdminApplication {
    public static void main(String[] args) {
        SpringApplication.run(SiteAdminApplication.class, args);
    }
}
