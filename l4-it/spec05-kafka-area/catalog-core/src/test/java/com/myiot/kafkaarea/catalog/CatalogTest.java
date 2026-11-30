package com.myiot.kafkaarea.catalog;

import static org.junit.jupiter.api.Assertions.*;

import com.myiot.contracts.Json;
import com.myiot.contracts.KafkaTopics;
import com.myiot.contracts.payload.ConnectionPackage;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/** 카탈로그 파일(catalog/*.yaml, 클래스패스에 복사됨)과 규칙에 대한 단위 테스트. */
class CatalogTest {
    static final String SITE = "HHI-D01-P03";

    static String res(String name) throws Exception {
        try (InputStream in = CatalogTest.class.getResourceAsStream("/catalog/" + name)) {
            assertNotNull(in, name);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    static TopicCatalog topics() throws Exception { return TopicCatalog.parse(res("topics.yaml")); }

    static AclCatalog acls() throws Exception { return AclCatalog.parse(res("acls.yaml")); }

    static ActualTopic actual(TopicSpec s) {
        return new ActualTopic(s.name(), s.partitions(), s.replicationFactor(), new java.util.HashMap<>(s.configs()));
    }

    // ---------- 토픽 카탈로그 ----------

    @Test
    void catalogMatchesSpecTable() throws Exception {
        TopicCatalog c = topics();
        assertEquals("1.0", c.contractVer());
        assertEquals(8, c.shared().size());
        assertEquals(7, c.perSite().size());
        List<TopicSpec> site = c.siteTopics(SITE, (short) 3);
        assertEquals(Set.of(KafkaTopics.raw(SITE), KafkaTopics.birth(SITE), KafkaTopics.std(SITE), KafkaTopics.unmapped(SITE),
                KafkaTopics.dlq(SITE), KafkaTopics.cmdRequest(SITE), KafkaTopics.shadowDesired(SITE)),
                site.stream().map(TopicSpec::name).collect(Collectors.toSet()));
        Map<String, TopicSpec> m = c.expand(List.of(SITE), (short) 3).stream().collect(Collectors.toMap(TopicSpec::name, s -> s));
        assertEquals(15, m.size());
        assertEquals(12, m.get(KafkaTopics.raw(SITE)).partitions());
        assertEquals(String.valueOf(7L * 86_400_000), m.get(KafkaTopics.raw(SITE)).configs().get("retention.ms"));
        assertEquals("compact", m.get(KafkaTopics.birth(SITE)).configs().get("cleanup.policy"));
        assertNull(m.get(KafkaTopics.birth(SITE)).configs().get("retention.ms"));
        assertEquals(String.valueOf(365L * 86_400_000), m.get(KafkaTopics.CMD_AUDIT).configs().get("retention.ms"));
        assertEquals(3, m.get(KafkaTopics.cmdRequest(SITE)).partitions());
        assertEquals(12, m.get(KafkaTopics.UNS_STATE).partitions());
    }

    @Test
    void catalogRejectsUnknownTopics() {
        assertThrows(IllegalArgumentException.class, () -> TopicCatalog.parse(
                "contractVer: \"1.0\"\nshared:\n  - { name: my.topic, partitions: 1, retention: 1d, cleanup: delete }\n"));
        assertThrows(IllegalArgumentException.class, () -> TopicCatalog.parse(
                "contractVer: \"1.0\"\nperSite:\n  - { name: \"iiot.foo.{site}\", partitions: 1, retention: 1d, cleanup: delete }\n"));
        assertThrows(IllegalArgumentException.class, () -> TopicCatalog.parse(
                "contractVer: \"1.0\"\nshared:\n  - { name: iiot.cmd.result, partitions: 0, retention: 1d, cleanup: delete }\n"));
    }

    @Test
    void retentionParsing() {
        assertEquals(86_400_000L, Retention.toMillis("1d"));
        assertEquals(3_600_000L, Retention.toMillis("1h"));
        assertEquals(1500L, Retention.toMillis("1500ms"));
        assertThrows(IllegalArgumentException.class, () -> Retention.toMillis("7"));
        assertThrows(IllegalArgumentException.class, () -> Retention.toMillis("-1d"));
    }

    // ---------- 차이 계산 ----------

    @Test
    void diffIsEmptyWhenClusterMatches() throws Exception {
        List<TopicSpec> exp = topics().expand(List.of(SITE), (short) 1);
        List<ActualTopic> act = new ArrayList<>(exp.stream().map(CatalogTest::actual).toList());
        act.add(new ActualTopic("__consumer_offsets", 50, 1, Map.of()));   // 내부 토픽은 무시
        assertTrue(CatalogDiff.topics(exp, act).isEmpty());
    }

    @Test
    void diffFindsMissingConfigPartitionAndExtra() throws Exception {
        List<TopicSpec> exp = topics().expand(List.of(SITE), (short) 3);
        List<ActualTopic> act = new ArrayList<>();
        for (TopicSpec s : exp) {
            if (s.name().equals(KafkaTopics.dlq(SITE))) continue;                                       // 없음
            if (s.name().equals(KafkaTopics.HEALTH)) {                                                  // 설정 다름
                act.add(new ActualTopic(s.name(), s.partitions(), 3, Map.of("cleanup.policy", "delete", "retention.ms", "1000")));
            } else if (s.name().equals(KafkaTopics.raw(SITE))) {                                        // 파티션 부족
                act.add(new ActualTopic(s.name(), 6, 3, s.configs()));
            } else if (s.name().equals(KafkaTopics.CMD_RESULT)) {                                       // 파티션 초과
                act.add(new ActualTopic(s.name(), 12, 3, s.configs()));
            } else if (s.name().equals(KafkaTopics.LIFECYCLE)) {                                        // RF 다름
                act.add(new ActualTopic(s.name(), s.partitions(), 1, s.configs()));
            } else {
                act.add(actual(s));
            }
        }
        act.add(new ActualTopic("manual.topic", 1, 3, Map.of()));                                       // 카탈로그 밖
        List<CatalogDiff.Drift> d = CatalogDiff.topics(exp, act);
        assertEquals(6, d.size());
        Map<String, CatalogDiff.Drift> by = d.stream().collect(Collectors.toMap(CatalogDiff.Drift::topic, x -> x));
        assertEquals(CatalogDiff.Kind.MISSING, by.get(KafkaTopics.dlq(SITE)).kind());
        assertTrue(by.get(KafkaTopics.dlq(SITE)).applicable());
        CatalogDiff.Drift cfg = by.get(KafkaTopics.HEALTH);
        assertEquals(CatalogDiff.Kind.CONFIG_DIFF, cfg.kind());
        assertEquals("retention.ms", cfg.key());
        assertEquals("1000", cfg.actual());
        CatalogDiff.Drift inc = by.get(KafkaTopics.raw(SITE));
        assertEquals(CatalogDiff.Kind.PARTITION_INCREASE, inc.kind());
        assertTrue(inc.needsConfirm(), "파티션 증가는 확인이 있어야 한다");
        assertEquals(CatalogDiff.Kind.PARTITION_EXCEEDS, by.get(KafkaTopics.CMD_RESULT).kind());
        assertFalse(by.get(KafkaTopics.CMD_RESULT).applicable(), "파티션은 줄일 수 없다");
        assertEquals(CatalogDiff.Kind.RF_DIFF, by.get(KafkaTopics.LIFECYCLE).kind());
        assertEquals(CatalogDiff.Kind.EXTRA, by.get("manual.topic").kind());
        assertFalse(by.get("manual.topic").applicable());
    }

    // ---------- ACL ----------

    @Test
    void bridgeAclRendering() throws Exception {
        Set<AclRule> r = acls().renderSite(SITE);
        String p = "bridge-" + SITE;
        assertTrue(r.stream().allMatch(x -> x.principal().equals(p)));
        ConnectionPackage.TopicSet t = ConnectionPackage.bridgeTopics(SITE);
        for (String w : t.write()) assertTrue(r.contains(new AclRule(p, "TOPIC", w, "LITERAL", "WRITE", "ALLOW", "*")), w);
        for (String rd : t.read()) assertTrue(r.contains(new AclRule(p, "TOPIC", rd, "LITERAL", "READ", "ALLOW", "*")), rd);
        assertTrue(r.contains(new AclRule(p, "GROUP", p, "LITERAL", "READ", "ALLOW", "*")), "컨슈머 그룹 bridge-{site}");
        assertTrue(r.contains(new AclRule(p, "CLUSTER", "kafka-cluster", "LITERAL", "IDEMPOTENT_WRITE", "ALLOW", "*")), "idempotence");
        assertEquals(6 + 2 + 1 + 1, r.size());
        // 다른 사이트의 토픽에는 닿지 않는다 (S5-04)
        assertTrue(r.stream().noneMatch(x -> x.coversTopic(KafkaTopics.raw("HHI-D01-P04"))));
        assertTrue(r.stream().noneMatch(x -> x.operation().equals("WRITE") && x.coversTopic(KafkaTopics.cmdRequest(SITE))));
        assertNull(CatalogRules.bridgeMismatch(acls()));
    }

    @Test
    void prefixAndWildcardRendering() throws Exception {
        Set<AclRule> all = acls().render(List.of());
        assertTrue(all.stream().noneMatch(x -> x.principal().startsWith("bridge-")), "사이트가 없으면 브리지 계정도 없다");
        assertTrue(all.contains(new AclRule("c09-ingest", "TOPIC", "iiot.raw.", "PREFIXED", "READ", "ALLOW", "*")));
        assertTrue(all.contains(new AclRule("c09-ingest", "TOPIC", "iiot.registry.change", "LITERAL", "READ", "ALLOW", "*")));
        assertTrue(all.contains(new AclRule("c09-ingest", "TOPIC", "iiot.std.", "PREFIXED", "WRITE", "ALLOW", "*")));
        assertTrue(all.contains(new AclRule("c09-ingest", "GROUP", "c09-", "PREFIXED", "READ", "ALLOW", "*")));
        assertTrue(all.contains(new AclRule("c10-command", "TOPIC", "iiot.cmd.request.", "PREFIXED", "WRITE", "ALLOW", "*")));
        assertTrue(all.contains(new AclRule("kafka-console", "TOPIC", "*", "LITERAL", "DESCRIBE", "ALLOW", "*")));
        assertTrue(all.contains(new AclRule("kafka-console", "TOPIC", "iiot.", "PREFIXED", "READ", "ALLOW", "*")));
        assertTrue(all.stream().noneMatch(x -> x.principal().equals("kafka-console")
                && (x.operation().equals("WRITE") || x.operation().equals("IDEMPOTENT_WRITE"))), "콘솔 계정은 쓰기 권한 없음");
        assertThrows(IllegalArgumentException.class, () -> AclCatalog.resource("x", org.apache.kafka.common.resource.ResourceType.TOPIC,
                "iiot.*.foo", org.apache.kafka.common.acl.AclOperation.READ));
    }

    @Test
    void aclDiff() throws Exception {
        Set<AclRule> exp = acls().render(List.of(SITE));
        Set<AclRule> act = new java.util.TreeSet<>(exp);
        AclRule removed = exp.iterator().next();
        act.remove(removed);
        AclRule extra = new AclRule("someone", "TOPIC", "iiot.raw." + SITE, "LITERAL", "WRITE", "ALLOW", "*");
        act.add(extra);
        List<AclDiff.Drift> d = AclDiff.diff(exp, act);
        assertEquals(List.of(new AclDiff.Drift(AclDiff.Kind.MISSING, removed), new AclDiff.Drift(AclDiff.Kind.EXTRA, extra)), d);
        assertTrue(AclDiff.diff(exp, exp).isEmpty());
    }

    // ---------- S5-12 ----------

    @Test
    void productionCatalogPassesS5_12() throws Exception {
        AclCatalog prod = acls();
        assertNull(prod.find("dev-test"), "운영 카탈로그에 dev-test 가 있으면 안 된다");
        assertEquals(List.of(), CatalogRules.productionViolations(prod));
        // iiot.cmd.request.* 쓰기는 c10-command 뿐
        Set<String> writers = prod.render(List.of(SITE)).stream()
                .filter(r -> r.operation().equals("WRITE") && r.mayCoverTopicPrefix("iiot.cmd.request."))
                .map(AclRule::principal).collect(Collectors.toSet());
        assertEquals(Set.of("c10-command"), writers);
    }

    @Test
    void devOverlayIsDetectedAsViolation() throws Exception {
        AclCatalog dev = acls().merge(AclCatalog.parse(res("acls.dev.yaml")));
        assertNotNull(dev.find("dev-test"));
        List<String> v = CatalogRules.productionViolations(dev);
        assertTrue(v.stream().anyMatch(s -> s.contains("dev-test")), v.toString());
        assertTrue(v.stream().anyMatch(s -> s.contains("iiot.cmd.request.*")), v.toString());
        // 덧씌움은 같은 이름의 주체를 합친다 (허브 stub 용 c09-ingest 확장)
        AclCatalog.Principal c09 = dev.find("c09-ingest");
        assertTrue(c09.read().contains("iiot.raw.*") && c09.read().contains("iiot.std.*"));
        assertTrue(c09.groups().containsAll(List.of("c09-*", "c14-*", "c16-*", "c18-*")));
        // 실제 ACL 목록으로도 검사할 수 있다
        assertFalse(CatalogRules.productionViolations(dev.render(List.of(SITE))).isEmpty());
        assertTrue(CatalogRules.productionViolations(acls().render(List.of(SITE))).isEmpty());
    }

    @Test
    void wideWritePatternsViolate() {
        for (String pat : List.of("*", "iiot.*", "iiot.cmd.*", "iiot.cmd.request.HHI-D01-P03")) {
            AclCatalog c = AclCatalog.parse("principals:\n  - name: rogue\n    write: [\"" + pat + "\"]\n");
            assertFalse(CatalogRules.productionViolations(c).isEmpty(), pat);
        }
        AclCatalog console = AclCatalog.parse("principals:\n  - name: kafka-console\n    write: [iiot.device.state]\n");
        assertFalse(CatalogRules.productionViolations(console).isEmpty());
        AclCatalog ok = AclCatalog.parse("principals:\n  - name: other\n    write: [iiot.cmd.result]\n");
        assertTrue(CatalogRules.productionViolations(ok).isEmpty());
    }

    // ---------- 사이트 코드 ----------

    @Test
    void siteCodeValidation() {
        assertNull(SiteCode.problem("HHI-D01-P03", "D01"));
        assertNull(SiteCode.problem("HHI-D01-P03", null));
        assertNull(SiteCode.problem("HMD-D02-Y101", "D02"));
        for (String bad : new String[] {"", "hhi-d01-p03", "HHI-D01", "HHI_D01_P03", "HHI-D01-P03-X", "HHI-D1-P03", "HHI-D01-3", "HHI/D01/P03",
                "HHI-D01-P03 ", "A-D01-P03"}) {
            assertNotNull(SiteCode.problem(bad, null), bad);
        }
        assertNotNull(SiteCode.problem(null, null));
        assertNotNull(SiteCode.problem("HHI-D02-P03", "D01"), "사업부 불일치");
        assertEquals("bridge-HHI-D01-P03", SiteCode.bridgePrincipal("HHI-D01-P03"));
        assertThrows(IllegalArgumentException.class, () -> SiteCode.require("bad", "D01"));
    }

    // ---------- 접속 패키지 ----------

    @Test
    void connectionPackageContent() throws Exception {
        String ca = "-----BEGIN CERTIFICATE-----\nMIIB\n-----END CERTIFICATE-----";
        ConnectionPackage p = ConnectionPackages.forSite(SITE, "kafka-d01.hhi.local:9093", "mtls", ca);
        assertEquals(SITE, p.site());
        assertEquals("kafka-d01.hhi.local:9093", p.bootstrapServers());
        assertEquals("bridge-HHI-D01-P03", p.principal());
        assertEquals("mtls", p.auth());
        assertEquals("1.0", p.contractVer());
        assertTrue(p.caCert().startsWith("-----BEGIN CERTIFICATE-----"));
        assertEquals(List.of("iiot.raw.HHI-D01-P03", "iiot.device.birth.HHI-D01-P03", "iiot.device.lifecycle",
                "iiot.device.health", "iiot.cmd.result", "iiot.device.shadow.reported"), p.topics().write());
        assertEquals(List.of("iiot.cmd.request.HHI-D01-P03", "iiot.device.shadow.desired.HHI-D01-P03"), p.topics().read());
        // JSON 필드 이름은 스펙 00 §6.5 그대로
        var json = Json.MAPPER.readTree(Json.write(p));
        for (String f : List.of("site", "bootstrapServers", "principal", "auth", "topics", "caCert", "contractVer")) assertTrue(json.has(f), f);
        assertEquals(7, json.size());
        assertTrue(json.get("topics").has("write") && json.get("topics").has("read"));
        // 패키지의 토픽은 카탈로그 ACL 로 모두 허용된다
        Set<AclRule> rules = acls().renderSite(SITE);
        for (String w : p.topics().write()) assertTrue(rules.stream().anyMatch(r -> r.operation().equals("WRITE") && r.coversTopic(w)), w);
        for (String r0 : p.topics().read()) assertTrue(rules.stream().anyMatch(r -> r.operation().equals("READ") && r.coversTopic(r0)), r0);
        assertThrows(IllegalArgumentException.class, () -> ConnectionPackages.forSite(SITE, "x:9093", "mtls", ""));
    }

    @Test
    void areaConfigParsing() {
        KafkaAreaConfig a = KafkaAreaConfig.parse("""
                apiVersion: iiot/v1
                kind: KafkaAreaConfig
                division: D01
                bootstrap: kafka-d01.hhi.local:9093
                cluster:
                  controllers: 3
                  brokers: 3
                  storageGbPerBroker: 500
                  defaults: { replicationFactor: 3, minInsyncReplicas: 2 }
                auth:
                  mode: mtls
                  caFile: /etc/iiot-kafka/ca.pem
                schemaRegistry:
                  upstream: https://schema.hd.local
                console:
                  oidcIssuer: https://sso.hd.local/realms/iiot
                contractVer: "1.0"
                """);
        assertEquals(3, a.rf());
        assertEquals("mtls", a.authMode());
        assertEquals("D01", a.division());
        assertThrows(IllegalArgumentException.class, () -> KafkaAreaConfig.parse("""
                kind: KafkaAreaConfig
                bootstrap: k:9093
                cluster: { controllers: 1, brokers: 1, defaults: { replicationFactor: 3, minInsyncReplicas: 2 } }
                """));
    }
}
