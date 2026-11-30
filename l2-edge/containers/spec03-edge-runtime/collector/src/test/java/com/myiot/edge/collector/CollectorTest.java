package com.myiot.edge.collector;

import static org.junit.jupiter.api.Assertions.*;

import com.myiot.contracts.Json;
import com.myiot.contracts.Yaml;
import com.myiot.contracts.edgeconfig.EdgeConfig;
import com.myiot.contracts.payload.LocalBirth;
import com.myiot.contracts.payload.LocalConn;
import com.myiot.contracts.payload.LocalTagValue;
import com.myiot.contracts.payload.Quality;
import com.myiot.contracts.payload.TagType;
import com.myiot.edge.collector.driver.Driver;
import com.myiot.edge.common.ModbusCodec;
import com.myiot.edge.collector.driver.ModbusDriver;
import com.myiot.edge.collector.driver.OpcUaDriver;
import com.myiot.edge.common.ConnectorFiles;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 변경 감지, 품질 대응, Modbus 묶음 읽기, 커넥터 설정 읽기, LoRa 드라이버 규칙 (스펙 03 §5). */
class CollectorTest {
    record Pub(String topic, byte[] payload, boolean retain) {}

    static final String PLC = """
            deviceId: PLC-03
            connector: opcua
            endpoint: opc.tcp://plc-sim:4842
            scanIntervalMs: 1000
            tags:
              - { tag: weld/current,    nodeId: 'ns=3;s="DB10"."Weld"."Current"',   type: Float, engUnit: A }
              - { tag: weld/current_sp, nodeId: 'ns=3;s="DB10"."Weld"."CurrentSp"', type: Float, engUnit: A }
            command:
              base: 'ns=3;s="DB20"."Cmd"'
              whitelist: [ { commandCode: 1201, tag: weld/current_sp, min: 80.0, max: 320.0 } ]
            """;

    @Test
    void changeDetectionIgnoresTimestampOnlyChanges() {
        LocalTagValue a = new LocalTagValue("t", 1, 1.5f, Quality.GOOD);
        assertTrue(Values.changed(null, a));
        assertFalse(Values.changed(a, new LocalTagValue("t", 2, 1.5f, Quality.GOOD)));
        assertTrue(Values.changed(a, new LocalTagValue("t", 2, 1.6f, Quality.GOOD)));
        assertTrue(Values.changed(a, new LocalTagValue("t", 2, 1.5f, Quality.UNCERTAIN)));
        assertTrue(Values.changed(a, new LocalTagValue("t", 2, null, Quality.BAD)));
    }

    @Test
    void opcUaStatusCodeMapsToQuality() {
        long now = 1_795_400_000_000L;
        LocalTagValue good = OpcUaDriver.toValue("t", TagType.FLOAT, new DataValue(new Variant(245.0f), StatusCode.GOOD), now);
        assertEquals(Quality.GOOD, good.quality());
        assertEquals(245.0f, good.value());
        assertEquals(now, good.ts(), "ts는 엣지 수신 시각");
        LocalTagValue unc = OpcUaDriver.toValue("t", TagType.FLOAT, new DataValue(new Variant(1.0f), new StatusCode(0x40000000L)), now);
        assertEquals(Quality.UNCERTAIN, unc.quality());
        assertEquals(1.0f, unc.value());
        LocalTagValue bad = OpcUaDriver.toValue("t", TagType.FLOAT, new DataValue(new Variant(1.0f), new StatusCode(0x80000000L)), now);
        assertEquals(Quality.BAD, bad.quality());
        assertNull(bad.value());
        // 타입 대응: Int16 → Int32
        assertEquals(7, OpcUaDriver.toValue("t", TagType.INT32, new DataValue(new Variant((short) 7)), now).value());
        assertEquals(Quality.BAD, OpcUaDriver.toValue("t", TagType.INT32, new DataValue(new Variant("abc")), now).quality());
    }

    @Test
    void modbusGroupsContiguousAddressesAndDecodesBigEndian() {
        List<ModbusDriver.Item> items = List.of(
                new ModbusDriver.Item("a", TagType.FLOAT, 100, 2), new ModbusDriver.Item("b", TagType.FLOAT, 102, 2),
                new ModbusDriver.Item("c", TagType.FLOAT, 104, 2), new ModbusDriver.Item("d", TagType.INT32, 110, 1));
        List<List<ModbusDriver.Item>> g = ModbusDriver.group(items);
        assertEquals(2, g.size());
        assertEquals(3, g.get(0).size());
        assertEquals("d", g.get(1).get(0).tag());
        int[] w = ModbusCodec.encodeFloat(245.0f);
        assertEquals(245.0f, ModbusCodec.decode(TagType.FLOAT, w));
        assertEquals(0x4375, w[0]); // 상위 워드 먼저
        assertEquals(-2, ModbusCodec.decode(TagType.INT32, new int[] {0xFFFE}));
        assertEquals(65536, ModbusCodec.decode(TagType.INT32, new int[] {1, 0}));
        assertEquals(true, ModbusCodec.decode(TagType.BOOL, new int[] {1}));
    }

    @Test
    void connectorFilesAreOnePerDevice(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("PLC-03.yaml"), PLC);
        Files.writeString(dir.resolve("WRONG.yaml"), PLC); // 파일 이름과 deviceId가 다르면 건너뛴다
        Files.writeString(dir.resolve("broken.yaml"), ": : :");
        List<EdgeConfig.Device> devs = ConnectorFiles.load(dir);
        assertEquals(1, devs.size());
        assertEquals("opcua", devs.get(0).connector());
        assertEquals(1201, devs.get(0).command().whitelist().get(0).commandCode());
    }

    @Test
    void workerPublishesBirthThenConnThenOnlyChanges() throws Exception {
        EdgeConfig.Device cfg = Yaml.read(PLC.replace("scanIntervalMs: 1000", "scanIntervalMs: 100"), EdgeConfig.Device.class);
        List<Pub> pubs = java.util.Collections.synchronizedList(new ArrayList<>());
        AtomicLong errors = new AtomicLong();
        List<List<LocalTagValue>> cycles = List.of(
                List.of(new LocalTagValue("weld/current", 1, 200f, Quality.GOOD), new LocalTagValue("weld/current_sp", 1, 240f, Quality.GOOD)),
                List.of(new LocalTagValue("weld/current", 2, 201f, Quality.GOOD), new LocalTagValue("weld/current_sp", 2, 240f, Quality.GOOD)),
                List.of(new LocalTagValue("weld/current", 3, 201f, Quality.GOOD), new LocalTagValue("weld/current_sp", 3, 240f, Quality.GOOD)),
                List.of(new LocalTagValue("weld/current", 4, null, Quality.BAD)));
        Driver fake = new Driver() {
            int n;

            @Override
            public void connect() { }

            @Override
            public List<LocalTagValue> collect() throws Exception {
                if (n >= cycles.size()) throw new java.io.IOException("connection reset");
                return cycles.get(n++);
            }

            @Override
            public void close() { }
        };
        DeviceWorker w = new DeviceWorker(cfg, (t, p, r) -> pubs.add(new Pub(t, p, r)), ms -> fake, errors);
        Thread th = new Thread(w);
        th.start();
        long until = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < until && pubs.stream().filter(p -> p.topic.contains("/conn/")).count() < 2) Thread.sleep(20);
        w.stop();
        th.interrupt();
        th.join(2000);
        List<String> topics = new ArrayList<>(pubs).stream().map(Pub::topic).toList();
        assertEquals(List.of("local/v1/birth/PLC-03", "local/v1/conn/PLC-03", "local/v1/raw/PLC-03", "local/v1/raw/PLC-03",
                "local/v1/raw/PLC-03", "local/v1/conn/PLC-03"), topics.subList(0, 6));
        LocalBirth birth = Json.read(pubs.get(0).payload, LocalBirth.class);
        assertEquals("opcua", birth.connector());
        assertEquals("A", birth.tags().get(0).engUnit());
        assertTrue(Json.read(pubs.get(1).payload, LocalConn.class).connected());
        assertEquals(2, Json.readList(pubs.get(2).payload, LocalTagValue.class).size());
        List<LocalTagValue> second = Json.readList(pubs.get(3).payload, LocalTagValue.class);
        assertEquals(1, second.size(), "변경된 태그만");
        assertEquals("weld/current", second.get(0).tag());
        // 세 번째 주기는 변경이 없어 발행하지 않고, 네 번째는 BAD로 바뀌어 발행한다
        assertEquals(Quality.BAD, Json.readList(pubs.get(4).payload, LocalTagValue.class).get(0).quality());
        LocalConn off = Json.read(pubs.get(5).payload, LocalConn.class);
        assertFalse(off.connected());
        assertEquals("connection reset", off.reason());
        assertTrue(errors.get() >= 2); // BAD 1 + 끊김 1
    }

    static EdgeConfig.Device sensor(String eui) {
        return Yaml.read("""
                deviceId: %s
                connector: lora
                brokerUrl: tcp://lns:1883
                topicFilter: application/+/device/+/event/up
                devEui: %s
                expectedIntervalSec: 300
                tags:
                  - { tag: temp, field: temperature, type: Float, engUnit: degC }
                  - { tag: door/open, field: door.open, type: Boolean }
                """.formatted(eui, eui.toLowerCase()), EdgeConfig.Device.class);
    }

    @Test
    void loraAcceptsOnlyRegisteredDevEuiAndUsesLnsTime() {
        List<Pub> pubs = new ArrayList<>();
        AtomicLong errors = new AtomicLong();
        long t0 = 1_795_400_000_000L;
        LoraHub hub = new LoraHub(List.of(sensor("A84041000181C061")), (t, p, r) -> pubs.add(new Pub(t, p, r)), 3, errors, t0);
        hub.start(t0);
        assertEquals(List.of("local/v1/birth/A84041000181C061", "local/v1/conn/A84041000181C061"), pubs.stream().map(Pub::topic).toList());
        LocalBirth b = Json.read(pubs.get(0).payload, LocalBirth.class);
        assertEquals(List.of("temp", "door/open", "rssi", "snr", "battery"), b.tags().stream().map(t -> t.tag()).toList());
        pubs.clear();

        String up = """
                {"deviceInfo":{"devEui":"a84041000181c061"},"time":"2026-11-23T10:13:20.500Z",
                 "rxInfo":[{"rssi":-97,"snr":7.5}],"object":{"temperature":21.5,"door":{"open":true},"battery":88}}""";
        hub.onUplink(up.getBytes(), t0 + 9_000);
        assertEquals(1, pubs.size());
        assertEquals("local/v1/raw/A84041000181C061", pubs.get(0).topic);
        List<LocalTagValue> v = Json.readList(pubs.get(0).payload, LocalTagValue.class);
        assertEquals(List.of("temp", "door/open", "rssi", "snr", "battery"), v.stream().map(LocalTagValue::tag).toList());
        assertEquals(java.time.Instant.parse("2026-11-23T10:13:20.500Z").toEpochMilli(), v.get(0).ts(), "ts는 LNS 수신 시각");
        assertEquals(21.5, ((Number) v.get(0).value()).doubleValue(), 1e-6);
        assertEquals(true, v.get(1).value());
        assertEquals(-97, ((Number) v.get(2).value()).intValue());

        // 등록되지 않은 devEUI와 형식이 틀린 메시지는 받지 않는다
        hub.onUplink(up.replace("a84041000181c061", "ffffffffffffffff").getBytes(), t0 + 10_000);
        hub.onUplink("{}".getBytes(), t0 + 10_000);
        assertEquals(1, pubs.size());
        assertEquals(1, hub.unregistered());
        assertEquals(1, errors.get());
        // v3 표기
        hub.onUplink("{\"devEUI\":\"A84041000181C061\",\"rxInfo\":[{\"rssi\":-90,\"loRaSNR\":5}],\"objectJSON\":\"{\\\"temperature\\\":20}\"}".getBytes(), t0 + 11_000);
        assertEquals(2, pubs.size());
    }

    @Test
    void loraMarksSilentSensorDisconnectedAfterThreeIntervals() {
        List<Pub> pubs = new ArrayList<>();
        long t0 = 1_795_400_000_000L;
        LoraHub hub = new LoraHub(List.of(sensor("A84041000181C061"), sensor("A84041000181C062")),
                (t, p, r) -> pubs.add(new Pub(t, p, r)), 3, new AtomicLong(), t0);
        hub.start(t0);
        String up = "{\"deviceInfo\":{\"devEui\":\"A84041000181C061\"},\"object\":{\"temperature\":1}}";
        hub.onUplink(up.getBytes(), t0 + 600_000);
        pubs.clear();
        hub.watchdog(t0 + 900_000); // 3 × 300초 = 900초: 아직 한도 안
        assertTrue(pubs.isEmpty());
        hub.watchdog(t0 + 901_000); // 한 번도 보내지 않은 센서만 끊김
        assertEquals(1, pubs.size());
        assertEquals("local/v1/conn/A84041000181C062", pubs.get(0).topic);
        assertFalse(Json.read(pubs.get(0).payload, LocalConn.class).connected());
        hub.watchdog(t0 + 902_000);
        assertEquals(1, pubs.size(), "한 번만 알린다");
        assertTrue(hub.stats().get("A84041000181C061").connected());
        // 다시 수신하면 birth → conn(true) → raw
        pubs.clear();
        hub.onUplink(up.replace("C061", "C062").getBytes(), t0 + 950_000);
        assertEquals(List.of("local/v1/birth/A84041000181C062", "local/v1/conn/A84041000181C062", "local/v1/raw/A84041000181C062"),
                pubs.stream().map(Pub::topic).toList());
    }
}
