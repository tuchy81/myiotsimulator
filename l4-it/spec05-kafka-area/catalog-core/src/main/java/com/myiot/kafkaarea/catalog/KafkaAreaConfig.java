package com.myiot.kafkaarea.catalog;

import com.myiot.contracts.Yaml;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/** `kafka-area.yaml` (스펙 05 §3.2). dev 블록은 Compose 설치 전용 확장이다. */
public record KafkaAreaConfig(String apiVersion, String kind, String division, String bootstrap, Cluster cluster,
                              Auth auth, SchemaRegistry schemaRegistry, Console console, String contractVer, Dev dev) {
    public record Cluster(int controllers, int brokers, Integer storageGbPerBroker, Defaults defaults) {}

    public record Defaults(int replicationFactor, int minInsyncReplicas) {}

    public record Auth(String mode, String caFile) {}

    public record SchemaRegistry(String upstream, String url) {}

    public record Console(String oidcIssuer) {}

    public record Dev(Boolean plaintextListener, String pkiDir, Integer kafkaHeapMb, Integer consoleUiPort,
                      Boolean devOverlay, Boolean schemaRegistry) {}

    public static KafkaAreaConfig parse(String yaml) {
        KafkaAreaConfig c = Yaml.read(yaml, KafkaAreaConfig.class);
        if (!"KafkaAreaConfig".equals(c.kind())) throw new IllegalArgumentException("kafka-area.yaml: kind must be KafkaAreaConfig");
        if (c.bootstrap() == null || c.bootstrap().isBlank()) throw new IllegalArgumentException("kafka-area.yaml: bootstrap missing");
        if (c.cluster() == null || c.cluster().defaults() == null) throw new IllegalArgumentException("kafka-area.yaml: cluster.defaults missing");
        if (c.cluster().defaults().minInsyncReplicas() > c.cluster().defaults().replicationFactor()) {
            throw new IllegalArgumentException("kafka-area.yaml: minInsyncReplicas > replicationFactor");
        }
        if (c.cluster().defaults().replicationFactor() > c.cluster().brokers()) {
            throw new IllegalArgumentException("kafka-area.yaml: replicationFactor > brokers");
        }
        return c;
    }

    public static KafkaAreaConfig load(Path file) throws IOException {
        return parse(Files.readString(file));
    }

    public short rf() {
        return (short) cluster.defaults().replicationFactor();
    }

    public String authMode() {
        return auth == null || auth.mode() == null ? "mtls" : auth.mode();
    }
}
