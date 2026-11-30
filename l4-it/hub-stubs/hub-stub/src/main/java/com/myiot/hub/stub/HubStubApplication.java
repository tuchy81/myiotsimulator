package com.myiot.hub.stub;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;

/**
 * 허브 stub. 2차 범위(C09 수집, C16·C17 UNS, C18·C19 AAS)의 자리를 메워 1차 구간의 끝을 눈으로 확인하게 한다.
 * 운영용이 아니다: 바인딩은 정적 파일이고, UNS·AAS 상태는 메모리에만 둔다.
 */
@SpringBootApplication
@EnableConfigurationProperties(StubProperties.class)
public class HubStubApplication {
    public static void main(String[] args) {
        SpringApplication.run(HubStubApplication.class, args);
    }
}
