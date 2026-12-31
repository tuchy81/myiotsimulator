package com.myiot.hub.c11;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.myiot.contracts.Json;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.junit.jupiter.api.Test;

/** C11 섀도 규칙 (B09): desired 검사·버전·아웃박스 발행, reported 반영 판정, 엣지 등록 규칙. */
class ShadowServiceTest {
    static final String S = "HHI-D01-P03", E = "WELD-EDGE-012";

    static JsonNode j(String s) {
        return Json.read(s.getBytes(StandardCharsets.UTF_8), JsonNode.class);
    }

    @Test
    void desiredVersionsAndPublishing() {
        long[] now = {1000};
        ShadowService svc = new ShadowService(new InMemoryShadowStore(), ShadowService.DEFAULT_ALLOWED, () -> now[0]);
        Map<String, Object> v = svc.putDesired(S, E, j("{\"scanIntervalMs\":{\"PLC-03\":500},\"logLevel\":\"DEBUG\",\"version\":99}"), "operator");
        assertEquals(1L, v.get("desiredVersion"), "version 은 C11 이 매긴다 (요청의 version 무시)");
        assertEquals(false, v.get("desiredPublished"));
        List<ProducerRecord<String, byte[]>> p = svc.pending();
        assertEquals(1, p.size());
        assertEquals("iiot.device.shadow.desired." + S, p.get(0).topic());
        assertEquals(E, p.get(0).key());
        JsonNode doc = Json.read(p.get(0).value(), JsonNode.class);
        assertEquals(1, doc.get("version").asInt());
        assertEquals(500, doc.at("/scanIntervalMs/PLC-03").asInt());
        assertEquals(1000, doc.get("ts").asLong());
        svc.published(E, 1);
        assertTrue(svc.pending().isEmpty());
        // 다시 바꾸면 version 2, 다시 미발행
        now[0] = 2000;
        assertEquals(2L, svc.putDesired(S, E, j("{\"logLevel\":\"INFO\"}"), "operator").get("desiredVersion"));
        assertEquals(1, svc.pending().size());
        // 오래된 version 의 발행 확인은 무시 (그 사이 바뀐 desired 를 놓치지 않게)
        svc.published(E, 1);
        assertEquals(1, svc.pending().size());
        // 사이트가 다르면 거부
        assertThrows(IllegalArgumentException.class, () -> svc.putDesired("HHI-D01-P04", E, j("{\"logLevel\":\"INFO\"}"), "op"));
    }

    @Test
    void desiredValidation() {
        ShadowService svc = new ShadowService(new InMemoryShadowStore(), ShadowService.DEFAULT_ALLOWED, () -> 1);
        assertTrue(svc.validate(j("{\"scanIntervalMs\":{\"PLC-03\":100},\"logLevel\":\"warn\"}")).isEmpty());
        assertFalse(svc.validate(j("{\"trustKeys\":[\"x\"]}")).isEmpty(), "허용 키 밖 (스펙 03 §9: 신뢰 키·버전 등은 거부)");
        assertFalse(svc.validate(j("{\"scanIntervalMs\":{\"PLC-03\":50}}")).isEmpty(), "100ms 미만");
        assertFalse(svc.validate(j("{\"scanIntervalMs\":{\"plc/03\":500}}")).isEmpty(), "장치 ID 형식");
        assertFalse(svc.validate(j("{\"logLevel\":\"LOUD\"}")).isEmpty());
        assertFalse(svc.validate(j("[1,2]")).isEmpty());
        assertThrows(IllegalArgumentException.class, () -> svc.putDesired(S, E, j("{\"agentVersion\":\"9\"}"), "op"));
    }

    @Test
    void reportedSetsInSync() {
        ShadowService svc = new ShadowService(new InMemoryShadowStore(), ShadowService.DEFAULT_ALLOWED, () -> 5);
        svc.putDesired(S, E, j("{\"logLevel\":\"DEBUG\"}"), "op");
        assertEquals(false, svc.view(svc.store().get(E)).get("inSync"));
        svc.onReported(S, E, "{\"version\":1,\"ts\":6,\"applied\":{\"logLevel\":\"DEBUG\"},\"rejected\":[]}".getBytes(StandardCharsets.UTF_8));
        Map<String, Object> v = svc.view(svc.store().get(E));
        assertEquals(true, v.get("inSync"));
        assertEquals(1L, v.get("reportedVersion"));
        // 모르는 엣지의 reported 도 받아 둔다 (사이트는 헤더)
        svc.onReported(S, "OTHER-EDGE-001", "{\"version\":3,\"rejected\":[{\"key\":\"trustKeys\",\"reason\":\"NOT_ALLOWED\"}]}".getBytes());
        Map<String, Object> o = svc.view(svc.store().get("OTHER-EDGE-001"));
        assertEquals(S, o.get("site"));
        assertEquals(true, o.get("inSync"), "desired 가 없으면 맞춘 것으로 본다");
        assertEquals("trustKeys", ((JsonNode) o.get("rejected")).get(0).get("key").asText());
    }

    @Test
    void edgeRulesAndTokens() {
        assertTrue(EdgeRules.edge(E, S, "ring-5").isEmpty());
        assertFalse(EdgeRules.edge("weld/edge", S, "ring-5").isEmpty());
        assertFalse(EdgeRules.edge(E, "hhi-d01", "ring-5").isEmpty());
        assertFalse(EdgeRules.edge(E, S, "ring-7").isEmpty());
        String t = EdgeRules.newToken();
        assertNotEquals(t, EdgeRules.newToken());
        assertEquals(64, EdgeRules.hash(t).length());
        assertEquals(EdgeRules.hash(t), EdgeRules.hash(t));
    }
}
