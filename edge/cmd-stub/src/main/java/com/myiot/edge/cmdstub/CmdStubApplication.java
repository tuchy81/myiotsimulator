package com.myiot.edge.cmdstub;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/** C04 개발용 스텁. 운영 배포 금지 (03-edge §6). */
@SpringBootApplication
public class CmdStubApplication {
    public static void main(String[] args) {
        SpringApplication.run(CmdStubApplication.class, args);
    }
}
