package com.myiot.sim;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/** 설비 영역 시뮬레이터 (스펙 01). 개발·시험 환경 전용이다. */
@SpringBootApplication
public class SimApplication {
    public static void main(String[] args) {
        SpringApplication.run(SimApplication.class, args);
    }
}
