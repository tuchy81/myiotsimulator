package com.myiot.sim;

import static org.junit.jupiter.api.Assertions.*;

import com.myiot.sim.config.SimConfig;
import com.myiot.sim.engine.SignalEngine;
import com.myiot.sim.engine.VirtualPlc;
import com.myiot.sim.fault.Fault;
import com.myiot.sim.fault.FaultService;
import com.myiot.sim.modbus.ModbusTcpServer;
import com.myiot.sim.protocol.ProtocolHost;
import com.myiot.sim.protocol.ProtocolRegistry;
import com.myiot.sim.protocol.ProtocolServer;
import com.myiot.sim.protocol.demo.DemoProtocolFactory;
import com.myiot.sim.protocol.demo.DemoTextServer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.BufferedReader;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.ConnectException;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 프로토콜 서버 SPI (B16-9, S1-11): ServiceLoader 발견, 설정 protocol 선택, demo 서버, 장애 전달. */
class ProtocolServerSpiTest {
    private ProtocolHost host;
    private SimRuntime rt;

    @AfterEach
    void tearDown() {
        if (host != null) host.close();
        if (rt != null) rt.stop();
    }

    private static String yaml(String plcs) {
        return "apiVersion: sim/v1\nseed: 7\nplcs:\n" + plcs;
    }

    private static SignalEngine engine(String plcs) {
        SignalEngine e = new SignalEngine(SimConfig.parse(yaml(plcs)), null);
        e.step(System.currentTimeMillis());
        return e;
    }

    /** demo 한 줄 클라이언트. */
    private static final class Client implements AutoCloseable {
        final Socket s;
        final BufferedReader in;
        final OutputStream out;

        Client(int port) throws IOException {
            s = new Socket("127.0.0.1", port);
            s.setSoTimeout(3000);
            in = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
            out = s.getOutputStream();
        }

        String call(String line) throws IOException {
            out.write((line + "\n").getBytes(StandardCharsets.UTF_8));
            out.flush();
            return in.readLine();
        }

        @Override public void close() throws IOException { s.close(); }
    }

    private static void await(BooleanSupplier cond, long ms) throws InterruptedException {
        long until = System.currentTimeMillis() + ms;
        while (!cond.getAsBoolean()) {
            if (System.currentTimeMillis() > until) fail("시간 안에 조건이 맞지 않았다");
            Thread.sleep(20);
        }
    }

    // ---- 발견·선택 ----

    @Test
    void factoriesAreDiscoveredByServiceLoader() {
        ProtocolRegistry r = ProtocolRegistry.discover();
        assertTrue(r.names().containsAll(List.of("opcua", "modbus", "demo")), r.names().toString());
        assertInstanceOf(DemoProtocolFactory.class, r.factory("demo"));
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> r.factory("profinet"));
        assertTrue(e.getMessage().contains("profinet"));
    }

    @Test
    void protocolSelectionFromConfig() {
        SignalEngine e = engine("""
                  - { deviceId: A, template: pump, opcua: { port: 4842 }, modbus: { port: 504 } }
                  - { deviceId: B, template: pump, protocol: demo, params: { demo: { port: 7100 } } }
                  - { deviceId: C, template: pump, protocol: [modbus, demo] }
                  - { deviceId: D, template: pump, protocol: 'opcua, demo' }
                """);
        List<ProtocolRegistry.Binding> plan = ProtocolRegistry.discover().plan(e.plcs());
        // 기본값은 지금까지와 같이 opcua + modbus, 포트는 기존 설정 그대로
        assertEquals(List.of("opcua", "modbus"), e.plc("A").protocols());
        assertEquals(List.of("A:opcua:4842", "A:modbus:504", "B:demo:7100", "C:modbus:" + e.plc("C").modbusPort,
                        "C:demo:7000", "D:opcua:" + e.plc("D").opcuaPort, "D:demo:7001"),
                plan.stream().map(b -> b.plc().deviceId + ":" + b.factory().name() + ":" + b.port()).toList());

        SignalEngine bad = engine("  - { deviceId: X, template: pump, protocol: [opcua, nosuch] }\n");
        assertThrows(IllegalArgumentException.class, () -> ProtocolRegistry.discover().plan(bad.plcs()));
        SignalEngine dup = engine("""
                  - { deviceId: X, template: pump, protocol: demo, params: { demo: { port: 7100 } } }
                  - { deviceId: Y, template: pump, protocol: demo, params: { demo: { port: 7100 } } }
                """);
        assertThrows(IllegalArgumentException.class, () -> ProtocolRegistry.discover().plan(dup.plcs()));
    }

    @Test
    void existingSimYamlKeepsOpcUaAndModbus() throws Exception {
        SimConfig c = SimConfig.load(Path.of("../config/sim.yaml"));
        for (SimConfig.ResolvedPlc p : c.resolve()) assertEquals(List.of("opcua", "modbus"), p.protocols(), p.deviceId());
    }

    // ---- demo 서버 ----

    private DemoTextServer startDemo(SignalEngine e, String plc) throws Exception {
        VirtualPlc p = e.plc(plc);
        host = new ProtocolHost(p, ProtocolRegistry.discover().plan(e.plcs()), e.plcs(), List.of("localhost"));
        host.start();
        assertTrue(host.listening());
        return (DemoTextServer) host.server("demo");
    }

    @Test
    void demoServerReadsTagsAndDrivesCommandArea() throws Exception {
        SignalEngine e = engine("  - { deviceId: PLC-03, template: weld-robot, protocol: demo, params: { demo: { port: 0 } } }\n");
        VirtualPlc plc = e.plc("PLC-03");
        DemoTextServer demo = startDemo(e, "PLC-03");
        assertNull(host.server("opcua"));                       // 설정에 없는 프로토콜은 열지 않는다
        try (Client c = new Client(demo.port())) {
            assertEquals("PONG", c.call("PING"));
            assertTrue(c.call("TAGS").contains(TestSupport.CUR));
            String[] r = c.call("GET " + TestSupport.SP).split(" ");
            assertEquals("OK", r[0]);
            assertEquals(String.valueOf(plc.read(TestSupport.SP).value()), r[1]);
            assertEquals("GOOD", r[2]);
            assertTrue(c.call("GET nosuch").startsWith("ERR"));

            // 태그 쓰기 = 값 직접 지정
            assertEquals("OK", c.call("SET " + TestSupport.STATE + " 1"));
            assertEquals(1, plc.read(TestSupport.STATE).value());

            // 명령 영역: 필드 쓰기만 한다. 판정·ACK·DONE은 공통 command 패키지
            assertEquals("OK", c.call("SET HB_EDGE 1"));
            assertEquals("OK", c.call("SET CMD_SEQ 42"));
            assertEquals("OK", c.call("SET CMD_CODE 1201"));
            assertEquals("OK", c.call("SET CMD_VALUE 250"));
            assertTrue(c.call("SET CMD_ACK 1").startsWith("ERR 읽기 전용"));
            assertEquals("OK", c.call("SET CMD_REQ 1"));
            long t0 = System.currentTimeMillis();
            while (!"OK true".equals(c.call("GET CMD_DONE"))) {
                assertTrue(System.currentTimeMillis() - t0 < 3000, "DONE이 오지 않는다");
                Thread.sleep(20);
            }
            assertEquals("OK true", c.call("GET CMD_ACK"));
            assertEquals("OK 250.0", c.call("GET CMD_RESULT"));
            assertEquals(250f, plc.read(TestSupport.SP).value());
            assertEquals("ACCEPT", plc.commandLog().get(0).verdict);
            assertEquals("OK", c.call("SET CMD_REQ 0"));
            assertEquals("OK false", c.call("GET CMD_ACK"));
        }
        assertEquals(0, host.clients("modbus"));
    }

    @Test
    void demoCommandInterlockStaysInCommonPackage() throws Exception {
        SignalEngine e = engine("  - { deviceId: PLC-03, template: weld-robot, protocol: demo, params: { demo: { port: 0 } } }\n");
        DemoTextServer demo = startDemo(e, "PLC-03");
        e.plc("PLC-03").setManual(TestSupport.STATE, 0, System.currentTimeMillis());   // 정지 중 → 인터록 사유 3
        try (Client c = new Client(demo.port())) {
            for (String l : List.of("SET HB_EDGE 7", "SET CMD_SEQ 1", "SET CMD_CODE 1201", "SET CMD_VALUE 250", "SET CMD_REQ 1"))
                assertEquals("OK", c.call(l));
            long t0 = System.currentTimeMillis();
            while (!"OK true".equals(c.call("GET CMD_NAK"))) {
                assertTrue(System.currentTimeMillis() - t0 < 3000, "NAK가 오지 않는다");
                Thread.sleep(20);
            }
            assertEquals("OK 3", c.call("GET CMD_REASON"));
        }
    }

    // ---- 장애 전달 ----

    @Test
    void faultsReachProtocolServersGenerically() throws Exception {
        SignalEngine e = engine("  - { deviceId: PLC-03, template: weld-robot, protocol: [modbus, demo], modbus: { port: 0 }, params: { demo: { port: 0 } } }\n");
        FaultService faults = new FaultService(e);
        DemoTextServer demo = startDemo(e, "PLC-03");
        faults.setOnChange(() -> {
            try { host.reconcile(); } catch (Exception x) { throw new IllegalStateException(x); }
        });
        int port = demo.port();
        ProtocolServer modbus = host.server("modbus");

        // disconnect: 실행부가 모든 서버를 닫는다 (서버 쪽 코드 없이)
        Fault d = new Fault();
        d.kind = "disconnect";
        d.plc = "PLC-03";
        Fault started = faults.start(d, "test");
        assertFalse(host.listening());
        assertFalse(modbus.isRunning());
        assertNull(host.server("demo"));
        assertThrows(ConnectException.class, () -> new Socket("127.0.0.1", port).close());
        faults.stop(started.id);
        assertTrue(host.listening());                            // 팩토리로 새로 만들어 다시 엶
        DemoTextServer demo2 = (DemoTextServer) host.server("demo");
        assertNotSame(demo, demo2);

        try (Client c = new Client(demo2.port())) {
            assertEquals("PONG", c.call("PING"));
            // slow: 응답 지연
            Fault slow = new Fault();
            slow.kind = "slow";
            slow.plc = "*";
            slow.delayMs = 300L;
            Fault s1 = faults.start(slow, "test");
            long t0 = System.currentTimeMillis();
            assertEquals("PONG", c.call("PING"));
            assertTrue(System.currentTimeMillis() - t0 >= 280, "지연이 걸리지 않았다");
            faults.stop(s1.id);

            // noResponse: 접속은 두고 답하지 않는다
            Fault nr = new Fault();
            nr.kind = "noResponse";
            nr.plc = "PLC-03";
            Fault n1 = faults.start(nr, "test");
            c.s.setSoTimeout(400);
            assertThrows(SocketTimeoutException.class, () -> c.call("PING"));
            assertTrue(host.listening());
            faults.stop(n1.id);
            c.s.setSoTimeout(3000);
            assertEquals("PONG", c.call("PING"));
        }

        // Modbus도 같은 noResponse 훅을 쓴다
        Fault nr = new Fault();
        nr.kind = "noResponse";
        nr.plc = "PLC-03";
        Fault n2 = faults.start(nr, "test");
        int mport = ((ModbusTcpServer) host.server("modbus")).port();
        try (Socket s = new Socket("127.0.0.1", mport)) {
            s.setSoTimeout(400);
            byte[] req = {0, 1, 0, 0, 0, 6, 1, 3, 0, 100, 0, 2};        // FC03 HR100 × 2
            s.getOutputStream().write(req);
            assertThrows(SocketTimeoutException.class, () -> s.getInputStream().read());
            faults.stop(n2.id);
            s.setSoTimeout(3000);
            s.getOutputStream().write(req);
            DataInputStream in = new DataInputStream(s.getInputStream());
            byte[] resp = new byte[13];
            in.readFully(resp);
            assertEquals(3, resp[7]);
        }
    }

    // ---- S1-11: SimRuntime은 고치지 않고 설정만으로 demo 기동 ----

    @Test
    void simRuntimeStartsDemoFromConfigOnly(@TempDir Path dir) throws Exception {
        Path cfg = dir.resolve("sim.yaml");
        Files.writeString(cfg, yaml("  - { deviceId: PLC-03, template: weld-robot, protocol: demo, params: { demo: { port: 0 } } }\n"));
        rt = new SimRuntime(cfg.toString(), dir.toString(), "localhost", new SimpleMeterRegistry());
        rt.start();
        ProtocolHost h = rt.servers("PLC-03");
        assertEquals(List.of("demo"), h.protocols());
        assertTrue(rt.listening("PLC-03"));
        int port = ((DemoTextServer) h.server("demo")).port();
        try (Client c = new Client(port)) {
            assertTrue(c.call("GET " + TestSupport.CUR).startsWith("OK "));
        }
        // 공통 /api/faults 경로 (FaultService → SimRuntime.reconcile, 비동기)
        Fault d = new Fault();
        d.kind = "disconnect";
        d.plc = "PLC-03";
        Fault f = rt.faults().start(d, "test");
        await(() -> !rt.listening("PLC-03"), 3000);
        rt.faults().stop(f.id);
        await(() -> rt.listening("PLC-03"), 3000);
    }
}
