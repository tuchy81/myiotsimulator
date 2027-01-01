package com.myiot.site.est;

import java.nio.file.Path;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class EstConfig {
    private static final Logger log = LoggerFactory.getLogger(EstConfig.class);

    @Bean
    Issuer issuer(EstProperties props, @Value("${server.ssl.trust-certificate}") String trustCa) throws Exception {
        if (props.devMode()) {
            log.warn("ra.mode=dev: 내장 개발 CA({})로 발급한다. 운영 설치에서는 쓸 수 없다", props.ra().caCert());
            return new DevCaIssuer(Path.of(props.ra().caCert()), Path.of(props.ra().caKey()), props::validity);
        }
        return new PkiIssuer(props.ra().pkiUrl(), props.validityDays(), Path.of(trustCa));
    }

    @Bean
    EnrollCodes enrollCodes(Registry registry) {
        return new EnrollCodes(registry, System::currentTimeMillis);
    }

    @Bean
    EnrollService enrollService(Registry registry, Issuer issuer) {
        return new EnrollService(registry, issuer, System::currentTimeMillis);
    }
}
