package com.myiot.edge.cmd;

import static org.junit.jupiter.api.Assertions.*;

import com.myiot.contracts.Json;
import com.myiot.contracts.Yaml;
import com.myiot.contracts.edgeconfig.EdgeConfig;
import com.myiot.contracts.jws.CommandJws;
import com.myiot.contracts.payload.CommandClaims;
import com.myiot.contracts.payload.LocalTagValue;
import com.myiot.contracts.payload.Quality;
import com.myiot.contracts.payload.ReasonCodes;
import com.myiot.edge.cmd.CommandProcessor.Ack;
import com.myiot.edge.cmdlink.CommandField;
import com.myiot.edge.cmdlink.CommandLink;
import com.myiot.edge.cmdlink.CommandLinkFactory;
import com.myiot.edge.cmdlink.LinkContext;
import com.myiot.edge.cmdlink.LinkException;
import com.myiot.edge.cmdlink.LinkHealth;
import com.myiot.edge.linkhost.LinkHandshake;
import com.myiot.edge.linktck.FakePlc;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PublicKey;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * C04 3.0.0 명령 링크 경로 (B16-4, INTERFACES-v2.3 §4): 링크 팩 적재(격리 로더, cmdlink.yaml 재검사, minCmdVer), 장치별 링크·HB_EDGE·재연결,
 * 통신 오류 → E_PLC_TIMEOUT, command.params 시간 덮어쓰기, 사전조건 현재값(local/v1/raw 우선), /internal/stats 링크 상태.
 */
class CommandLinkPathTest {
    static final String G = "HHI-D01-P03";
    static final String E = "WELD-EDGE-012";
    static final String KID = "cmd-sign-2026q4";
    static final EdgeConfig.Device DEVICE = Yaml.read("""
            deviceId: PLC-07
            connector: xgt
            endpoint: tcp://10.20.3.17:2004
            scanIntervalMs: 1000
            params: { station: 3 }
            tags:
              - { tag: weld/current,    addr: '%DW100', type: Float, engUnit: A }
              - { tag: weld/current_sp, addr: '%DW104', type: Float, engUnit: A }
            command:
              link: xgt
              base: '%DW2000'
              params: { ackTimeoutMs: 500 }
              whitelist: [ { commandCode: 1201, tag: weld/current_sp, min: 80.0, max: 320.0 } ]
            """, EdgeConfig.Device.class);

    KeyPair key;
    AtomicLong clock = new AtomicLong(1_795_400_005_000L);
    FakePlc plc;
    History history;
    List<Ack> acks = new ArrayList<>();
    LatestValues latest = new LatestValues();

    @BeforeEach
    void setUp() throws Exception {
        key = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        plc = new FakePlc(clock::get);
        history = new History(null);
    }

    @AfterEach
    void tearDown() throws Exception {
        history.close();
    }

    CommandProcessor processor(EdgeConfig.Device dev, CommandProcessor.Links links) {
        Map<String, PublicKey> keys = Map.of(KID, key.getPublic());
        G4Verifier verifier = new G4Verifier(G, E, () -> keys, Map.of(dev.deviceId(), dev), history, () -> true);
        return new CommandProcessor(verifier, history, links, acks::add, d -> Runnable::run, clock::get, clock::addAndGet,
                new CommandProcessor.Timing(new LinkHandshake.Timing(2000, 5000, 50), 1000, 100), latest);
    }

    String cmd(String device, double value, CommandClaims.Precondition pre) {
        CommandClaims c = new CommandClaims("1.0", UUID.randomUUID().toString(), new CommandClaims.Target(G, E, device, 1201, "weld/current_sp"),
                value, "Float", "A", pre, "L2", new CommandClaims.Requester("user", "u12345"), clock.get(), clock.get() + 10_000, "n");
        return CommandJws.sign(c, key.getPrivate(), KID);
    }

    List<String> stages() {
        return acks.stream().map(a -> a.stage() + (a.reasonCode() == null ? "" : ":" + a.reasonCode())).toList();
    }

    /** FakePlc를 감싼 시험용 팩토리. connectFailures만큼 connect()가 실패한다. */
    static final class FakeFactory implements CommandLinkFactory {
        final FakePlc plc;
        final AtomicInteger connectFailures = new AtomicInteger();
        final AtomicBoolean ioError = new AtomicBoolean();
        LinkContext lastCtx;

        FakeFactory(FakePlc plc) {
            this.plc = plc;
        }

        @Override
        public String name() { return "xgt"; }

        @Override
        public String spiVersion() { return SPI_VERSION; }

        @Override
        public CommandLink create(LinkContext ctx) {
            lastCtx = ctx;
            CommandLink inner = plc.link();
            return new CommandLink() {
                @Override
                public void connect() throws LinkException {
                    if (connectFailures.getAndDecrement() > 0) throw new LinkException("refused", "connection refused");
                }

                @Override
                public void write(CommandField f, Object v) throws LinkException {
                    if (ioError.get()) throw new LinkException("io", "broken pipe");
                    inner.write(f, v);
                }

                @Override
                public Object read(CommandField f) throws LinkException {
                    if (ioError.get()) throw new LinkException("io", "broken pipe");
                    return inner.read(f);
                }

                @Override
                public Object readTag(String tag) throws LinkException { return inner.readTag(tag); }

                @Override
                public LinkHealth health() { return new LinkHealth(true, null, 0, "test"); }

                @Override
                public void close() { }
            };
        }
    }

    @Test
    void deviceLinkConnectsWritesHeartbeatAndReconnects(@TempDir Path dir) {
        FakeFactory f = new FakeFactory(plc);
        f.connectFailures.set(1);
        LinkRegistry reg = LinkRegistry.of(Map.of("xgt", f));
        DeviceLink l = new DeviceLink(DEVICE, reg.get("xgt"), dir);
        l.heartbeat(); // 연결 실패
        assertFalse(l.connected());
        assertNull(l.current());
        assertEquals(1, l.errCnt.get());
        assertTrue(l.reason().startsWith("refused"), l.reason());
        l.heartbeat();
        l.heartbeat();
        assertTrue(l.connected());
        assertNull(l.reason());
        assertEquals(List.of("HB_EDGE=1", "HB_EDGE=2"), plc.writes);
        // LinkContext: 계약 2.0 장치 설정 그대로 (endpoint, command.base·params, 태그 addr)
        assertEquals("tcp://10.20.3.17:2004", f.lastCtx.endpoint());
        assertEquals("%DW2000", f.lastCtx.commandBase());
        assertEquals(500, f.lastCtx.params().get("ackTimeoutMs"));
        assertEquals(Map.of("station", 3), f.lastCtx.deviceParams(), "장치 params (읽기 전용)");
        assertThrows(UnsupportedOperationException.class, () -> f.lastCtx.deviceParams().put("x", 1));
        assertEquals("%DW104", f.lastCtx.tags().get(1).addr());
        // 통신 오류 → 연결을 버리고 다음 하트비트에서 다시 붙는다
        f.ioError.set(true);
        l.heartbeat();
        assertFalse(l.connected());
        f.ioError.set(false);
        l.heartbeat();
        assertTrue(l.connected());

        List<CmdStatus.Link> st = CmdRuntime.linkStats(reg, Map.of(DEVICE.deviceId(), l));
        assertEquals(1, st.size());
        assertEquals("xgt", st.get(0).name());
        assertTrue(st.get(0).loaded());
        assertEquals(new CmdStatus.Device("PLC-07", true, null, 2), st.get(0).devices().get(0));
        String json = new String(Json.write(st.get(0)));
        assertTrue(json.contains("\"devices\":[{\"deviceId\":\"PLC-07\",\"connected\":true"), json);
    }

    @Test
    void linkNotLoadedRejectsWithPlcTimeoutAndShowsInStats(@TempDir Path dir) {
        LinkRegistry reg = LinkRegistry.of(Map.of());
        DeviceLink l = new DeviceLink(DEVICE, null, dir);
        l.heartbeat(); // 링크가 없으면 아무것도 하지 않는다
        CommandProcessor p = processor(DEVICE, d -> l.current());
        p.onRequest(cmd("PLC-07", 245.0, null));
        assertEquals(List.of("RECEIVED", "REJECTED:E_PLC_TIMEOUT"), stages());
        CmdStatus.Link s = CmdRuntime.linkStats(reg, Map.of("PLC-07", l)).get(0);
        assertFalse(s.loaded());
        assertEquals("not in CMD_LINKS", s.error());
        assertEquals("link xgt not loaded", s.devices().get(0).reason());
    }

    @Test
    void linkErrorDuringHandshakeIsPlcTimeoutAndDropsConnection(@TempDir Path dir) {
        FakeFactory f = new FakeFactory(plc);
        DeviceLink l = new DeviceLink(DEVICE, LinkRegistry.of(Map.of("xgt", f)).get("xgt"), dir);
        l.heartbeat();
        assertTrue(l.connected());
        CommandProcessor p = processor(DEVICE, new CommandProcessor.Links() {
            @Override
            public CommandLink connected(String d) { return l.current(); }

            @Override
            public void failed(String d, Exception e) { l.drop(e); }
        });
        f.ioError.set(true);
        p.onRequest(cmd("PLC-07", 245.0, null));
        assertEquals(List.of("RECEIVED", "REJECTED:E_PLC_TIMEOUT"), stages());
        assertFalse(l.connected(), "통신 오류 뒤 연결을 버린다");
        assertTrue(l.reason().startsWith("io"), l.reason());
    }

    @Test
    void commandParamsOverrideAckTimeout() {
        plc.silent = true;
        plc.set(CommandField.HB_EDGE, 1);
        CommandProcessor p = processor(DEVICE, d -> plc.link());
        long t0 = clock.get();
        p.onRequest(cmd("PLC-07", 245.0, null));
        assertEquals(List.of("RECEIVED", "REJECTED:E_PLC_TIMEOUT"), stages());
        long waited = clock.get() - t0;
        assertTrue(waited >= 500 && waited < 800, "command.params.ackTimeoutMs = 500: " + waited);
    }

    @Test
    void preconditionUsesLocalRawFirstThenLink() {
        plc.set(CommandField.HB_EDGE, 1);
        CommandProcessor p = processor(DEVICE, d -> plc.link());
        CommandClaims.Precondition pre = new CommandClaims.Precondition("weld/current_sp", 240.0, 0.5);
        // 로컬 버스 최근값이 200이면 PLC(240)와 상관없이 거부: 사전조건 현재값은 local/v1/raw (B16-4)
        latest.onRaw("PLC-07", Json.write(List.of(new LocalTagValue("weld/current_sp", clock.get(), 200.0, Quality.GOOD))), clock.get());
        p.onRequest(cmd("PLC-07", 245.0, pre));
        assertEquals("REJECTED:E_PRECONDITION", stages().get(1));
        assertFalse(plc.commandWritten());
        acks.clear();
        // 최근값이 수집 주기 × 2(2초)보다 오래되면 링크로 직접 읽는다 → PLC 240 → 통과
        clock.addAndGet(5000);
        plc.set(CommandField.HB_EDGE, 2);
        p.onRequest(cmd("PLC-07", 245.0, pre));
        assertEquals(List.of("RECEIVED", "EXECUTED", "VERIFIED"), stages());
    }

    // ---------------------------------------------------------------- 팩 적재 (demo 팩, 격리 로더)

    static Path demoPack(Path root) throws Exception {
        Path src = Path.of(System.getProperty("iiot.demoLinkPack"));
        Path dst = root.resolve("demo");
        try (Stream<Path> s = Files.walk(src)) {
            for (Path p : s.sorted(Comparator.naturalOrder()).toList()) {
                Path t = dst.resolve(src.relativize(p).toString());
                if (Files.isDirectory(p)) Files.createDirectories(t);
                else Files.copy(p, t);
            }
        }
        return dst;
    }

    @Test
    void loadsDemoPackInIsolatedLoaderAndRunsCommandEndToEnd(@TempDir Path root) throws Exception {
        demoPack(root);
        try (LinkRegistry reg = LinkRegistry.load(root, LinkRegistry.names(" demo, missing ,"), CmdVersion.VERSION)) {
            assertEquals(List.of("demo"), List.copyOf(reg.loaded().keySet()));
            assertTrue(reg.failed().containsKey("missing"));
            LinkRegistry.Entry e = reg.get("demo");
            assertEquals("2.0.1", e.version());
            assertNotSame(getClass().getClassLoader(), e.factory().getClass().getClassLoader());
            assertSame(CommandLinkFactory.class, e.loader().loadClass(CommandLinkFactory.class.getName()), "SPI는 C04 것을 쓴다");
            assertThrows(ClassNotFoundException.class, () -> e.loader().loadClass("com.myiot.contracts.Json"), "계약·호스트 라이브러리는 안 보인다");

            EdgeConfig.Device dev = Yaml.read("""
                    deviceId: DEMO-01
                    connector: demo
                    endpoint: demo://c04-test
                    tags:
                      - { tag: weld/current_sp, type: Float, engUnit: A, addr: sp }
                    command:
                      link: demo
                      base: demo-area
                      params: { target: weld/current_sp, initial: 240.0, ackDelayMs: 20, doneDelayMs: 50 }
                      whitelist: [ { commandCode: 1201, tag: weld/current_sp, min: 80.0, max: 320.0 } ]
                    """, EdgeConfig.Device.class);
            DeviceLink l = new DeviceLink(dev, e, root.resolve("work"));
            l.heartbeat();
            assertTrue(l.connected(), l.reason());
            // demo 링크는 실시간 시계로 PLC를 흉내 낸다: 실시간 처리기로 돌린다
            Map<String, PublicKey> keys = Map.of(KID, key.getPublic());
            G4Verifier verifier = new G4Verifier(G, E, () -> keys, Map.of(dev.deviceId(), dev), history, () -> true);
            CommandProcessor p = new CommandProcessor(verifier, history, d -> l.current(), acks::add, d -> Runnable::run,
                    System::currentTimeMillis, Thread::sleep, new CommandProcessor.Timing(new LinkHandshake.Timing(2000, 3000, 10), 1000, 20));
            clock.set(System.currentTimeMillis());
            p.onRequest(cmd("DEMO-01", 250.0, new CommandClaims.Precondition("weld/current_sp", 240.0, 0.5)));
            assertEquals(List.of("RECEIVED", "EXECUTED", "VERIFIED"), stages());
            assertEquals(250.0, ((Number) acks.get(2).readbackValue()).doubleValue(), 1e-6);
            l.close();
        }
    }

    @Test
    void rejectsPackWhoseMinCmdVerIsNewer(@TempDir Path root) throws Exception {
        demoPack(root);
        try (LinkRegistry reg = LinkRegistry.load(root, List.of("demo"), "2.9.0")) {
            assertTrue(reg.loaded().isEmpty());
            assertTrue(reg.failed().get("demo").contains("minCmdVer"), reg.failed().toString());
        }
        // cmdlink.yaml 변조: 검수 1인 → 거부 (review.reviewers ≥ 2)
        Path y = root.resolve("demo/cmdlink.yaml");
        Files.writeString(y, Files.readString(y).replace("reviewers: 2", "reviewers: 1"));
        try (LinkRegistry reg = LinkRegistry.load(root, List.of("demo"), CmdVersion.VERSION)) {
            assertTrue(reg.failed().get("demo").contains("reviewers"), reg.failed().toString());
        }
    }
}
