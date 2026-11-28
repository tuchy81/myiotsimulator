package com.myiot.sim.plc;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
public class PlcSimApplication {
    public static void main(String[] args) {
        SpringApplication.run(PlcSimApplication.class, args);
    }
}
