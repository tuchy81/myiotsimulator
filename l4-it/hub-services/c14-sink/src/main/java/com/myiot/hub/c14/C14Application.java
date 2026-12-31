package com.myiot.hub.c14;

import com.myiot.hub.common.HubWebConfig;
import com.myiot.hub.common.KafkaClients;
import com.myiot.hub.common.KafkaSettings;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

/** C14 시계열 싱크 (구현 사양서 B09). */
@SpringBootApplication
@EnableConfigurationProperties(KafkaSettings.class)
@Import(HubWebConfig.class)
public class C14Application {
    private static final Logger log = LoggerFactory.getLogger(C14Application.class);

    /** 지금 쓰는 저장소 설명 (화면·overview 용). */
    public record StorageInfo(String description) {}

    public static void main(String[] args) {
        SpringApplication.run(C14Application.class, args);
    }

    @Bean
    JdbcTimeSeriesSink timeSeriesSink(JdbcTemplate jdbc, MeterRegistry meters) {
        JdbcTimeSeriesSink s = new JdbcTimeSeriesSink(jdbc, JdbcTimeSeriesSink.Dialect.POSTGRES, System::currentTimeMillis);
        Gauge.builder("iiot.c14.rows", s, x -> {
            try {
                return x.count();
            } catch (Exception e) {
                return Double.NaN;
            }
        }).description("std_value 행 수").register(meters);
        return s;
    }

    @Bean
    StorageInfo storageInfo(JdbcTimeSeriesSink s, @Value("${hub.c14.timescale:false}") boolean timescale) {
        String d = timescale ? s.tryTimescale() : "PostgreSQL 일반 테이블";
        log.info("시계열 저장소: {}", d);
        return new StorageInfo(d);
    }

    @Bean(initMethod = "start", destroyMethod = "stop")
    SinkService sinkService(KafkaSettings k, JdbcTimeSeriesSink sink, MeterRegistry meters) {
        return new SinkService(new KafkaClients(k, "c14-sink"), sink, meters);
    }
}
