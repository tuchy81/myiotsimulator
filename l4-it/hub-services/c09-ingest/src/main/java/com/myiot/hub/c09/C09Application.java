package com.myiot.hub.c09;

import com.myiot.hub.common.HubWebConfig;
import com.myiot.hub.common.KafkaClients;
import com.myiot.hub.common.KafkaSettings;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;

/** C09 수집 (구현 사양서 B09). */
@SpringBootApplication
@EnableConfigurationProperties(KafkaSettings.class)
@Import(HubWebConfig.class)
public class C09Application {
    public static void main(String[] args) {
        SpringApplication.run(C09Application.class, args);
    }

    @Bean BindingIndex bindingIndex() { return new BindingIndex(); }

    @Bean LatestCache latestCache() { return new LatestCache(); }

    @Bean IngestProcessor ingestProcessor(BindingIndex b, LatestCache l) {
        return new IngestProcessor(new AliasTable(), b, l, System::currentTimeMillis);
    }

    @Bean(initMethod = "start", destroyMethod = "stop")
    IngestService ingestService(KafkaSettings s, IngestProcessor p, BindingIndex b, MeterRegistry meters,
                                @Value("${hub.c09.registry-url:http://c13-registry:8080}") String c13,
                                @Value("${hub.c09.registry-user:}") String user, @Value("${hub.c09.registry-password:}") String pw,
                                @Value("${HOSTNAME:local}") String instance) {
        return new IngestService(new KafkaClients(s, "c09-ingest"), p, b, new BindingLoader(c13, user, pw), meters, instance);
    }
}
