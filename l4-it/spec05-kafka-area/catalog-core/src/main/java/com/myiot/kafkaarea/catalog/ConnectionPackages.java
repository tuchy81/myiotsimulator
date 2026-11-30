package com.myiot.kafkaarea.catalog;

import com.myiot.contracts.ContractVersion;
import com.myiot.contracts.payload.ConnectionPackage;

/** 접속 패키지 만들기 (스펙 00 §6.5, 스펙 05 §6.3-3). */
public final class ConnectionPackages {
    private ConnectionPackages() {}

    public static ConnectionPackage forSite(String site, String bootstrapServers, String authMode, String caCertPem) {
        if (caCertPem == null || !caCertPem.contains("BEGIN CERTIFICATE")) {
            throw new IllegalArgumentException("CA 인증서(PEM)가 없습니다");
        }
        return new ConnectionPackage(site, bootstrapServers, SiteCode.bridgePrincipal(site),
                authMode == null ? "mtls" : authMode, ConnectionPackage.bridgeTopics(site), caCertPem.trim() + "\n",
                ContractVersion.CURRENT);
    }
}
