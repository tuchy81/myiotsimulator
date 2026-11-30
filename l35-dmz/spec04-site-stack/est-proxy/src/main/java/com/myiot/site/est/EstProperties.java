package com.myiot.site.est;

import com.myiot.contracts.IdRules;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties("est")
public record EstProperties(String site, Ra ra, int validityDays, Duration validityOverride) {

    public record Ra(String mode, String pkiUrl, String installProfile, String caCert, String caKey) {}

    public EstProperties {
        IdRules.requireNodeId(site, "EST_SITE");
        if (validityDays <= 0) validityDays = 365;
        if (!"pki".equals(ra.mode()) && !"dev".equals(ra.mode())) throw new IllegalArgumentException("est.ra.mode must be pki or dev");
        // 개발 CA는 운영 설치에서 켤 수 없어야 한다 (스펙 04 §6 MUST)
        if ("dev".equals(ra.mode()) && !"dev".equals(ra.installProfile())) {
            throw new IllegalStateException("ra.mode=dev is refused unless IIOT_INSTALL_PROFILE=dev (운영 설치에서는 개발 CA를 켤 수 없다)");
        }
    }

    public boolean devMode() {
        return "dev".equals(ra.mode());
    }

    /** 발급 유효기간. 단축 값은 dev 모드에서만. */
    public Duration validity() {
        return devMode() && validityOverride != null && !validityOverride.isZero() ? validityOverride : Duration.ofDays(validityDays);
    }
}
