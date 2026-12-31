package com.myiot.edge.testkit;

import static org.junit.jupiter.api.Assertions.*;

import com.myiot.contracts.jws.CommandJws;
import com.myiot.contracts.payload.CommandClaims;
import com.myiot.contracts.payload.Quality;
import com.myiot.contracts.sparkplug.SparkplugCodec;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import org.eclipse.tahu.protobuf.SparkplugBProto.DataType;
import org.eclipse.tahu.protobuf.SparkplugBProto.Payload;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 번들 정책 검사(S3-16), 명령 시험 서명기, 저널 검사기. */
class TestkitTest {
    static final Path BUNDLE = Path.of("../bundle");

    // ---------------------------------------------------------------- S3-16

    @Test
    void bundleComposePassesPolicyWithZeroViolations() throws Exception {
        String compose = Files.readString(BUNDLE.resolve("compose.yaml"));
        assertEquals(List.of(), PolicyCheck.checkCompose(compose, false));
        assertEquals(List.of(), PolicyCheck.checkBundleYaml(Files.readString(BUNDLE.resolve("bundle.yaml"))));
        // 저장소의 파일은 다이제스트 자리 표시를 쓴다. CI가 채운 뒤에는 --final로 다시 본다
        assertFalse(PolicyCheck.checkCompose(compose, true).isEmpty());
        String filled = compose.replace(PolicyCheck.ZERO_DIGEST, "ab".repeat(32));
        assertEquals(List.of(), PolicyCheck.checkCompose(filled, true));
        // 번들 2.0.0 (B05): collectorHost 다이제스트도 CI가 채운다
        String bundle = Files.readString(BUNDLE.resolve("bundle.yaml"));
        assertFalse(PolicyCheck.checkBundleYaml(bundle, true).isEmpty());
        assertEquals(List.of(), PolicyCheck.checkBundleYaml(bundle.replace(PolicyCheck.ZERO_DIGEST, "cd".repeat(32)), true));
    }

    // ---------------------------------------------------------------- B05 드라이버 서비스 (R12, S3-31)

    @Test
    void bundleHasNoStaticCollectorsAndDriverTemplatePassesR12() throws Exception {
        String compose = Files.readString(BUNDLE.resolve("compose.yaml"));
        assertFalse(compose.contains("collector-opcua:") || compose.contains("collector-modbus:") || compose.contains("collector-lora:"),
                "수집 서비스는 드라이버 팩 템플릿으로만 만든다 (S3-31)");
        // 정적 collector 서비스가 다시 들어오면 잡는다
        String withCollector = compose.replaceFirst("(?m)^networks:", "  collector-opcua:\n    image: x\nnetworks:");
        assertTrue(PolicyCheck.checkCompose(withCollector, false).stream().anyMatch(x -> x.startsWith("S3 collector-opcua: unknown service")));

        String tmpl = Files.readString(BUNDLE.resolve(PolicyCheck.DRIVER_TEMPLATE));
        assertEquals(List.of(), PolicyCheck.checkDriverTemplate(tmpl));
        Map<String, String> breaks = Map.of(
                "T4", tmpl.replace("      - /opt/iiot/current/render/connectors:/opt/iiot/current/render/connectors:ro\n",
                        "      - /opt/iiot/current/render/connectors:/opt/iiot/current/render/connectors:ro\n      - /etc:/host-etc:ro\n"),
                "T2 R12", tmpl.replace("    read_only: true\n", ""),
                "T8", tmpl.replace("    oom_score_adj: 0\n", "    oom_score_adj: 0\n    cap_add: [NET_ADMIN]\n"),
                "T0", tmpl.replace("{{.Memory}}", "{{ env \"X\" }}"),
                "T5", tmpl.replace("networks: [edge-internal, edge-ot-{{.Name}}]", "networks: [edge-internal, edge-uplink]"));
        breaks.forEach((rule, t) -> {
            assertNotEquals(tmpl, t, rule + ": 변조가 적용되지 않았다");
            List<String> v = PolicyCheck.checkDriverTemplate(t);
            assertTrue(v.stream().anyMatch(x -> x.startsWith(rule)), rule + " not reported: " + v);
        });
        assertTrue(Files.readString(BUNDLE.resolve("config/driver-denylist.yaml")).contains("digests: []"));
    }

    // ---------------------------------------------------------------- 번들 3.1.0 (점검 A-02 §5.1, S3-41): 로컬 버스 계정은 번들에 없다

    /** bundle/ci/build-bundle.sh assemble과 같은 방법으로 번들 디렉터리를 만든다 (다이제스트·공개키 제외). */
    static Path assemble(Path out) throws Exception {
        Files.createDirectories(out.resolve("config"));
        Files.createDirectories(out.resolve("trust"));
        Files.copy(BUNDLE.resolve("bundle.yaml"), out.resolve("bundle.yaml"));
        Files.copy(BUNDLE.resolve("compose.yaml"), out.resolve("compose.yaml"));
        Path cfg = BUNDLE.resolve("config");
        try (java.util.stream.Stream<Path> s = Files.walk(cfg)) {
            for (Path p : s.sorted().toList()) {
                Path to = out.resolve("config").resolve(cfg.relativize(p).toString());
                if (Files.isDirectory(p)) Files.createDirectories(to);
                else if (!p.getFileName().toString().equals("README.md")) Files.copy(p, to);
            }
        }
        return out;
    }

    @Test
    void assembledBundleHasNoLocalBusCredentials(@TempDir Path tmp) throws Exception {
        Path out = assemble(tmp.resolve("bundle"));
        assertEquals(List.of(), PolicyCheck.checkBundleDir(out), "조립한 번들에 credentials가 없다 (S3-41)");
        try (java.util.stream.Stream<Path> s = Files.walk(out)) {
            List<String> names = s.map(p -> out.relativize(p).toString()).toList();
            assertTrue(names.stream().noneMatch(n -> n.contains("credentials") || n.contains("localbus")), names.toString());
            assertTrue(names.contains("config/driver-service.tmpl.yaml") && names.contains("config/cmd-links.tmpl.yaml"));
        }
        // 번들 파일 어디에도 예전 고정 비밀번호가 없다
        try (java.util.stream.Stream<Path> s = Files.walk(out)) {
            for (Path p : s.filter(Files::isRegularFile).toList()) assertFalse(Files.readString(p).contains("iiot-local-c0"), p.toString());
        }
        // 계정 파일이 다시 들어오면 잡는다 (config/localbus/credentials, 다른 곳의 credentials 디렉터리)
        Files.createDirectories(out.resolve("config/localbus/credentials"));
        Files.writeString(out.resolve("config/localbus/credentials/c03"), "fixed\n");
        List<String> v = PolicyCheck.checkBundleDir(out);
        assertTrue(v.stream().anyMatch(x -> x.startsWith("D1 config/localbus/credentials/c03")), v.toString());
        Files.createDirectories(out.resolve("config/credentials"));
        assertTrue(PolicyCheck.checkBundleDir(out).stream().anyMatch(x -> x.startsWith("D1 config/credentials")));
        Files.writeString(out.resolve("compose.dev.yaml"), "services: {}\n");
        assertTrue(PolicyCheck.checkBundleDir(out).stream().anyMatch(x -> x.startsWith("D2")));
    }

    @Test
    void servicesMountOnlyTheirRenderedLocalBusAccount() throws Exception {
        String compose = Files.readString(BUNDLE.resolve("compose.yaml"));
        String body = String.join("\n", compose.lines().filter(l -> !l.trim().startsWith("#")).toList());
        assertFalse(body.contains("config/localbus") || body.contains("/etc/iiot-localbus:ro"), "번들 안의 계정 파일을 붙이지 않는다");
        for (Map.Entry<String, String> e : PolicyCheck.LOCALBUS_ACCOUNT.entrySet()) {
            String mount = "      - /opt/iiot/current/render/localbus/credentials/" + e.getValue() + ":/etc/iiot-localbus/" + e.getValue() + ":ro\n";
            assertTrue(compose.contains(mount), e.getKey() + " mounts " + e.getValue());
            // 빼면 잡는다
            assertTrue(PolicyCheck.checkCompose(compose.replace(mount, ""), false).stream().anyMatch(x -> x.startsWith("S4 " + e.getKey())));
        }
        // 예전처럼 번들 안의 고정 파일을 붙이면 잡는다
        String fixed = compose.replace("      - /opt/iiot/current/render/localbus/credentials/c03:/etc/iiot-localbus/c03:ro\n",
                "      - ./config/localbus/credentials/c03:/etc/iiot-localbus/c03:ro\n");
        assertNotEquals(compose, fixed);
        assertTrue(PolicyCheck.checkCompose(fixed, false).stream().anyMatch(x -> x.startsWith("S4 uplink")));
        String dirMount = compose.replace("      - /opt/iiot/current/render/localbus:/etc/iiot-localbus-render:ro\n",
                "      - /opt/iiot/current/render/localbus:/etc/iiot-localbus-render:ro\n      - ./config/localbus/credentials:/etc/iiot-localbus:ro\n");
        assertNotEquals(compose, dirMount);
        assertTrue(PolicyCheck.checkCompose(dirMount, false).stream().anyMatch(x -> x.startsWith("S4 localbus")));
        // 남의 계정(또는 계정 디렉터리 전체)을 붙이면 잡는다
        String other = compose.replace("      - /opt/iiot/current/render/localbus/credentials/c05:/etc/iiot-localbus/c05:ro\n",
                "      - /opt/iiot/current/render/localbus/credentials/c05:/etc/iiot-localbus/c05:ro\n"
                        + "      - /opt/iiot/current/render/localbus/credentials:/etc/iiot-localbus/all:ro\n");
        assertNotEquals(compose, other);
        assertTrue(PolicyCheck.checkCompose(other, false).stream().anyMatch(x -> x.startsWith("S4 health: may mount only its own account")));
        // 계정을 렌더링하지 않는 에이전트(2.0.x)에서 돌면 계정이 하나도 없다: minAgentVer 2.1.0 이상
        String bundle = Files.readString(BUNDLE.resolve("bundle.yaml"));
        assertTrue(PolicyCheck.checkBundleYaml(bundle.replace("minAgentVer: 2.1.0", "minAgentVer: 2.0.0")).stream().anyMatch(x -> x.startsWith("B4")));
        // 업링크는 저널 커밋 간격을 .env에서 받는다 (점검 B-05)
        assertTrue(compose.contains("      IIOT_JOURNAL_COMMIT_MS: ${IIOT_JOURNAL_COMMIT_MS:-1000}\n"));
    }

    // ---------------------------------------------------------------- 번들 3.0.0 (B16-4, INTERFACES-v2.3 §2, R13)

    @Test
    void bundle3HasCmdLinkTemplateAndNoWritePath() throws Exception {
        String bundle = Files.readString(BUNDLE.resolve("bundle.yaml"));
        assertTrue(bundle.contains("version: 3.1.0") && bundle.contains("contractVer: \"2.0\"") && bundle.contains("minAgentVer: 2.1.0"));
        assertTrue(PolicyCheck.checkBundleYaml(bundle.replace("apiVersion: iiot/v2", "apiVersion: iiot/v1")).stream().anyMatch(x -> x.startsWith("B1")));
        assertTrue(PolicyCheck.checkBundleYaml(bundle.replace("cmdLinkTemplate: config/cmd-links.tmpl.yaml", "")).stream().anyMatch(x -> x.startsWith("B9")));
        String tmpl = Files.readString(BUNDLE.resolve(PolicyCheck.CMDLINK_TEMPLATE));
        assertEquals(List.of(), PolicyCheck.checkCmdLinkTemplate(tmpl));
        Map<String, String> breaks = Map.of(
                "L6", tmpl.replace(":/opt/iiot/cmdlinks/{{ .Name }}:ro", ":/opt/iiot/cmdlinks/{{ .Name }}"),
                "L5", tmpl.replace("    volumes:\n", "    privileged: true\n    volumes:\n"),
                "L1", tmpl.replace("services: {}\n{{- end }}", "services:\n  cmd: {}\n{{- end }}"),
                "L0", tmpl.replace("{{ $l.Name }}", "{{ env \"X\" }}"));
        breaks.forEach((rule, t) -> {
            assertNotEquals(tmpl, t, rule + ": 변조가 적용되지 않았다");
            List<String> v = PolicyCheck.checkCmdLinkTemplate(t);
            assertTrue(v.stream().anyMatch(x -> x.startsWith(rule)), rule + " not reported: " + v);
        });
        // R13: compose.yaml에 링크 마운트를 직접 넣으면 (cmd 아닌 서비스든 형식 위반이든) 잡힌다
        String compose = Files.readString(BUNDLE.resolve("compose.yaml"));
        assertFalse(compose.lines().filter(l -> !l.trim().startsWith("#")).anyMatch(l -> l.contains("/opt/iiot/cmdlinks")), "명령 링크는 덧씌움으로만 붙인다");
        String toHealth = compose.replace("      - /opt/iiot/current/render/localbus/credentials/c05:/etc/iiot-localbus/c05:ro\n",
                "      - /opt/iiot/current/render/localbus/credentials/c05:/etc/iiot-localbus/c05:ro\n      - /opt/iiot/cmdlinks/opcua/" + "ab".repeat(32) + ":/opt/iiot/cmdlinks/opcua:ro\n");
        assertNotEquals(compose, toHealth);
        assertTrue(PolicyCheck.checkCompose(toHealth, false).stream().anyMatch(x -> x.startsWith("R13 health")));
        // 수집 드라이버 템플릿에 쓰기 허용 흔적이 없다
        String drv = Files.readString(BUNDLE.resolve(PolicyCheck.DRIVER_TEMPLATE));
        assertFalse(drv.contains("AllowWrite") || drv.contains("COLLECTOR_ALLOW_WRITE"));
        String withWrite = drv.replace("      LOCAL_BUS_USER: \"c01-{{.Name}}\"\n", "      LOCAL_BUS_USER: \"c01-{{.Name}}\"\n      COLLECTOR_ALLOW_WRITE: \"true\"\n");
        assertNotEquals(drv, withWrite);
        assertTrue(PolicyCheck.checkDriverTemplate(withWrite).stream().anyMatch(x -> x.startsWith("T3 environment COLLECTOR_ALLOW_WRITE")));
    }

    @Test
    void miniTemplateMatchesGoSemanticsForCmdLinks() throws Exception {
        String tmpl = Files.readString(BUNDLE.resolve(PolicyCheck.CMDLINK_TEMPLATE));
        String one = MiniTemplate.render(tmpl, Map.of("Links", List.of(Map.of("Name", "modbus", "Version", "2.0.0", "Digest", "ef".repeat(32)))));
        assertTrue(one.contains("services:\n  cmd:\n    environment:\n      CMD_LINKS: \"modbus\"\n    volumes:\n      - /opt/iiot/cmdlinks/modbus/"), one);
        assertEquals("services: {}", MiniTemplate.render(tmpl, Map.of("Links", List.of())).lines()
                .filter(l -> !l.startsWith("#") && !l.isBlank()).reduce("", (x, y) -> x + y));
    }

    @Test
    void devOverrideIsNotPartOfTheBundle() {
        assertFalse(Files.exists(BUNDLE.resolve("compose.dev.yaml")), "compose.dev.yaml은 번들에 넣지 않는다");
        assertTrue(Files.exists(Path.of("../dev/compose.dev.yaml")));
    }

    @Test
    void policyCatchesEachRule() throws Exception {
        String ok = Files.readString(BUNDLE.resolve("compose.yaml"));
        Map<String, String> breaks = Map.of(
                "R1", ok.replaceFirst("\\$\\{IIOT_REGISTRY}/iiot/mosquitto@sha256:0+", "iiot/mosquitto:dev"),
                "R2", ok.replaceFirst("(?m)^  localbus:\n", "  localbus:\n    ports: [\"1883:1883\"]\n"),
                "R3", ok.replaceFirst("(?m)^  health:\n", "  health:\n    privileged: true\n"),
                "R6", ok.replaceFirst("restart: unless-stopped", "restart: always"),
                "R7", ok.replaceFirst("(?m)^    mem_limit: 256m\n", ""),
                "R10", ok.replaceFirst("(?m)^  cmd:\n", "  cmd:\n    devices: [\"/dev/tpmrm0\"]\n"),
                "S3 network", ok.replaceFirst("internal: true", "internal: false"),
                "S3 variable", ok.replaceFirst("IIOT_CONTRACT_VER: \\$\\{IIOT_CONTRACT_VER", "IIOT_CONTRACT_VER: \\${EDGE_NODE_ID"));
        breaks.forEach((rule, yaml) -> {
            assertNotEquals(ok, yaml, rule + ": 변조가 적용되지 않았다");
            List<String> v = PolicyCheck.checkCompose(yaml, false);
            assertTrue(v.stream().anyMatch(x -> x.startsWith(rule)), rule + " not reported: " + v);
        });
    }

    // ---------------------------------------------------------------- 명령 시험 서명기

    @Test
    void signerProducesV1EnvelopeVerifiableWithTheKid(@TempDir Path dir) throws Exception {
        KeyPair kp = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        Path key = dir.resolve("cmd-sign-2026q4.key");
        Files.writeString(key, "-----BEGIN PRIVATE KEY-----\n" + Base64.getMimeEncoder().encodeToString(kp.getPrivate().getEncoded())
                + "\n-----END PRIVATE KEY-----\n");
        CommandSigner.Request r = new CommandSigner.Request(null, "HHI-D01-P03", "WELD-EDGE-012", "PLC-03", 1201, "weld/current_sp",
                245.0, 10_000L, new CommandClaims.Precondition("weld/current_sp", 240.0, 0.5), null);
        long now = 1_795_400_005_000L;
        CommandSigner.Signed s = CommandSigner.sign(r, key, now);
        assertEquals("cmd-sign-2026q4", s.kid());
        CommandClaims c = CommandJws.verify(s.jws(), Map.of("cmd-sign-2026q4", kp.getPublic()), "HHI-D01-P03", "WELD-EDGE-012", now);
        assertEquals("1.0", c.schemaVersion());
        assertEquals(s.commandId(), c.commandId());
        assertEquals(1201, c.target().commandCode());
        assertEquals(now + 10_000, c.expiresAt());
        assertEquals(240.0, c.precondition().equals());
        // 거부 시험용 변조
        assertThrows(Exception.class, () -> CommandJws.verifySignature(CommandSigner.sign(
                new CommandSigner.Request(null, "HHI-D01-P03", "WELD-EDGE-012", "PLC-03", 1201, "weld/current_sp", 245.0, 10_000L, null, "badSig"),
                key, now).jws(), Map.of("cmd-sign-2026q4", kp.getPublic())));
        CommandSigner.Signed expired = CommandSigner.sign(
                new CommandSigner.Request("fixed-id", "HHI-D01-P03", "WELD-EDGE-012", "PLC-03", 1201, "weld/current_sp", 245.0, 10_000L, null, "expired"), key, now);
        assertTrue(expired.expiresAt() < now);
        assertEquals("fixed-id", expired.commandId());
    }

    // ---------------------------------------------------------------- 저널 검사기

    static byte[] data(String metric, long ts, float v) {
        Payload.Metric.Builder m = Payload.Metric.newBuilder().setName(metric).setTimestamp(ts);
        SparkplugCodec.setValue(m, DataType.Float, v);
        m.setProperties(SparkplugCodec.properties(Quality.GOOD, null));
        return Payload.newBuilder().setTimestamp(ts).addMetrics(m).build().toByteArray();
    }

    static void writeJournal(Path dir, long[] ids, long[] ts, String cursorSeg, long cursorId) throws Exception {
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + dir.resolve("seg-2026112310.db")); Statement st = c.createStatement()) {
            st.execute("CREATE TABLE msg (id INTEGER PRIMARY KEY AUTOINCREMENT, ts_ms INTEGER NOT NULL, device_id TEXT NOT NULL, kind INTEGER NOT NULL, payload BLOB NOT NULL)");
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO msg(id, ts_ms, device_id, kind, payload) VALUES (?,?,?,1,?)")) {
                for (int i = 0; i < ids.length; i++) {
                    ps.setLong(1, ids[i]);
                    ps.setLong(2, ts[i]);
                    ps.setString(3, "PLC-03");
                    ps.setBytes(4, data("weld/current", ts[i], 200f + i));
                    ps.executeUpdate();
                }
            }
        }
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + dir.resolve("cursor.db")); Statement st = c.createStatement()) {
            st.execute("CREATE TABLE cursor (name TEXT PRIMARY KEY, segment TEXT NOT NULL, last_id INTEGER NOT NULL, updated_ms INTEGER NOT NULL)");
            st.execute("INSERT INTO cursor VALUES ('sent', '" + cursorSeg + "', " + cursorId + ", 0)");
        }
    }

    @Test
    void inspectorJudgesLossDuplicatesAndOrder(@TempDir Path dir) throws Exception {
        writeJournal(dir, new long[] {1, 2, 3, 4, 5}, new long[] {1000, 2000, 3000, 4000, 5000}, "seg-2026112310", 4);
        JournalInspector.Report clean = JournalInspector.inspect(dir, List.of(
                "PLC-03|weld/current|1000|1|0", "PLC-03|weld/current|2000|2|1", "PLC-03|weld/current|3000|1|1", "PLC-03|weld/current|4000|1|0"));
        assertTrue(clean.ok());
        assertEquals(5, clean.rows());
        assertEquals("seg-2026112310#4", clean.cursor());
        assertEquals(1, clean.pending());
        assertEquals(4, clean.expectedPoints());
        assertEquals(0, clean.lostPoints());
        assertEquals(1, clean.duplicatePoints(), "재전송 중복은 세기만 하고 실패로 보지 않는다");

        JournalInspector.Report lost = JournalInspector.inspect(dir, List.of("PLC-03|weld/current|1000|1|0", "PLC-03|weld/current|2000|1|0"));
        assertFalse(lost.ok());
        assertEquals(2, lost.lostPoints());
    }

    @Test
    void dumpShowsDecodedMetricsAndFilters(@TempDir Path dir) throws Exception {
        writeJournal(dir, new long[] {1, 2, 3, 4, 5}, new long[] {1000, 2000, 3000, 4000, 5000}, "seg-2026112310", 5);
        List<String> last2 = JournalInspector.dump(dir, null, 0, 2, null, null);
        assertEquals(4, last2.size(), "기록 2건 × (머리 1줄 + 메트릭 1줄)");
        assertTrue(last2.get(0).startsWith("seg-2026112310#4  1970-01-01T00:00:04Z  kind=1(data)  device=PLC-03"), last2.get(0));
        assertTrue(last2.get(1).contains("weld/current") && last2.get(1).contains("Float") && last2.get(1).contains("203.0")
                && last2.get(1).contains("quality=GOOD"), last2.get(1));
        assertTrue(last2.get(2).startsWith("seg-2026112310#5"));

        List<String> from2 = JournalInspector.dump(dir, "seg-2026112310.db", 2, 1, "PLC-03", 1);
        assertTrue(from2.get(0).startsWith("seg-2026112310#2"), from2.get(0));
        assertTrue(JournalInspector.dump(dir, null, 0, 5, "PLC-99", null).get(0).contains("조건에 맞는 기록이 없다"));
        assertTrue(JournalInspector.dump(dir, "seg-1999010100", 0, 5, null, null).get(0).startsWith("no such segment"));
    }

    @Test
    void inspectorDetectsIdGapAndTimeReversal(@TempDir Path dir) throws Exception {
        writeJournal(dir, new long[] {1, 2, 4, 5}, new long[] {1000, 3000, 2000, 4000}, "seg-2026112310", 5);
        JournalInspector.Report r = JournalInspector.inspect(dir, null);
        assertFalse(r.ok());
        assertEquals(1, r.idGaps());
        assertEquals(1, r.orderViolations());
        assertEquals(0, r.pending());
    }

    /** B02 형식: state 열, jid가 세그먼트를 넘어 이어지고 재기동 때 블록을 건너뛴다. */
    static void writeB02(Path dir, String seg, long[] ids, int[] states) throws Exception {
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + dir.resolve(seg + ".db")); Statement st = c.createStatement()) {
            st.execute("CREATE TABLE msg (id INTEGER PRIMARY KEY, ts_ms INTEGER NOT NULL, device_id TEXT NOT NULL, kind INTEGER NOT NULL, "
                    + "payload BLOB NOT NULL, state INTEGER NOT NULL DEFAULT 0)");
            try (PreparedStatement ps = c.prepareStatement("INSERT INTO msg(id, ts_ms, device_id, kind, payload, state) VALUES (?,?,?,1,?,?)")) {
                for (int i = 0; i < ids.length; i++) {
                    ps.setLong(1, ids[i]);
                    ps.setLong(2, ids[i] * 10);
                    ps.setString(3, "PLC-03");
                    ps.setBytes(4, data("weld/current", ids[i] * 10, 1f));
                    ps.setInt(5, states[i]);
                    ps.executeUpdate();
                }
            }
        }
    }

    @Test
    void inspectorUnderstandsRowStatesAndJidBlocks(@TempDir Path dir) throws Exception {
        writeB02(dir, "seg-2026112310", new long[] {1, 2, 3}, new int[] {2, 2, 3});
        // 재기동: 10001부터 (블록 건너뜀은 유실이 아니다)
        writeB02(dir, "seg-2026112311", new long[] {4, 10001, 10002, 10004}, new int[] {1, 1, 0, 0});
        JournalInspector.Report r = JournalInspector.inspect(dir, null);
        assertEquals(1, r.idGaps(), "10002 → 10004만 빈틈");
        assertEquals(2, r.pending());
        assertEquals(2, r.unacked());
        assertEquals(2, r.acked());
        List<String> jids = JournalInspector.jidList(dir);
        assertEquals(7, jids.size());
        assertEquals("10001,seg-2026112311,100010,PLC-03,1", jids.get(4));
    }
}
