package com.myiot.hub.c13;

import static org.junit.jupiter.api.Assertions.*;

import com.myiot.contracts.Json;
import com.myiot.hub.common.RegistryChange;
import com.myiot.hub.c13.Model.AssetNode;
import com.myiot.hub.c13.Model.ExportedBinding;
import com.myiot.hub.c13.Model.MetricBinding;
import com.myiot.hub.c13.Model.StdMetric;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.apache.kafka.clients.producer.MockProducer;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** C13 규칙 (B09): 5단 자산, 바인딩 유효기간 겹침 금지, bindings.yaml 초기 데이터, 변경 이벤트(아웃박스) 발행. */
class RegistryTest {
    static final String S = "HHI-D01-P03", E = "WELD-EDGE-012", D = "PLC-03";
    InMemoryRegistryStore store;
    RegistryService svc;

    @BeforeEach
    void setUp() throws Exception {
        store = new InMemoryRegistryStore();
        svc = new RegistryService(store, () -> 1000L, false);
        String yaml = new String(RegistryTest.class.getResourceAsStream("/seed-bindings.yaml").readAllBytes(), StandardCharsets.UTF_8);
        SeedImporter.Result r = SeedImporter.importYaml(yaml, svc, "seed");
        assertEquals(3, r.imported(), r.skipped().toString());
    }

    @Test
    void seedFromHubStubBindings() {
        assertEquals(5, store.assets().size(), "기업·사이트·구역·라인 4개 + 자산 AST-000731");
        assertEquals(3, store.metrics().size());
        assertEquals(3, store.countBindings());
        assertEquals(3, store.aasBindings().size());
        List<ExportedBinding> ex = svc.export();
        ExportedBinding cur = ex.stream().filter(b -> b.sourceMetric().equals("weld/current")).findFirst().orElseThrow();
        assertEquals("AST-000731", cur.assetId());
        assertEquals("WELD_CURRENT", cur.metricId());
        assertEquals("hhi/ulsan-p03/hull-assembly/weld-line-2/robot-07/current", cur.unsPath(), "UNS 경로는 stub 파일과 같다");
        assertEquals("urn:hhi:aas:AST-000731", cur.aasShellId());
        assertEquals("WeldingCurrent", cur.aasIdShort());
        assertEquals("A", cur.unit());
        assertEquals(0, cur.validFrom());
        assertNull(cur.validTo());
        // 다시 넣어도 바인딩은 겹침 검사로 거부된다 → 기동 시에는 "바인딩 0건일 때만" 넣는다
        assertThrows(RegistryException.class, () -> svc.saveBinding(new MetricBinding(null, S, E, D, "weld/current", "AST-000731",
                "WELD_CURRENT", null, 0, null), "x"));
    }

    @Test
    void assetLevelsAreEnforced() {
        assertFalse(RegistryRules.asset(new AssetNode("AST-000001", "hhi", 2, "x", "x"), store::asset).isEmpty(), "AST- 는 5단만");
        assertFalse(RegistryRules.asset(new AssetNode("AST-000001", "hhi", 5, "x", "x"), store::asset).isEmpty(), "부모가 4단이어야");
        assertTrue(RegistryRules.asset(new AssetNode("AST-000001", "hhi/ulsan-p03/hull-assembly/weld-line-2", 5, "로봇 8", "robot-08"),
                store::asset).isEmpty());
        assertFalse(RegistryRules.asset(new AssetNode("hhi2", "hhi", 1, "x", "x"), store::asset).isEmpty(), "1단은 부모 없음");
        assertFalse(RegistryRules.asset(new AssetNode("x", null, 6, "x", "x"), store::asset).isEmpty());
        assertFalse(RegistryRules.asset(new AssetNode("z", "hhi", 2, "x", "Bad Seg"), store::asset).isEmpty());
        assertThrows(RegistryException.class, () -> svc.deleteAsset("AST-000731", "op"), "바인딩이 있으면 못 지움");
        assertThrows(RegistryException.class, () -> svc.deleteMetric("WELD_CURRENT", "op"));
        assertFalse(RegistryRules.metric(new StdMetric("weld_current", "x", "A", "Double", "c", null)).isEmpty());
        assertFalse(RegistryRules.metric(new StdMetric("WELD_X", "x", "A", "Float", "c", null)).isEmpty());
    }

    @Test
    void bindingValidityMustNotOverlap() {
        // 태그 교체: 기존 바인딩을 5000 에 닫고 새 자산으로 5000 부터
        MetricBinding cur = store.bindings().stream().filter(b -> b.sourceMetric().equals("weld/current")).findFirst().orElseThrow();
        svc.saveAsset(new AssetNode("AST-000999", "hhi/ulsan-p03/hull-assembly/weld-line-2", 5, "로봇 9", "robot-09"), "op");
        MetricBinding next = new MetricBinding(null, S, E, D, "weld/current", "AST-000999", "WELD_CURRENT", null, 5000, null);
        assertThrows(RegistryException.class, () -> svc.saveBinding(next, "op"), "닫기 전에는 겹친다");
        svc.closeBinding(cur.id(), 5000, "op");
        MetricBinding saved = svc.saveBinding(next, "op");
        assertNotNull(saved.id());
        assertTrue(store.binding(cur.id()).validAt(4999));
        assertFalse(store.binding(cur.id()).validAt(5000), "valid_to 는 제외");
        assertTrue(saved.validAt(5000));
        // 같은 자산 키를 다른 원천이 같은 기간에 쓰면 안 된다
        assertThrows(RegistryException.class, () -> svc.saveBinding(new MetricBinding(null, S, E, "PLC-04", "weld/current", "AST-000999",
                "WELD_CURRENT", null, 6000, null), "op"));
        // validTo ≤ validFrom, 모르는 자산·메트릭, 5단이 아닌 노드
        assertThrows(RegistryException.class, () -> svc.saveBinding(new MetricBinding(null, S, E, D, "weld/x", "AST-000731", "WELD_CURRENT",
                null, 10, 10L), "op"));
        assertThrows(RegistryException.class, () -> svc.saveBinding(new MetricBinding(null, S, E, D, "weld/x", "AST-123456", "WELD_CURRENT",
                null, 0, null), "op"));
        assertThrows(RegistryException.class, () -> svc.saveBinding(new MetricBinding(null, S, E, D, "weld/x", "hhi", "WELD_CURRENT",
                null, 0, null), "op"));
        assertThrows(RegistryException.class, () -> svc.saveBinding(new MetricBinding(null, "bad site", E, D, "weld/x", "AST-000731",
                "WELD_CURRENT", null, 0, null), "op"));
    }

    @Test
    void everyChangeIsPublishedToRegistryChangeTopic() throws Exception {
        MockProducer<String, byte[]> p = new MockProducer<>(true, new StringSerializer(), new ByteArraySerializer());
        ChangePublisher pub = new ChangePublisher(store, new SimpleMeterRegistry());
        int n = pub.publishOnce(p, 2000);
        assertEquals(store.changesSince(0, 1000).size(), n);
        assertTrue(n >= 3 + 5 + 3 + 3 + 3, "자산 5 + 메트릭 3 + UNS 정책 3 + 바인딩 3 + AAS 3");
        assertTrue(store.unpublishedChanges(10).isEmpty());
        assertEquals(0, pub.publishOnce(p, 2001), "한 번만 낸다");
        // 같은 자산 키(AST-000731/WELD_VOLTAGE)를 다른 태그가 같은 기간에 쓰려 하면 거부되고 이벤트도 없다
        assertThrows(RegistryException.class, () -> svc.saveBinding(new MetricBinding(null, S, E, D, "weld/wire_speed", "AST-000731",
                "WELD_VOLTAGE", "V", 0, null), "op"));
        assertEquals(0, pub.publishOnce(p, 2002));
    }

    @Test
    void bindingChangeEventCarriesSourceKey() throws Exception {
        svc.saveMetric(new StdMetric("WIRE_SPEED", "와이어 속도", "m/min", "Double", "wire-speed", null), "op");
        MockProducer<String, byte[]> p = new MockProducer<>(true, new StringSerializer(), new ByteArraySerializer());
        ChangePublisher pub = new ChangePublisher(store, new SimpleMeterRegistry());
        pub.publishOnce(p, 2000);
        p.clear();
        MetricBinding b = svc.saveBinding(new MetricBinding(null, S, E, D, "weld/wire_speed", "AST-000731", "WIRE_SPEED", null, 0, null), "operator");
        assertEquals(1, pub.publishOnce(p, 3000));
        var rec = p.history().get(0);
        assertEquals("iiot.registry.change", rec.topic());
        assertEquals("metric_binding:" + b.id(), rec.key());
        RegistryChange c = Json.read(rec.value(), RegistryChange.class);
        assertEquals(RegistryChange.METRIC_BINDING, c.table());
        assertEquals(RegistryChange.UPSERT, c.op());
        assertEquals("operator", c.actor());
        assertEquals(S, c.str("site"));
        assertEquals("weld/wire_speed", c.str("sourceMetric"));
        assertEquals(E, c.str("edgeNodeId"));
        assertEquals(D, c.str("deviceId"));
        svc.deleteBinding(b.id(), "operator");
        pub.publishOnce(p, 4000);
        assertEquals(RegistryChange.DELETE, Json.read(p.history().get(1).value(), RegistryChange.class).op());
    }

    @Test
    void readOnlyReplicaRejectsChanges() {
        RegistryService ro = new RegistryService(store, () -> 1L, true);
        RegistryException e = assertThrows(RegistryException.class,
                () -> ro.saveMetric(new StdMetric("X_Y", "x", null, "Double", "x", null), "op"));
        assertEquals(403, e.status);
        assertEquals(3, ro.export().size(), "조회는 된다");
    }
}
