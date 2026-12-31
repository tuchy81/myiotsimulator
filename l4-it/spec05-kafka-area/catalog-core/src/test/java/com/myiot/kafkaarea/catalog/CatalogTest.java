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
        assertEquals("1.1", c.contractVer());
        assertEquals(8, c.shared().size());
        assertEquals(8, c.perSite().size(), "v1.1: 사이트별 8개 (B03 리더 선출 토픽)");
        List<TopicSpec> site = c.siteTopics(SITE, (short) 3);
        assertEquals(Set.of(KafkaTopics.raw(SITE), KafkaTopics.birth(SITE), KafkaTopics.std(SITE), KafkaTopics.unmapped(SITE),
                KafkaTopics.dlq(SITE), KafkaTopics.cmdRequest(SITE), KafkaTopics.shadowDesired(SITE), KafkaTopics.bridgeLeader(SITE)),
                site.stream().map(TopicSpec::name).collect(Collectors.toSet()));
        Map<String, TopicSpec> m = c.expand(List.of(SITE), (short) 3).stream().collect(Collectors.toMap(TopicSpec::name, s -> s));
        assertEquals(16, m.size());
        // B03: 리더 선출 토픽 = 파티션 1, 보존 1시간, delete (INTERFACES-v2.2 §4)
        TopicSpec leader = m.get(KafkaTopics.bridgeLeader(SITE));
        assertEquals(1, leader.partitions());
        assertEquals("delete", leader.configs().get("cleanup.policy"));
        assertEquals(String.valueOf(3_600_000L), leader.configs().get("retention.ms"));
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
        // B03: 리더 선출 토픽 Read·Write·Describe, 그룹 bridge-{site}-leader Read
        String leader = KafkaTopics.bridgeLeader(SITE);
        for (String op : List.of("READ", "WRITE", "DESCRIBE")) assertTrue(r.contains(new AclRule(p, "TOPIC", leader, "LITERAL", op, "ALLOW", "*")), op);
        assertTrue(r.contains(new AclRule(p, "GROUP", p + "-leader", "LITERAL", "READ", "ALLOW", "*")), "컨슈머 그룹 bridge-{site}-leader");
        // B03 스탠바이: iiot.device.birth.{site} Read·Describe
        for (String op : List.of("READ", "WRITE", "DESCRIBE")) assertTrue(r.contains(new AclRule(p, "TOPIC", KafkaTopics.birth(SITE), "LITERAL", op, "ALLOW", "*")), "birth " + op);
        // 쓰기 6+1, 읽기 2+2, describe 2×2 (DESCRIBE·DESCRIBE_CONFIGS), 그룹 2, IdempotentWrite 1
        assertEquals(7 + 4 + 4 + 2 + 1, r.size());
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
        // v1.1: EXTRA 에는 종류가 붙는다 (원본에 없는 계정 / 넓어진 권한)
        assertEquals(List.of(new AclDiff.Drift(AclDiff.Kind.MISSING, removed), new AclDiff.Drift(AclDiff.Kind.EXTRA, extra, AclDiff.UNKNOWN_PRINCIPAL)), d);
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
        assertEquals("1.1", p.contractVer());
        assertTrue(p.caCert().startsWith("-----BEGIN CERTIFICATE-----"));
        assertEquals(List.of("iiot.raw.HHI-D01-P03", "iiot.device.birth.HHI-D01-P03", "iiot.device.lifecycle",
                "iiot.device.health", "iiot.cmd.result", "iiot.device.shadow.reported", "iiot.bridge.leader.HHI-D01-P03"), p.topics().write());
        assertEquals(List.of("iiot.cmd.request.HHI-D01-P03", "iiot.device.shadow.desired.HHI-D01-P03", "iiot.bridge.leader.HHI-D01-P03",
                "iiot.device.birth.HHI-D01-P03"), p.topics().read());
        // 계약 목록은 모두 들어 있다 (브리지·사이트 콘솔의 패키지 검사는 포함 여부만 본다)
        assertTrue(p.topics().write().containsAll(ConnectionPackage.bridgeTopics(SITE).write()));
        assertTrue(p.topics().read().containsAll(ConnectionPackage.bridgeTopics(SITE).read()));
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

    // ---------- v1.1: 계정 (스펙 05 §5), S5-12 의 새 주체 ----------

    @Test
    void maintPrincipalHasExactlyWhatTheSpecLists() throws Exception {
        AclCatalog.Principal m = acls().find("kafka-console-maint");
        assertNotNull(m);
        assertEquals(List.of("iiot.device.birth.*"), m.write());
        assertEquals(List.of("iiot.dlq.*", "iiot.unmapped.*"), m.delete());
        assertTrue(m.read().isEmpty() && m.describe().isEmpty() && m.allGroups().isEmpty() && m.cluster().isEmpty());
        Set<AclRule> rules = AclCatalog.render(m);
        assertEquals(Set.of(
                new AclRule("kafka-console-maint", "TOPIC", "iiot.device.birth.", "PREFIXED", "WRITE", "ALLOW", "*"),
                new AclRule("kafka-console-maint", "CLUSTER", "kafka-cluster", "LITERAL", "IDEMPOTENT_WRITE", "ALLOW", "*"),
                new AclRule("kafka-console-maint", "TOPIC", "iiot.dlq.", "PREFIXED", "DELETE", "ALLOW", "*"),
                new AclRule("kafka-console-maint", "TOPIC", "iiot.unmapped.", "PREFIXED", "DELETE", "ALLOW", "*")), rules);
        // 삭제 권한은 raw·std·명령 토픽에 닿지 않는다
        for (String t : List.of("iiot.raw." + SITE, "iiot.std." + SITE, "iiot.cmd.request." + SITE, "iiot.device.birth." + SITE)) {
            assertTrue(rules.stream().noneMatch(r -> r.operation().equals("DELETE") && r.coversTopic(t)), t);
        }
        assertTrue(rules.stream().noneMatch(r -> r.operation().equals("WRITE") && r.mayCoverTopicPrefix("iiot.cmd.request.")));
    }

    @Test
    void consolePrincipalIsReadOnlyWithDocumentedExtension() throws Exception {
        Set<AclRule> rules = AclCatalog.render(acls().find("kafka-console"));
        assertEquals(Set.of("READ", "DESCRIBE", "DESCRIBE_CONFIGS"), rules.stream().map(AclRule::operation).collect(Collectors.toSet()));
        // 스펙 발췌에 더한 것은 클러스터 DESCRIBE_CONFIGS 하나 (브로커 설정 읽기)
        assertTrue(rules.contains(new AclRule("kafka-console", "CLUSTER", "kafka-cluster", "LITERAL", "DESCRIBE_CONFIGS", "ALLOW", "*")));
        // cluster 에는 읽기 동작만 적을 수 있다
        assertThrows(IllegalArgumentException.class, () -> AclCatalog.parse("principals:\n  - name: x\n    cluster: [alter]\n"));
        assertThrows(IllegalArgumentException.class, () -> AclCatalog.parse("principals:\n  - name: x\n    cluster: [alterConfigs]\n"));
    }

    @Test
    void s5_12RulesWithMaintPrincipal() throws Exception {
        assertEquals(List.of(), CatalogRules.productionViolations(acls()));
        assertEquals(List.of(), CatalogRules.productionViolations(acls().render(List.of(SITE))));
        // 스펙에 없는 권한을 하나라도 더 주면 위반이다
        for (String extra : List.of("    read: [\"iiot.raw.*\"]\n", "    describe: [\"*\"]\n", "    groups: [\"c09-*\"]\n",
                "    delete: [\"iiot.raw.*\"]\n", "    delete: [\"iiot.*\"]\n", "    write: [iiot.device.lifecycle]\n",
                "    write: [\"iiot.dlq.*\"]\n", "    cluster: [describeConfigs]\n")) {
            AclCatalog c = AclCatalog.parse("principals:\n  - name: kafka-console-maint\n" + extra);
            assertFalse(CatalogRules.productionViolations(c).isEmpty(), extra);
        }
        // 실제 클러스터의 ACL 로도 잡는다 (누가 직접 넓힌 경우)
        Set<AclRule> widened = new java.util.TreeSet<>(acls().render(List.of(SITE)));
        widened.add(new AclRule("kafka-console-maint", "TOPIC", "iiot.raw.", "PREFIXED", "DELETE", "ALLOW", "*"));
        assertEquals(1, CatalogRules.productionViolations(widened).size());
        // kafka-console 에 삭제·변경 권한을 주는 것도 위반
        Set<AclRule> console = new java.util.TreeSet<>(acls().render(List.of(SITE)));
        console.add(new AclRule("kafka-console", "TOPIC", "iiot.dlq.", "PREFIXED", "DELETE", "ALLOW", "*"));
        console.add(new AclRule("kafka-console", "CLUSTER", "kafka-cluster", "LITERAL", "ALTER_CONFIGS", "ALLOW", "*"));
        assertEquals(2, CatalogRules.productionViolations(console).size());
        // 명령 토픽 쓰기는 여전히 c10-command 뿐
        AclCatalog rogue = AclCatalog.parse("principals:\n  - name: kafka-console-maint\n    write: [\"iiot.cmd.request.*\"]\n");
        assertTrue(CatalogRules.productionViolations(rogue).stream().anyMatch(v -> v.contains("c10-command")));
    }

    // ---------- v1.1: 어긋남의 새 종류 (스펙 05 §5.1) ----------

    @Test
    void aclDriftDistinguishesWidenedAndUnknownPrincipal() throws Exception {
        Set<AclRule> exp = acls().render(List.of(SITE));
        Set<AclRule> act = new java.util.TreeSet<>(exp);
        AclRule widened = new AclRule("c09-ingest", "TOPIC", "iiot.cmd.result", "LITERAL", "WRITE", "ALLOW", "*");
        AclRule unknown = new AclRule("someone", "TOPIC", "iiot.raw." + SITE, "LITERAL", "READ", "ALLOW", "*");
        act.add(widened);
        act.add(unknown);
        List<AclDiff.Drift> d = AclDiff.diff(exp, act);
        assertEquals(2, d.size());
        assertEquals(AclDiff.WIDENED, d.stream().filter(x -> x.rule().equals(widened)).findFirst().orElseThrow().category());
        assertEquals(AclDiff.UNKNOWN_PRINCIPAL, d.stream().filter(x -> x.rule().equals(unknown)).findFirst().orElseThrow().category());
        assertTrue(d.stream().allMatch(x -> x.kind() == AclDiff.Kind.EXTRA));
    }

    static KafkaAreaConfig area(int brokers, int rf, int isr) {
        return KafkaAreaConfig.parse("kind: KafkaAreaConfig\nbootstrap: k:9093\ncluster: { controllers: " + brokers + ", brokers: " + brokers
                + ", defaults: { replicationFactor: " + rf + ", minInsyncReplicas: " + isr + " } }\n");
    }

    static Map<String, ClusterBaseline.Entry> broker(Map<String, String> expected) {
        Map<String, ClusterBaseline.Entry> m = new java.util.HashMap<>();
        expected.forEach((k, v) -> m.put(k, new ClusterBaseline.Entry(v, "STATIC_BROKER_CONFIG")));
        return m;
    }

    @Test
    void clusterBaselineDiff() {
        Map<String, String> exp = ClusterBaseline.expected(area(3, 3, 2));
        assertEquals("false", exp.get("auto.create.topics.enable"));
        assertEquals("2", exp.get("min.insync.replicas"));
        assertEquals("3", exp.get("default.replication.factor"));
        assertEquals("required", exp.get("ssl.client.auth"));
        Map<Integer, Map<String, ClusterBaseline.Entry>> actual = new java.util.TreeMap<>();
        for (int id = 1; id <= 3; id++) actual.put(id, broker(exp));
        assertTrue(ClusterBaseline.diff(exp, actual).isEmpty());

        // 명령줄 도구로 min.insync.replicas 를 1 로 (클러스터 기본값) → 브로커 3대 모두, 되돌릴 수 있음
        for (int id = 1; id <= 3; id++) actual.get(id).put("min.insync.replicas", new ClusterBaseline.Entry("1", "DYNAMIC_DEFAULT_BROKER_CONFIG"));
        List<ClusterBaseline.Drift> d = ClusterBaseline.diff(exp, actual);
        assertEquals(3, d.size());
        assertTrue(d.stream().allMatch(x -> x.key().equals("min.insync.replicas") && x.revertible() && x.scope().equals("CLUSTER_DEFAULT")
                && x.expected().equals("2") && x.actual().equals("1")));

        // 브로커 하나에만 건 값
        for (int id = 1; id <= 3; id++) actual.put(id, broker(exp));
        actual.get(2).put("min.insync.replicas", new ClusterBaseline.Entry("1", "DYNAMIC_BROKER_CONFIG"));
        d = ClusterBaseline.diff(exp, actual);
        assertEquals(1, d.size());
        assertEquals(2, d.get(0).brokerId());
        assertEquals("BROKER", d.get(0).scope());

        // 토픽 자동 생성이 켜진 브로커 (정적 설정) → 어긋남이지만 콘솔이 되돌릴 수 없다
        actual.put(2, broker(exp));
        actual.get(1).put("auto.create.topics.enable", new ClusterBaseline.Entry("true", "STATIC_BROKER_CONFIG"));
        d = ClusterBaseline.diff(exp, actual);
        assertEquals(1, d.size());
        assertFalse(d.get(0).revertible());
        assertEquals("STATIC", d.get(0).scope());
        // 설정이 아예 안 보이는 경우도 어긋남
        actual.get(1).remove("ssl.client.auth");
        assertEquals(2, ClusterBaseline.diff(exp, actual).size());
    }

    @Test
    void partitionExcessIsFixedInTheSourceNotTheCluster() throws Exception {
        String yaml = res("topics.yaml");
        TopicCatalog c = TopicCatalog.parse(yaml);
        // 실제 파티션이 원본보다 많다 → PARTITION_EXCEEDS, 클러스터에는 적용할 수 없다
        List<TopicSpec> exp = c.expand(List.of(SITE), (short) 1);
        List<ActualTopic> act = new ArrayList<>();
        for (TopicSpec s : exp) act.add(s.name().equals("iiot.cmd.result") ? new ActualTopic(s.name(), 9, 1, s.configs()) : actual(s));
        List<CatalogDiff.Drift> d = CatalogDiff.topics(exp, act);
        assertEquals(1, d.size());
        assertEquals(CatalogDiff.Kind.PARTITION_EXCEEDS, d.get(0).kind());
        assertFalse(d.get(0).applicable());
        // 원본을 실제에 맞춘다: 그 줄의 숫자만 바뀌고 나머지는 그대로
        assertEquals("iiot.cmd.result", TopicCatalogEditor.entryNameOf(c, "iiot.cmd.result"));
        String edited = TopicCatalogEditor.setPartitions(yaml, "iiot.cmd.result", 9);
        TopicCatalog c2 = TopicCatalog.parse(edited);
        assertEquals(9, TopicCatalogEditor.partitionsOf(c2, "iiot.cmd.result"));
        assertTrue(CatalogDiff.topics(c2.expand(List.of(SITE), (short) 1), act).isEmpty());
        assertEquals(yaml.lines().count(), edited.lines().count());
        assertEquals(1, java.util.stream.IntStream.range(0, (int) yaml.lines().count())
                .filter(i -> !yaml.lines().toList().get(i).equals(edited.lines().toList().get(i))).count());
        assertTrue(edited.contains("# 토픽 카탈로그"), "주석은 남는다");
        // 사이트별 항목은 틀 이름으로 고친다
        assertEquals("iiot.raw.{site}", TopicCatalogEditor.entryNameOf(c, "iiot.raw." + SITE));
        assertEquals("iiot.device.birth.{site}", TopicCatalogEditor.entryNameOf(c, "iiot.device.birth." + SITE));
        assertNull(TopicCatalogEditor.entryNameOf(c, "manual.test"));
        TopicCatalog c3 = TopicCatalog.parse(TopicCatalogEditor.setPartitions(yaml, "iiot.raw.{site}", 24));
        assertEquals(24, c3.siteTopics(SITE, (short) 1).stream().filter(t -> t.name().equals("iiot.raw." + SITE)).findFirst().orElseThrow().partitions());
        assertEquals(6, TopicCatalogEditor.partitionsOf(c3, "iiot.device.birth.{site}"));
        // 줄일 수는 없다
        assertThrows(IllegalArgumentException.class, () -> TopicCatalogEditor.setPartitions(yaml, "iiot.cmd.result", 3));
        assertThrows(IllegalArgumentException.class, () -> TopicCatalogEditor.setPartitions(yaml, "no.such.topic", 3));
    }

    // ---------- v2.2: 허브 서비스 주체 (B09, INTERFACES-v2.2 §6) ----------

    @Test
    void hubServicePrincipalsMatchB09() throws Exception {
        Set<AclRule> all = acls().render(List.of(SITE));
        // c09-ingest: unmapped 재처리를 위해 iiot.unmapped.* 도 읽는다
        assertTrue(all.contains(new AclRule("c09-ingest", "TOPIC", "iiot.unmapped.", "PREFIXED", "READ", "ALLOW", "*")));
        assertTrue(all.contains(new AclRule("c09-ingest", "TOPIC", "iiot.registry.change", "LITERAL", "READ", "ALLOW", "*")));
        assertTrue(all.contains(new AclRule("c11-registry", "TOPIC", "iiot.device.shadow.reported", "LITERAL", "READ", "ALLOW", "*")));
        assertTrue(all.contains(new AclRule("c11-registry", "TOPIC", "iiot.device.shadow.desired.", "PREFIXED", "WRITE", "ALLOW", "*")));
        assertTrue(all.contains(new AclRule("c11-registry", "GROUP", "c11-", "PREFIXED", "READ", "ALLOW", "*")));
        assertTrue(all.contains(new AclRule("c12-state", "TOPIC", "iiot.device.lifecycle", "LITERAL", "READ", "ALLOW", "*")));
        assertTrue(all.contains(new AclRule("c12-state", "TOPIC", "iiot.device.health", "LITERAL", "READ", "ALLOW", "*")));
        assertTrue(all.contains(new AclRule("c12-state", "TOPIC", "iiot.device.state", "LITERAL", "WRITE", "ALLOW", "*")));
        assertTrue(all.contains(new AclRule("c12-state", "TOPIC", "iiot.device.state", "LITERAL", "READ", "ALLOW", "*")));
        assertTrue(all.contains(new AclRule("c13-registry", "TOPIC", "iiot.registry.change", "LITERAL", "WRITE", "ALLOW", "*")));
        assertTrue(all.contains(new AclRule("c14-sink", "TOPIC", "iiot.std.", "PREFIXED", "READ", "ALLOW", "*")));
        assertTrue(all.contains(new AclRule("c14-sink", "GROUP", "c14-", "PREFIXED", "READ", "ALLOW", "*")));
        // 레지스트리 변경 이벤트를 쓰는 주체는 c13-registry 하나다
        assertEquals(Set.of("c13-registry"), all.stream().filter(r -> r.operation().equals("WRITE") && r.coversTopic(KafkaTopics.REGISTRY_CHANGE))
                .map(AclRule::principal).collect(Collectors.toSet()));
        // iiot.std 를 쓰는 주체는 c09-ingest 하나, c14-sink 는 쓰기 권한이 없다
        assertEquals(Set.of("c09-ingest"), all.stream().filter(r -> r.operation().equals("WRITE") && r.coversTopic(KafkaTopics.std(SITE)))
                .map(AclRule::principal).collect(Collectors.toSet()));
        assertTrue(all.stream().noneMatch(r -> r.principal().equals("c14-sink") && r.operation().contains("WRITE")));
        assertEquals(List.of(), CatalogRules.productionViolations(acls()));
    }

    @Test
    void siteListIsTheSourceForPerSiteExpansion() {
        SiteList l = SiteList.parse("").with("HHI-D01-P04", SiteList.ACTIVE).with(SITE, SiteList.ACTIVE).with("HHI-D01-P04", SiteList.STOPPED);
        assertEquals(List.of(SITE, "HHI-D01-P04"), l.codes());
        assertEquals(List.of(SITE), l.activeCodes(), "중지한 사이트는 계정·ACL 대상이 아니다");
        SiteList back = SiteList.parse(l.toYaml());
        assertEquals(l, back);
        assertEquals(List.of(SITE), back.without("HHI-D01-P04").codes());
        assertTrue(SiteList.parse(new SiteList(List.of()).toYaml()).sites().isEmpty());
        assertThrows(IllegalArgumentException.class, () -> SiteList.parse("sites:\n  - { code: HHI-D01-P03, status: gone }\n"));
        assertThrows(IllegalArgumentException.class, () -> SiteList.parse("sites:\n  - { code: A-1, status: active }\n  - { code: A-1 }\n"));
    }
}
