package com.myiot.hub.common;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 허브 서비스 공통 웹 설정: 개발용 인증 필터. 각 서비스의 @SpringBootApplication 이 @Import 한다. */
@Configuration
public class HubWebConfig {
    @Bean
    public FilterRegistrationBean<DevAuthFilter> devAuthFilter(
            @Value("${hub.auth.users:admin:admin:admin,operator:operator:operator,viewer:viewer:viewer}") String users,
            @Value("${hub.auth.open-read:true}") boolean openRead) {
        FilterRegistrationBean<DevAuthFilter> b = new FilterRegistrationBean<>(new DevAuthFilter(users, openRead));
        b.addUrlPatterns("/api/*");
        return b;
    }
}
