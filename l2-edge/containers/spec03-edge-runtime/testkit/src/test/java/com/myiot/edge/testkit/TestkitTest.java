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
}
