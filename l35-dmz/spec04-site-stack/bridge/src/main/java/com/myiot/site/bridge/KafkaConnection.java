package com.myiot.site.bridge;

import com.myiot.contracts.ContractVersion;
import com.myiot.contracts.Json;
import com.myiot.contracts.payload.ConnectionPackage;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

/**
 * Kafka 접속 패키지(스펙 00 §6.5)를 읽어 클라이언트 공통 설정으로 바꾼다.
 * auth=mtls: SSL + PEM 클라이언트 인증서·키 + 패키지의 caCert. auth=plaintext: 개발용 단일 노드.
 */
public final class KafkaConnection {
    private KafkaConnection() {}

    public static ConnectionPackage load(Path file) throws IOException {
        return Json.read(Files.readAllBytes(file), ConnectionPackage.class);
    }

    /** 패키지가 이 브리지에 맞는지 검사. 오류 목록(비어 있으면 통과). */
    public static List<String> validate(ConnectionPackage p, String site, String principal) {
        List<String> e = new ArrayList<>();
        if (p == null) return List.of("empty package");
        if (!site.equals(p.site())) e.add("site " + p.site() + " != " + site);
        if (p.bootstrapServers() == null || p.bootstrapServers().isBlank()) e.add("bootstrapServers missing");
        if (!"mtls".equals(p.auth()) && !"plaintext".equals(p.auth())) e.add("auth must be mtls or plaintext: " + p.auth());
        if ("mtls".equals(p.auth())) {
            if (p.caCert() == null || !p.caCert().contains("BEGIN CERTIFICATE")) e.add("caCert missing");
            if (p.principal() != null && principal != null && !p.principal().equals(principal))
                e.add("principal " + p.principal() + " != " + principal);
        }
        if (p.contractVer() != null && !major(p.contractVer()).equals(major(ContractVersion.CURRENT)))
            e.add("contractVer " + p.contractVer() + " is not compatible with " + ContractVersion.CURRENT);
        ConnectionPackage.TopicSet need = ConnectionPackage.bridgeTopics(site);
        if (p.topics() == null || p.topics().write() == null || p.topics().read() == null) e.add("topics missing");
        else {
            for (String t : need.write()) if (!p.topics().write().contains(t)) e.add("write topic missing: " + t);
            for (String t : need.read()) if (!p.topics().read().contains(t)) e.add("read topic missing: " + t);
        }
        return e;
    }

    private static String major(String v) {
        int i = v.indexOf('.');
        return i < 0 ? v : v.substring(0, i);
    }

    public static Properties clientProps(ConnectionPackage p, Path cert, Path key) throws IOException {
        Properties k = new Properties();
        k.put("bootstrap.servers", p.bootstrapServers());
        if ("mtls".equals(p.auth())) {
            k.put("security.protocol", "SSL");
            k.put("ssl.keystore.type", "PEM");
            k.put("ssl.keystore.certificate.chain", Files.readString(cert));
            k.put("ssl.keystore.key", Files.readString(key));
            k.put("ssl.truststore.type", "PEM");
            k.put("ssl.truststore.certificates", p.caCert());
        }
        return k;
    }
}
