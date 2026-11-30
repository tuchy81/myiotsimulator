package com.myiot.sim;

import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;
import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.ushort;
import static org.junit.jupiter.api.Assertions.*;

import com.myiot.contracts.CommandArea;
import com.myiot.contracts.payload.Quality;
import com.myiot.sim.engine.SignalEngine;
import com.myiot.sim.engine.VirtualPlc;
import com.myiot.sim.fault.Fault;
import com.myiot.sim.fault.FaultService;
import com.myiot.sim.modbus.ModbusTcpServer;
import com.myiot.sim.opcua.PlcOpcUaServer;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.eclipse.milo.opcua.sdk.client.OpcUaClient;
import org.eclipse.milo.opcua.sdk.client.api.subscriptions.UaSubscription;
import org.eclipse.milo.opcua.stack.core.AttributeId;
import org.eclipse.milo.opcua.stack.core.Identifiers;
import org.eclipse.milo.opcua.stack.core.security.SecurityPolicy;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.ExtensionObject;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.QualifiedName;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant;
import org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.UShort;
import org.eclipse.milo.opcua.stack.core.types.enumerated.MonitoringMode;
import org.eclipse.milo.opcua.stack.core.types.enumerated.TimestampsToReturn;
import org.eclipse.milo.opcua.stack.core.types.structured.EUInformation;
import org.eclipse.milo.opcua.stack.core.types.structured.MonitoredItemCreateRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.MonitoringParameters;
import org.eclipse.milo.opcua.stack.core.types.structured.ReadValueId;
import org.eclipse.milo.opcua.stack.core.types.structured.ReferenceDescription;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * OPC UA 서버를 표준 클라이언트(Milo 클라이언트)로 검사한다: 접속·탐색·구독(S1-01), IF-1 주소·타입·품질(S1-02),
 * 명령 영역 노드(S1-05), Modbus와 값 일치(S1-09), 접속 끊기 후 복귀(S1-08의 축소판).
 */
@org.junit.jupiter.api.TestMethodOrder(org.junit.jupiter.api.MethodOrderer.MethodName.class)
class OpcUaServerTest {
    private static final int NS = 3;
    private static SignalEngine engine;
    private static VirtualPlc plc;
    private static FaultService faults;
    private static PlcOpcUaServer server;
    private static OpcUaClient client;
    private static Thread ticker;
    private static int port;

    @BeforeAll
    static void setUp() throws Exception {
        engine = TestSupport.engine(5);
        plc = engine.plc("PLC-03");
        faults = new FaultService(engine);
        engine.step(System.currentTimeMillis());
        port = TestSupport.freePort();
        server = new PlcOpcUaServer(plc, List.of("localhost"), port);
        server.start();
        ticker = new Thread(() -> {
            try {
                while (true) {
                    engine.step(System.currentTimeMillis());
                    Thread.sleep(100);
                }
            } catch (InterruptedException ignore) {
                // 끝
            }
        });
        ticker.setDaemon(true);
        ticker.start();
        client = connect();
    }

    private static OpcUaClient connect() throws Exception {
        OpcUaClient c = OpcUaClient.create("opc.tcp://localhost:" + port,
                eps -> eps.stream().filter(e -> SecurityPolicy.None.getUri().equals(e.getSecurityPolicyUri())).findFirst(),
                b -> b.setRequestTimeout(uint(5000)).build());
        c.connect().get(10, TimeUnit.SECONDS);
        return c;
    }

    @AfterAll
    static void tearDown() throws Exception {
        ticker.interrupt();
        try {
            client.disconnect().get(5, TimeUnit.SECONDS);
        } catch (Exception ignore) {
            // 이미 끊김
        }
        server.stop();
    }

    private static NodeId node(String name) { return new NodeId(NS, name); }

    private static DataValue read(String name) throws Exception {
        return client.readValue(0, TimestampsToReturn.Both, node(name)).get(5, TimeUnit.SECONDS);
    }

    private static StatusCode write(String name, Object v) throws Exception {
        return client.writeValue(node(name), new DataValue(new Variant(v), null, null)).get(5, TimeUnit.SECONDS);
    }

    @Test
    void namespaceIndexAndBrowse() throws Exception {                    // S1-01 탐색, S1-02 주소
        String[] uris = (String[]) client.readValue(0, TimestampsToReturn.Neither, Identifiers.Server_NamespaceArray).get().getValue().getValue();
        assertEquals("urn:myiot:sim:plc:PLC-03", uris[NS], Arrays.toString(uris));
        List<ReferenceDescription> top = client.getAddressSpace().browse(Identifiers.ObjectsFolder);
        assertTrue(top.stream().anyMatch(r -> "PLC-03".equals(r.getBrowseName().getName())));
        List<ReferenceDescription> tags = client.getAddressSpace().browse(node("PLC-03.Tags"));
        assertEquals(12, tags.size());
        assertTrue(tags.stream().anyMatch(r -> TestSupport.CUR.equals(r.getNodeId().getIdentifier())));
        List<ReferenceDescription> cmd = client.getAddressSpace().browse(node("PLC-03.Cmd"));
        assertEquals(11, cmd.size());
        assertTrue(cmd.stream().anyMatch(r -> "\"DB20\".\"Cmd\".\"CMD_REQ\"".equals(r.getNodeId().getIdentifier())));
    }

    @Test
    void typesStatusTimestampAndUnits() throws Exception {               // S1-02 타입 대응
        DataValue cur = read(TestSupport.CUR);
        assertInstanceOf(Float.class, cur.getValue().getValue());                         // REAL → Float
        assertTrue(cur.getStatusCode().isGood());
        assertNotNull(cur.getSourceTime());
        assertTrue(Math.abs(cur.getSourceTime().getJavaTime() - System.currentTimeMillis()) < 2000);
        assertInstanceOf(Integer.class, read(TestSupport.STATE).getValue().getValue());   // DINT → Int32
        assertInstanceOf(Boolean.class, read("\"DB10\".\"Run\".\"ArcOn\"").getValue().getValue());
        assertInstanceOf(Double.class, read("\"DB10\".\"Energy\".\"Total\"").getValue().getValue());   // LREAL → Double
        assertEquals("WELD-PRG-07", read("\"DB10\".\"Info\".\"Program\"").getValue().getValue());      // STRING
        assertInstanceOf(UShort.class, read("\"DB20\".\"Cmd\".\"HB_PLC\"").getValue().getValue());     // UInt16
        assertInstanceOf(Float.class, read("\"DB20\".\"Cmd\".\"CMD_VALUE\"").getValue().getValue());
        assertInstanceOf(Boolean.class, read("\"DB20\".\"Cmd\".\"CMD_REQ\"").getValue().getValue());
        assertEquals(Identifiers.Float, client.read(0, TimestampsToReturn.Neither,
                        List.of(new ReadValueId(node(TestSupport.CUR), AttributeId.DataType.uid(), null, QualifiedName.NULL_VALUE)))
                .get().getResults()[0].getValue().getValue());

        // 단위: EngineeringUnits 속성
        ExtensionObject xo = (ExtensionObject) read(TestSupport.CUR + ".EngineeringUnits").getValue().getValue();
        EUInformation eu = (EUInformation) xo.decode(client.getStaticSerializationContext());
        assertEquals("A", eu.getDisplayName().getText());
        assertTrue(client.getAddressSpace().browse(node(TestSupport.CUR)).stream()
                .anyMatch(r -> "EngineeringUnits".equals(r.getBrowseName().getName())));
    }

    @Test
    void qualityFaultMapsToStatusCodeTopBits() throws Exception {        // 스펙 00 §3.1 품질 대응
        Fault f = new Fault();
        f.kind = "quality";
        f.plc = "PLC-03";
        f.tag = TestSupport.VOLT;
        f.quality = "BAD";
        String id = faults.start(f, "test").id;
        assertEquals(Quality.BAD, Quality.fromOpcUaStatus(read(TestSupport.VOLT).getStatusCode().getValue()));
        faults.stop(id);
        f.quality = "UNCERTAIN";
        id = faults.start(f, "test").id;
        assertEquals(Quality.UNCERTAIN, Quality.fromOpcUaStatus(read(TestSupport.VOLT).getStatusCode().getValue()));
        faults.stop(id);
        assertEquals(Quality.GOOD, Quality.fromOpcUaStatus(read(TestSupport.VOLT).getStatusCode().getValue()));
    }

    @Test
    void subscriptionDeliversChanges() throws Exception {                // S1-01 구독
        LinkedBlockingQueue<DataValue> got = new LinkedBlockingQueue<>();
        UaSubscription sub = client.getSubscriptionManager().createSubscription(200.0).get(5, TimeUnit.SECONDS);
        ReadValueId rv = new ReadValueId(node(TestSupport.CUR), AttributeId.Value.uid(), null, QualifiedName.NULL_VALUE);
        MonitoringParameters params = new MonitoringParameters(sub.nextClientHandle(), 100.0, null, uint(10), true);
        sub.createMonitoredItems(TimestampsToReturn.Both, List.of(new MonitoredItemCreateRequest(rv, MonitoringMode.Reporting, params)),
                (item, i) -> item.setValueConsumer(got::add)).get(5, TimeUnit.SECONDS);
        DataValue a = got.poll(5, TimeUnit.SECONDS);
        DataValue b = got.poll(5, TimeUnit.SECONDS);
        DataValue c = got.poll(5, TimeUnit.SECONDS);
        assertNotNull(a);
        assertNotNull(b);
        assertNotNull(c);
        assertTrue(new java.util.HashSet<>(List.of(a.getValue().getValue(), b.getValue().getValue(), c.getValue().getValue())).size() >= 2);
        assertNotNull(c.getSourceTime());
        client.getSubscriptionManager().deleteSubscription(sub.getSubscriptionId()).get(5, TimeUnit.SECONDS);
    }

    @Test
    void commandHandshakeOverOpcUaNodes() throws Exception {             // S1-05를 OPC UA로
        String base = plc.commandBase;
        assertTrue(write(TestSupport.STATE, 1).isGood());               // 태그 쓰기 = 값 직접 지정
        assertTrue(write(CommandArea.node(base, "HB_EDGE"), ushort(11)).isGood());
        assertTrue(write(CommandArea.node(base, "CMD_SEQ"), ushort(CommandArea.seqOf("cmd-0001"))).isGood());
        assertTrue(write(CommandArea.node(base, "CMD_CODE"), ushort(1201)).isGood());
        assertTrue(write(CommandArea.node(base, "CMD_VALUE"), 245.5f).isGood());
        long t0 = System.currentTimeMillis();
        assertTrue(write(CommandArea.node(base, "CMD_REQ"), true).isGood());
        boolean ack = false, done = false;
        long doneMs = -1;
        while (System.currentTimeMillis() - t0 < 3000 && !done) {
            assertEquals(false, read(CommandArea.node(base, "CMD_NAK")).getValue().getValue());
            if ((Boolean) read(CommandArea.node(base, "CMD_ACK")).getValue().getValue()) ack = true;
            if ((Boolean) read(CommandArea.node(base, "CMD_DONE")).getValue().getValue()) {
                done = true;
                doneMs = System.currentTimeMillis() - t0;
            }
            Thread.sleep(10);
        }
        assertTrue(ack && done);
        assertTrue(doneMs < 1000, "REQ→DONE " + doneMs + "ms");
        assertEquals(245.5f, read(CommandArea.node(base, "CMD_RESULT")).getValue().getValue());
        assertEquals(245.5f, read(TestSupport.SP).getValue().getValue());
        assertTrue(write(CommandArea.node(base, "CMD_REQ"), false).isGood());
        assertEquals(false, read(CommandArea.node(base, "CMD_ACK")).getValue().getValue());
        assertEquals(false, read(CommandArea.node(base, "CMD_DONE")).getValue().getValue());
        assertFalse(write(CommandArea.node(base, "CMD_ACK"), true).isGood());           // 읽기 전용
        plc.releaseManual(TestSupport.STATE);
    }

    @Test
    void modbusRealEqualsOpcUaValue() throws Exception {                 // S1-09
        ModbusTcpServer mb = new ModbusTcpServer(plc, 0);
        mb.start();
        try {
            Fault fz = new Fault();                                      // 두 번 읽는 사이 값이 바뀌지 않게 멈춘다
            fz.kind = "freeze";
            fz.plc = "PLC-03";
            fz.tag = TestSupport.CUR;
            String id = faults.start(fz, "test").id;
            float viaOpc = (Float) read(TestSupport.CUR).getValue().getValue();
            int[] w = plc.readHolding(100, 2, System.currentTimeMillis());
            com.ghgande.j2mod.modbus.facade.ModbusTCPMaster m = new com.ghgande.j2mod.modbus.facade.ModbusTCPMaster("127.0.0.1", mb.port());
            m.connect();
            var r = m.readMultipleRegisters(100, 2);
            m.disconnect();
            assertEquals(viaOpc, Float.intBitsToFloat((r[0].getValue() << 16) | r[1].getValue()));
            assertEquals(viaOpc, Float.intBitsToFloat((w[0] << 16) | w[1]));
            faults.stop(id);
        } finally {
            mb.stop();
        }
    }

    @Test
    void zzDisconnectThenReconnect() throws Exception {                  // S1-08 축소판: 서버를 내렸다 올린다
        assertTrue(server.sessions() >= 1);
        server.stop();
        assertThrows(Exception.class, () -> client.readValue(0, TimestampsToReturn.Both, node(TestSupport.CUR)).get(3, TimeUnit.SECONDS));
        server.start();
        OpcUaClient again = connect();
        try {
            DataValue v1 = again.readValue(0, TimestampsToReturn.Both, node(TestSupport.CUR)).get(5, TimeUnit.SECONDS);
            Thread.sleep(400);
            DataValue v2 = again.readValue(0, TimestampsToReturn.Both, node(TestSupport.CUR)).get(5, TimeUnit.SECONDS);
            assertTrue(v1.getStatusCode().isGood());
            assertNotEquals(v1.getValue().getValue(), v2.getValue().getValue());   // 값 갱신 재개
        } finally {
            again.disconnect().get(5, TimeUnit.SECONDS);
        }
    }
}
