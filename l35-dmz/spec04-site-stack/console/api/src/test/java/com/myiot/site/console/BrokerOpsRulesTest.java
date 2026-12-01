package com.myiot.site.console;

import static org.junit.jupiter.api.Assertions.*;

import com.myiot.contracts.Json;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * v1.1 브로커 운영 규칙 (스펙 04 §4.3–4.5, §8.2.1): 원본 읽기(HOCON), 어긋남 비교 세 종류, ACL 비교, site.yaml 편집,
 * retained 허용 범위, 라이선스 경보 기준, 발행 API 차단.
 */
class BrokerOpsRulesTest {
    static final Path TEMPLATES = Path.of("../../install/templates");
    static final long DAY = License.DAY;

    static Map<String, String> siteValues() {
        Map<String, String> v = new LinkedHashMap<>();
        v.put("site", "HHI-D01-P03");
        v.put("broker.bridgeQueueLen", "200000");
        v.put("broker.edgeMessagesRate", "2000/s");
        return v;
    }

    static Map<String, Object> expected(Map<String, String> v) throws Exception {
        return Hocon.parse(SiteConfig.render(Files.readString(TEMPLATES.resolve("emqx.conf.tmpl")), v));
    }

    // ---- 원본 (§4.4): 설치가 쓰는 바로 그 템플릿을 읽는다 ----

    @Test
    void expectedConfigComesFromTheInstallTemplate() throws Exception {
        Map<String, Object> exp = expected(siteValues());
        assertEquals(200000L, Hocon.at(exp, "zones", "bridge", "mqtt", "max_mqueue_len"));
        assertEquals("2000/s", Hocon.at(exp, "listeners", "ssl", "edge", "messages_rate"));
        assertEquals("10/s", Hocon.at(exp, "listeners", "ssl", "edge", "max_conn_rate"), "site.yaml에 없으면 템플릿의 기본값");
        assertEquals("0.0.0.0:8884", Hocon.at(exp, "listeners", "ssl", "bridge", "bind"));
        assertEquals("ext/v1/${username}/", Hocon.at(exp, "listeners", "ssl", "ext", "mountpoint"));
        assertEquals(false, Hocon.at(exp, "listeners", "tcp", "default", "enable"));
        assertEquals("256KB", Hocon.at(exp, "mqtt", "max_packet_size"));
        assertEquals("deny", Hocon.at(exp, "authorization", "no_match"));
        assertEquals(true, Hocon.at(exp, "zones", "bridge", "force_shutdown", "enable"));
        assertEquals("[tlsv1.3, tlsv1.2]", Hocon.flatten(Hocon.mapAt(exp, "listeners", "ssl", "edge")).get("ssl_options.versions"));
        assertEquals(Map.of("mqtt.max_mqueue_len", "200000", "mqtt.max_inflight", "1024", DriftService.ATTRS, "[grp, svc]"),
                DriftService.zoneObservable(Hocon.mapAt(exp, "zones", "bridge")));
        assertEquals(Map.of(DriftService.ATTRS, "[edge, grp]"), DriftService.zoneObservable(Hocon.mapAt(exp, "zones", "edge")));
        // site.yaml 값이 바뀌면 기대값도 같은 경로에서 바뀐다
        Map<String, String> v = siteValues();
        v.put("broker.bridgeQueueLen", "50000");
        assertEquals(50000L, Hocon.at(expected(v), "zones", "bridge", "mqtt", "max_mqueue_len"));
    }

    @Test
    void hoconReadsEmqxOutputAndWritesBack() {
        Map<String, Object> m = Hocon.parse("""
                mqtt {
                  max_packet_size = "256KB"
                  max_mqueue_len = 1000
                  client_attrs_init = []
                  keepalive_multiplier = 1.5
                }
                delayed {enable = true, max_delayed_messages = 0}
                actions {}
                a.b.c = x   # 주석
                a.b { d = [ { k = v, n = 1 }, { k = "w" } ] }
                """);
        assertEquals("256KB", Hocon.at(m, "mqtt", "max_packet_size"));
        assertEquals(1000L, Hocon.at(m, "mqtt", "max_mqueue_len"));
        assertEquals(1.5, Hocon.at(m, "mqtt", "keepalive_multiplier"));
        assertEquals(true, Hocon.at(m, "delayed", "enable"));
        assertEquals("x", Hocon.at(m, "a", "b", "c"));
        assertEquals("w", Hocon.flatten(m).get("a.b.d[1].k"));
        // 쓴 것을 다시 읽으면 같다
        assertEquals(m, Hocon.parse(Hocon.write(m)));
        Object attrs = List.of(Map.of("expression", "nth(1, regex_extract(dn, 'OU=([^,]+)'))", "set_as_attr", "grp"));
        assertEquals(attrs, Hocon.at(Hocon.parse("zones.edge.mqtt.client_attrs_init = " + Hocon.write(attrs) + "\n"), "zones", "edge", "mqtt", "client_attrs_init"));
        assertEquals("\"a\\\"b\"", Hocon.write("a\"b"));
        assertThrows(IllegalArgumentException.class, () -> Hocon.parse("a { b = 1"));
    }

    // ---- 어긋남 비교 (§4.4 표) ----

    @Test
    void driftHasThreeKinds() {
        Map<String, String> exp = new LinkedHashMap<>();
        exp.put("mqtt.max_mqueue_len", "200000");
        exp.put("mqtt.max_inflight", "1024");
        exp.put("bind", "0.0.0.0:8883");
        exp.put("enable", "true");
        Map<String, String> act = Map.of("mqtt.max_mqueue_len", "1000", "bind", "8883", "enable", "true", "acceptors", "16");
        List<Drift.Item> d = Drift.compare("zone", "bridge", exp, act, Set.of());
        assertEquals(2, d.size(), "표기만 다른 bind와 원본에 없는 acceptors는 차이가 아니다");
        Drift.Item value = d.get(0), missing = d.get(1);
        assertEquals(Drift.VALUE, value.kind());
        assertEquals("zone:bridge:mqtt.max_mqueue_len", value.id());
        assertEquals("200000", value.expected());
        assertEquals("1000", value.actual());
        assertEquals(Drift.REVERT, value.action());
        assertEquals(Drift.MISSING, missing.kind());
        assertEquals(Drift.REAPPLY, missing.action());
        assertEquals("zones.bridge.mqtt.max_mqueue_len", DriftService.sourcePath(value));
        assertEquals("listeners.ssl.edge.ssl_options.verify",
                DriftService.sourcePath(Drift.value("listener", "listener:ssl:edge:ssl_options.verify", "x", "a", "b", null)));
        assertTrue(Drift.same("x", "\"2000/s\"", "2000/s"));
        assertTrue(Drift.same("max_connections", "10000", "10000.0"));
        assertFalse(Drift.same("messages_rate", "2000/s", "5/s"));
        assertTrue(Drift.compare("zone", "bridge", exp, exp, Set.of()).isEmpty());
    }

    @Test
    void aclDiffFindsExtraMissingAndOrder() throws Exception {
        String acl = SiteConfig.renderAcl(Files.readString(TEMPLATES.resolve("acl.conf.tmpl")), siteValues(), List.of());
        List<String> rules = Drift.aclRules(acl);
        assertEquals("{deny, all, all, [\"spBv1.0/+/DCMD/#\"]}", rules.get(0));
        assertEquals("{deny, all}", rules.get(rules.size() - 1));
        assertTrue(rules.stream().noneMatch(r -> r.contains("%%")));
        // 주석·공백·줄바꿈만 다르면 차이 없음
        assertTrue(Drift.aclDiff(acl, acl.replace("\n", "\n\n%% 주석\n").replace(", ", ",   ")).isEmpty());
        // 누가 더한 규칙
        String rogue = "{allow, {username, \"intruder\"}, all, [\"#\"]}.\n" + acl;
        List<Drift.Item> extra = Drift.aclDiff(acl, rogue);
        assertEquals(1, extra.size());
        assertEquals(Drift.EXTRA, extra.get(0).kind());
        assertEquals(Drift.DELETE, extra.get(0).action());
        assertTrue(extra.get(0).actual().contains("intruder"));
        // 적용이 빠진 규칙
        List<Drift.Item> missing = Drift.aclDiff(acl, acl.replace("{deny, all, all, [\"spBv1.0/+/DCMD/#\"]}.", ""));
        assertEquals(1, missing.size());
        assertEquals(Drift.MISSING, missing.get(0).kind());
        assertTrue(missing.get(0).expected().contains("DCMD"));
        // 규칙은 같고 순서만 다름
        String reordered = "{deny, all}.\n" + acl.substring(0, acl.lastIndexOf("{deny, all}."));
        List<Drift.Item> order = Drift.aclDiff(acl, reordered);
        assertEquals(1, order.size());
        assertEquals("acl:order", order.get(0).id());
        // 가상 엣지 규칙은 원본의 일부다
        String withExt = SiteConfig.renderAcl(Files.readString(TEMPLATES.resolve("acl.conf.tmpl")), siteValues(), List.of("EXT-LORA01-01"));
        assertEquals(2, Drift.aclDiff(withExt, acl).size());
    }

    // ---- site.yaml 편집 (§4.4: 원본을 먼저 고친다) ----

    @Test
    void siteYamlEditKeepsCommentsAndOtherLines() throws Exception {
        String yaml = Files.readString(Path.of("../../install/site.yaml"));
        String out = SiteConfig.setYaml(yaml, "broker.edgeMessagesRate", "1500/s");
        out = SiteConfig.setYaml(out, "broker.bridgeQueueLen", "150000");
        assertTrue(out.contains("  edgeMessagesRate: \"1500/s\""));
        assertTrue(out.contains("  bridgeQueueLen: 150000"));
        assertTrue(out.contains("licenseFile: /etc/iiot-site/emqx.lic        # EMQX Enterprise 전용"), "다른 줄과 주석은 그대로");
        assertEquals(yaml.lines().count(), out.lines().count());
        var tree = com.myiot.contracts.Yaml.MAPPER.readTree(out);
        assertEquals("1500/s", tree.path("broker").path("edgeMessagesRate").asText());
        assertEquals(150000, tree.path("broker").path("bridgeQueueLen").asInt());
        assertEquals("10/s", tree.path("broker").path("edgeMaxConnRate").asText());
        assertEquals(5000, tree.path("bridge").path("kafkaOfflineAfterMs").asInt());
        // 줄 끝 주석이 있는 값, 없는 키, 없는 섹션
        String small = "site: X\nbroker:\n  # 설명\n  nodes: 1   # 노드 수\nbridge:\n  hostId: bridge-X\n";
        assertTrue(SiteConfig.setYaml(small, "broker.nodes", "3").contains("  nodes: 3   # 노드 수"));
        String added = SiteConfig.setYaml(small, "broker.extMessagesRate", "50/s");
        assertEquals("50/s", com.myiot.contracts.Yaml.MAPPER.readTree(added).path("broker").path("extMessagesRate").asText());
        assertEquals("bridge-X", com.myiot.contracts.Yaml.MAPPER.readTree(added).path("bridge").path("hostId").asText());
        String section = SiteConfig.setYaml("site: X\n", "broker.bridgeQueueLen", "1000");
        assertEquals(1000, com.myiot.contracts.Yaml.MAPPER.readTree(section).path("broker").path("bridgeQueueLen").asInt());
        // bridge.hostId 같은 다른 섹션의 같은 이름은 건드리지 않는다
        String two = "a:\n  k: 1\nb:\n  k: 2\n";
        assertEquals("a:\n  k: 1\nb:\n  k: 9\n", SiteConfig.setYaml(two, "b.k", "9"));
    }

    @Test
    void limitValuesAreValidated() {
        assertEquals("1500/s", BrokerService.validateLimit("edgeMessagesRate", " 1500/s "));
        assertEquals("150000", BrokerService.validateLimit("bridgeQueueLen", "150000"));
        assertThrows(IllegalArgumentException.class, () -> BrokerService.validateLimit("edgeMessagesRate", "fast"));
        assertThrows(IllegalArgumentException.class, () -> BrokerService.validateLimit("bridgeQueueLen", "10"));
        assertThrows(IllegalArgumentException.class, () -> BrokerService.validateLimit("bridgeQueueLen", "2000/s"));
    }

    // ---- retained 허용 범위 (§8.2.1) ----

    @Test
    void retainedRangeGuard() {
        assertTrue(BrokerOpsService.retainedAllowed("spBv1.0/STATE/bridge-HHI-D01-P03"));
        assertTrue(BrokerOpsService.retainedAllowed("spBv1.0/STATE/old/host"));
        assertTrue(BrokerOpsService.retainedAllowed("iiot/v1/HHI-D01-P03/WELD-EDGE-012/shadow/desired"));
        assertTrue(BrokerOpsService.retainedAllowed("iiot/v1/G/E/shadow"));
        for (String t : new String[] {"spBv1.0/HHI-D01-P03/NBIRTH/WELD-EDGE-012", "spBv1.0/HHI-D01-P03/DDATA/E/D", "iiot/v1/G/E/cmd/req",
                "iiot/v1/G/shadow/desired", "iiot/v1/G/E/X/shadow/desired", "other/topic", "$SYS/brokers", "spBv1.0/STATEX/a",
                "spBv1.0/STATE/#", "spBv1.0/STATE/+", "iiot/v1/+/+/shadow/desired", "#", "", " "}) {
            assertFalse(BrokerOpsService.retainedAllowed(t), t);
        }
        assertFalse(BrokerOpsService.retainedAllowed(null));
        assertTrue(BrokerOpsService.matches("a/+/c", "a/b/c"));
        assertFalse(BrokerOpsService.matches("a/+/c", "a/b/c/d"));
        assertTrue(BrokerOpsService.matches("a/#", "a"));
    }

    // ---- 라이선스 경보 기준 (§4.3) ----

    @Test
    void licenseAlarmThresholds() throws Exception {
        long now = 1_800_000_000_000L;
        assertFalse(License.expiryAlarm(null, now), "라이선스가 없으면 만료 경보도 없다");
        assertFalse(License.expiryAlarm(now + 30 * DAY + 1, now));
        assertTrue(License.expiryAlarm(now + 30 * DAY, now), "30일 전부터");
        assertTrue(License.expiryAlarm(now + DAY, now));
        assertTrue(License.expiryAlarm(now - DAY, now), "이미 만료");
        assertFalse(License.connectionAlarm(80, 100L), "정확히 80%는 초과가 아니다");
        assertTrue(License.connectionAlarm(81, 100L));
        assertFalse(License.connectionAlarm(1000, null));
        assertFalse(License.connectionAlarm(5, 0L));

        // 오픈소스: 라이선스 없음
        License oss = License.of("5.8.3", "Opensource", null, null, null, 7, now);
        assertEquals(License.OPEN_SOURCE_LABEL, oss.editionLabel());
        assertFalse(oss.licensed());
        assertNull(oss.expiryAt());
        assertNull(oss.maxConnections());
        assertFalse(oss.expiryAlarm() || oss.connectionAlarm());
        // 오픈소스 + site.yaml 대체값: 경보 규칙만 돈다
        String in20 = java.time.Instant.ofEpochMilli(now + 20 * DAY).toString().substring(0, 10);
        License dev = License.of("5.8.3", "Opensource", null, in20, "8", 7, now);
        assertEquals(License.OPEN_SOURCE_LABEL, dev.editionLabel());
        assertTrue(dev.source().startsWith("site.yaml"));
        assertTrue(dev.expiryAlarm());
        assertTrue(dev.daysLeft() >= 19 && dev.daysLeft() <= 20);
        assertTrue(dev.connectionAlarm());
        assertEquals(87.5, dev.usagePct());
        // Enterprise: GET /license 값이 우선하고 대체값은 쓰지 않는다
        var lic = Json.MAPPER.readTree("{\"customer\":\"HD\",\"expiry_at\":\"2099-01-01\",\"max_connections\":10000,\"type\":\"official\"}");
        License ent = License.of("5.8.3", "Enterprise", lic, in20, "8", 7, now);
        assertTrue(ent.licensed());
        assertEquals("emqx", ent.source());
        assertEquals(10000L, ent.maxConnections());
        assertFalse(ent.expiryAlarm() || ent.connectionAlarm());
        assertEquals("HD", ent.customer());
        assertNull(License.parseDate("soon"));
    }

    // ---- 콘솔은 발행하지 않는다 (§4.5) ----

    @Test
    void consoleNeverCallsThePublishApi() {
        assertThrows(IllegalArgumentException.class, () -> EmqxClient.guard("/publish"));
        assertThrows(IllegalArgumentException.class, () -> EmqxClient.guard("/publish/bulk"));
        assertEquals("/mqtt/retainer/messages?topic={f}", EmqxClient.guard("/mqtt/retainer/messages?topic={f}"));
        assertEquals("/clients/{id}", EmqxClient.guard("/clients/{id}"));
    }
}
