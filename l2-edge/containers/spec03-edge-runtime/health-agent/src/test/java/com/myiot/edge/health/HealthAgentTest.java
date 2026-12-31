package com.myiot.edge.health;

import static org.junit.jupiter.api.Assertions.*;

import com.myiot.contracts.Json;
import com.myiot.contracts.SysMetrics;
import com.myiot.contracts.payload.HostMetrics;
import com.myiot.edge.common.CollectorApi;
import com.myiot.edge.common.InternalApi;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** 헬스 지표 조립과 섀도 허용 항목 (스펙 03 §9, S3-17). */
class HealthAgentTest {
    static final String HOST = """
            { "ts": 1795400060000, "cpuPct": 12.5, "memPct": 41.0,
              "disk": { "rootPct": 22.0, "bufferPct": 3.1 },
              "clockOffsetMs": 500, "dockerVer": "27.3.1",
              "deployRev": "sha256:9f2c", "configRev": "sha256:41ab",
              "certDaysLeft": 334, "unhealthy": 0, "restarts": 2,
              "lastLocalOp": "2026-12-31T10:00:00Z root sync OK", "deployerVer": "1.1.0", "imageVer": "golden-2026.12",
              "containers": [ { "name": "uplink", "state": "running", "health": "healthy", "restarts": 0 } ] }""";

    @Test
    void sysCombinesAllSources() {
        HostMetrics host = Json.read(HOST.getBytes(), HostMetrics.class);
        InternalApi.JournalStats journal = new InternalApi.JournalStats("1.0.0", "REPLAY", 4096, 71.5, 120, 3, 25.0, 2);
        CollectorApi.Stats col = new CollectorApi.Stats("collector-opcua", "opcua", "1.0.0", "2.0.0", false, 5,
                List.of(new CollectorApi.Device("PLC-03", true, null, 1795400059000L, 4, 4, 4.0, 0, 1000, false)));
        CollectorApi.Stats xgt = new CollectorApi.Stats("collector-xgt", "xgt", "1.2.0", "2.0.0", true, 0, List.of());
        Map<String, Object> m = SysBuilder.build(host, journal, Map.of("PLC-03", true, "PLC-04", false), List.of(xgt, col),
                new InternalApi.CmdStats("1.0.0", true, 1, 0, 1), "1.0", "{\"op\":\"sync\",\"user\":\"root\"}");
        assertEquals(12.5, m.get(SysMetrics.CPU_PCT));
        assertEquals(22.0, m.get(SysMetrics.DISK_PCT));
        assertEquals(500L, m.get(SysMetrics.CLOCK_OFFSET_MS), "시각 오차 500ms가 헬스 지표에 반영된다 (S3-17)");
        assertEquals(334, m.get(SysMetrics.CERT_DAYS_LEFT));
        assertEquals(2, m.get(SysMetrics.CONTAINER_RESTARTS));
        assertEquals("REPLAY", m.get(SysMetrics.JOURNAL_STATE));
        assertEquals(4096L, m.get(SysMetrics.BUFFER_BYTES));
        assertEquals(120L, m.get(SysMetrics.BUFFER_OLDEST_AGE_S));
        assertEquals(3L, m.get(SysMetrics.BUFFER_DROPPED_TOTAL));
        assertEquals(25.0, m.get(SysMetrics.REPLAY_RATE));
        assertEquals(7L, m.get(SysMetrics.COLLECT_ERR_CNT));
        assertEquals(true, m.get("plc_conn/PLC-03"));
        assertEquals(false, m.get("plc_conn/PLC-04"));
        assertEquals(1795400059000L, m.get("last_collect_ts/PLC-03"));
        assertEquals(true, m.get(SysMetrics.CMD_LOCAL_ENABLED));
        assertEquals("1.0", m.get(SysMetrics.CONTRACT_VER));
        assertEquals("1.0.0", m.get(SysMetrics.AGENT_VER));
        assertEquals("opcua@1.0.0,xgt@1.2.0", m.get(SysMetrics.CONNECTOR_VER), "드라이버별 {name}@{version} 목록 (B05)");
        assertEquals("{\"op\":\"sync\",\"user\":\"root\"}", m.get(SysMetrics.LAST_LOCAL_OP));
        assertEquals("1.1.0", m.get(SysMetrics.DEPLOYER_VER));
        assertEquals("golden-2026.12", m.get(SysMetrics.IMAGE_VER));
        // 인자로 주지 않으면 host-metrics.json의 lastLocalOp
        assertEquals("2026-12-31T10:00:00Z root sync OK",
                SysBuilder.build(host, null, Map.of(), List.of(), null, "1.1").get(SysMetrics.LAST_LOCAL_OP));
    }

    @Test
    void missingSourcesAreOmittedNotZeroed() {
        Map<String, Object> m = SysBuilder.build(null, null, Map.of(), List.of(), null, "1.0");
        assertFalse(m.containsKey(SysMetrics.CPU_PCT));
        assertFalse(m.containsKey(SysMetrics.JOURNAL_STATE));
        assertFalse(m.containsKey(SysMetrics.CMD_LOCAL_ENABLED));
        assertFalse(m.containsKey(SysMetrics.COLLECT_ERR_CNT));
        assertFalse(m.containsKey(SysMetrics.CONNECTOR_VER));
        assertFalse(m.containsKey(SysMetrics.LAST_LOCAL_OP));
        assertTrue(m.containsKey(SysMetrics.AGENT_VER));
    }

    @Test
    void shadowAppliesOnlyScanIntervalAndLogLevel() {
        ShadowPolicy.Decision d = ShadowPolicy.evaluate("""
                { "version": 3, "scanIntervalMs": { "PLC-03": 500, "PLC-04": 10, "bad id": 1000 }, "logLevel": "debug",
                  "agentVersion": "9.9.9", "trustKeys": ["x"], "whitelist": [], "cmdSwitch": "enabled", "brokerUrl": "mqtts://evil" }""".getBytes());
        assertEquals(3L, d.version());
        assertEquals(Map.of("PLC-03", 500), d.settings().scanIntervalMs());
        assertEquals("DEBUG", d.settings().logLevel());
        Map<String, String> rej = new java.util.HashMap<>();
        d.rejected().forEach(r -> rej.put(r.key(), r.reason()));
        // 소프트웨어 버전, 신뢰 키, 화이트리스트, 로컬 스위치는 섀도로 바꾸지 않는다 (MUST)
        for (String k : List.of("agentVersion", "trustKeys", "whitelist", "cmdSwitch", "brokerUrl")) assertEquals(ShadowPolicy.NOT_ALLOWED, rej.get(k), k);
        assertEquals(ShadowPolicy.INVALID, rej.get("scanIntervalMs.PLC-04"));
        assertEquals(ShadowPolicy.INVALID, rej.get("scanIntervalMs.bad id"));

        Map<String, Object> rep = d.reported(1795400060000L, "1.0.0");
        assertEquals(3L, rep.get("version"));
        assertEquals(Map.of("scanIntervalMs", Map.of("PLC-03", 500), "logLevel", "DEBUG"), rep.get("applied"));
        assertEquals(7, ((List<?>) rep.get("rejected")).size());
    }

    @Test
    void malformedDesiredIsRejectedWhole() {
        ShadowPolicy.Decision d = ShadowPolicy.evaluate("[1,2]".getBytes());
        assertNull(d.settings().logLevel());
        assertEquals(ShadowPolicy.INVALID, d.rejected().get(0).reason());
        assertEquals(ShadowPolicy.INVALID, ShadowPolicy.evaluate("{\"logLevel\":\"LOUD\"}".getBytes()).rejected().get(0).reason());
    }
}
