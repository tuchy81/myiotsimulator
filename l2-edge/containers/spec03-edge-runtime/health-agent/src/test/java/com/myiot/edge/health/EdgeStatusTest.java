package com.myiot.edge.health;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.myiot.contracts.Json;
import com.myiot.contracts.payload.EdgeStatus;
import com.myiot.edge.common.CollectorApi;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 상태 파일 edge-status.json (B14 (8), INTERFACES §2, 계약 EdgeStatus). */
class EdgeStatusTest {
    static JsonNode json(String s) throws Exception {
        return Json.MAPPER.readTree(s);
    }

    @Test
    void buildsContractShapeFromServiceStats() throws Exception {
        JsonNode upStats = json("""
                {"version":"1.0.0","journalState":"REPLAY","bufferBytes":1234567,"bufferRemainH":71.8,"bufferOldestAgeS":12,
                 "bufferDroppedTotal":3,"replayRate":25.0,"collectErrCnt":0,"uplinkMode":"S1","journalUnacked":40,"journalUnsent":7,
                 "journalCompleteUntilTs":1798684990000,"sentPerSec":12.0,"lastSentTs":1798684999000}""");
        JsonNode upStatus = json("""
                {"state":"REPLAY","group":"HHI-D01-P03","edgeNodeId":"WELD-EDGE-012","connected":true,"hostOnline":true}""");
        JsonNode cmd = json("""
                {"version":"1.0.0","localEnabled":true,"received":3,"rejected":1,"verified":2,
                 "last":{"commandId":"6f1c2b0e","stage":"VERIFIED","reasonCode":null,"ts":1798684000000},"proxyDevices":1}""");
        CollectorApi.Stats col = new CollectorApi.Stats("collector-opcua", "opcua", "1.0.0", "2.0.0", false, 0,
                List.of(new CollectorApi.Device("PLC-03", true, null, 1798684999500L, 4, 4, 4.0, 0, 1000, false)));
        EdgeStatus s = EdgeStatusBuilder.build(1798685000000L, upStats, upStatus, List.of(col), cmd, 1798684980000L, 17L);
        assertEquals(1798685000000L, s.ts());
        assertEquals("WELD-EDGE-012", s.edgeNodeId());
        assertTrue(s.uplink().brokerConnected());
        assertTrue(s.uplink().hostStateOnline());
        assertEquals("REPLAY", s.uplink().journalState());
        assertEquals(7, s.uplink().backlogRows());
        assertEquals(12, s.uplink().oldestAgeS());
        assertEquals(3, s.uplink().droppedTotal());
        assertEquals("S1", s.uplink().uplinkMode());
        assertEquals(40L, s.uplink().journalUnacked());
        assertEquals(1798684999000L, s.uplink().lastSentTs());
        EdgeStatus.Device d = s.collectors().get(0).devices().get(0);
        assertEquals("collector-opcua", s.collectors().get(0).service());
        assertEquals(4, d.tagsGood());
        assertEquals(4.0, d.ratePerSec());
        assertEquals(2, s.cmd().verified());
        assertEquals("VERIFIED", s.cmd().last().stage());
        assertEquals(17L, s.health().shadowVersion());

        // 계약 JSON 스키마의 키 이름 그대로 직렬화된다
        JsonNode out = Json.MAPPER.readTree(Json.write(s));
        for (String k : List.of("ts", "edgeNodeId", "uplink", "collectors", "cmd", "health")) assertTrue(out.has(k), k);
        assertTrue(out.path("collectors").path(0).path("devices").path(0).has("ratePerSec"));
    }

    @Test
    void journalStatsCarriesNullableB02Fields() {
        com.myiot.edge.common.InternalApi.JournalStats j = Json.read(("""
                {"version":"1.1.0","journalState":"LIVE","bufferBytes":0,"bufferRemainH":70.0,"bufferOldestAgeS":0,"bufferDroppedTotal":0,
                 "replayRate":0.0,"collectErrCnt":0,"uplinkMode":"S0","samplingDivisor":1,"journalUnacked":5,"journalUnsent":0,
                 "journalCompleteUntilTs":1798684990000,"journalResent":2,"ackRttP95Ms":40,"localbusDropped":0,"ackMode":true}""").getBytes(),
                com.myiot.edge.common.InternalApi.JournalStats.class);
        assertEquals("S0", j.uplinkMode());
        assertEquals(5L, j.journalUnacked());
        assertEquals(40L, j.ackRttP95Ms());
        com.myiot.edge.common.InternalApi.JournalStats old = Json.read("{\"journalState\":\"LIVE\"}".getBytes(),
                com.myiot.edge.common.InternalApi.JournalStats.class);
        assertNull(old.uplinkMode(), "이전 업링크(1.0)는 B02 필드가 없다");
        assertNull(old.journalUnacked());
    }

    @Test
    void missingServicesStillProduceAFile() {
        EdgeStatus s = EdgeStatusBuilder.build(1L, null, null, List.of(), null, null, null);
        assertNull(s.uplink(), "업링크에 닿지 않으면 uplink는 null");
        assertNull(s.cmd());
        assertTrue(s.collectors().isEmpty());
        assertNull(s.edgeNodeId());
    }

    @Test
    void oldBuplinkStatsWithoutB02FieldsAreAccepted() throws Exception {
        EdgeStatus s = EdgeStatusBuilder.build(1L, json("{\"journalState\":\"LIVE\",\"bufferBytes\":0}"), null, List.of(), null, null, null);
        assertEquals("LIVE", s.uplink().journalState());
        assertFalse(s.uplink().brokerConnected());
        assertNull(s.uplink().uplinkMode());
        assertNull(s.uplink().journalUnacked());
    }

    @Test
    void writesAtomicallyWithRename(@TempDir Path dir) throws Exception {
        Path f = dir.resolve("status/edge-status.json");
        EdgeStatusBuilder.writeAtomic(f, Json.write(EdgeStatusBuilder.build(5L, null, null, List.of(), null, null, null)));
        assertEquals(5L, Json.read(Files.readAllBytes(f), EdgeStatus.class).ts());
        EdgeStatusBuilder.writeAtomic(f, Json.write(EdgeStatusBuilder.build(6L, null, null, List.of(), null, null, null)));
        assertEquals(6L, Json.read(Files.readAllBytes(f), EdgeStatus.class).ts());
        try (Stream<Path> s = Files.list(f.getParent())) {
            assertEquals(List.of("edge-status.json"), s.map(p -> p.getFileName().toString()).toList(), "임시 파일이 남지 않는다");
        }
    }
}
