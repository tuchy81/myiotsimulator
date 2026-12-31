package com.myiot.edge.cmd;

import static org.junit.jupiter.api.Assertions.*;

import com.myiot.contracts.CommandArea;
import com.myiot.contracts.Yaml;
import com.myiot.contracts.edgeconfig.EdgeConfig;
import com.myiot.contracts.jws.CommandJws;
import com.myiot.contracts.payload.CmdStage;
import com.myiot.contracts.payload.CommandClaims;
import com.myiot.contracts.payload.ReasonCodes;
import com.myiot.edge.cmd.CommandProcessor.Ack;
import com.myiot.edge.cmdlink.CommandField;
import com.myiot.edge.linkhost.LinkHandshake;
import com.myiot.edge.linktck.FakePlc;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PublicKey;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** G4 검증 순서와 사유 코드, 프로토콜 중립 핸드셰이크(명령 링크 SPI), 명령 처리 흐름 (스펙 03 §8, S3-12–15, B16-4). */
class CommandAgentTest {
    static final String G = "HHI-D01-P03";
    static final String E = "WELD-EDGE-012";
    static final String D = "PLC-03";
    static final String KID = "cmd-sign-2026q4";
    static final EdgeConfig.Device DEVICE = Yaml.read("""
            deviceId: PLC-03
            connector: opcua
            endpoint: opc.tcp://plc-sim:4842
            tags:
              - { tag: weld/current,    addr: 'ns=3;s="DB10"."Weld"."Current"',   type: Float, engUnit: A }
              - { tag: weld/current_sp, addr: 'ns=3;s="DB10"."Weld"."CurrentSp"', type: Float, engUnit: A }
            command:
              link: opcua
              base: 'ns=3;s="DB20"."Cmd"'
              whitelist: [ { commandCode: 1201, tag: weld/current_sp, min: 80.0, max: 320.0 } ]
            """, EdgeConfig.Device.class);

    KeyPair key;
    KeyPair otherKey;
    AtomicLong clock = new AtomicLong(1_795_400_005_000L);
    FakePlc plc;
    History history;
    boolean switchOn = true;
    boolean plcConnected = true;
    List<Ack> acks = new ArrayList<>();
    List<Runnable> queued = new ArrayList<>();
    boolean queueMode;
    CommandProcessor proc;

    @BeforeEach
    void setUp() throws Exception {
        KeyPairGenerator g = KeyPairGenerator.getInstance("Ed25519");
        key = g.generateKeyPair();
        otherKey = g.generateKeyPair();
        plc = new FakePlc(clock::get);
        history = new History(null);
        Map<String, PublicKey> keys = Map.of(KID, key.getPublic());
        G4Verifier verifier = new G4Verifier(G, E, () -> keys, Map.of(D, DEVICE), history, () -> switchOn);
        proc = new CommandProcessor(verifier, history, d -> plcConnected ? plc.link() : null, acks::add,
                d -> r -> {
                    if (queueMode) queued.add(r);
                    else r.run();
                },
                clock::get, clock::addAndGet, new CommandProcessor.Timing(new LinkHandshake.Timing(2000, 5000, 50), 1000, 100));
    }

    @AfterEach
    void tearDown() throws Exception {
        history.close();
    }

    CommandClaims claims(String id, double value, CommandClaims.Precondition pre) {
        return new CommandClaims("1.0", id, new CommandClaims.Target(G, E, D, 1201, "weld/current_sp"), value, "Float", "A",
                pre, "L2", new CommandClaims.Requester("user", "u12345"), clock.get(), clock.get() + 10_000, "b64:AAAA");
    }

    String sign(CommandClaims c) {
        return CommandJws.sign(c, key.getPrivate(), KID);
    }

    String id() {
        return UUID.randomUUID().toString();
    }

    List<String> stages() {
        return acks.stream().map(a -> a.stage() + (a.reasonCode() == null ? "" : ":" + a.reasonCode())).toList();
    }

    void assertRejected(String reason) {
        assertEquals(List.of("RECEIVED", "REJECTED:" + reason), stages());
        assertFalse(plc.commandWritten(), "G4에서 거부된 명령은 PLC에 쓰지 않는다");
    }

    // ---------------------------------------------------------------- S3-12 수락

    @Test
    void acceptedCommandGoesReceivedExecutedVerified() {
        String id = id();
        proc.onRequest(sign(claims(id, 245.0, new CommandClaims.Precondition("weld/current_sp", 240.0, 0.5))));
        assertEquals(List.of("RECEIVED", "EXECUTED", "VERIFIED"), stages());
        Ack v = acks.get(2);
        assertEquals(id, v.commandId());
        assertEquals(245.0, ((Number) v.readbackValue()).doubleValue(), 1e-6);
        assertEquals(CmdVersion.VERSION, v.agentVersion());
        assertNotNull(v.plcTs());
        assertEquals(245.0, plc.tags.get("weld/current_sp"));
        // 스펙 00 §3.3 순서: SEQ·CODE·VALUE → REQ=1 → (ACK, DONE) → REQ=0
        List<String> w = plc.writes;
        int seq = w.indexOf("CMD_SEQ=" + CommandArea.seqOf(id));
        assertTrue(seq >= 0);
        assertEquals("CMD_CODE=1201", w.get(seq + 1));
        assertEquals("CMD_VALUE=245.0", w.get(seq + 2));
        assertEquals("CMD_REQ=1", w.get(seq + 3));
        assertEquals("CMD_REQ=0", w.get(seq + 4));
        assertEquals(false, plc.get(CommandField.CMD_ACK));
        assertEquals(false, plc.get(CommandField.CMD_DONE));
    }

    // ---------------------------------------------------------------- S3-13 거부 10종

    @Test
    void rejectsBadSignatureAndUnknownKid() {
        proc.onRequest(CommandJws.sign(claims(id(), 245.0, null), otherKey.getPrivate(), KID));
        assertRejected(ReasonCodes.E_SIG);
        acks.clear();
        proc.onRequest(CommandJws.sign(claims(id(), 245.0, null), key.getPrivate(), "cmd-sign-unknown"));
        assertRejected(ReasonCodes.E_SIG);
        acks.clear();
        // 페이로드 변조
        String[] p = sign(claims(id(), 245.0, null)).split("\\.");
        String tampered = new String(Base64.getUrlDecoder().decode(p[1])).replace("245.0", "300.0");
        proc.onRequest(p[0] + "." + Base64.getUrlEncoder().withoutPadding().encodeToString(tampered.getBytes()) + "." + p[2]);
        assertRejected(ReasonCodes.E_SIG);
        acks.clear();
        proc.onRequest("not-a-jws"); // commandId를 읽을 수 없으면 ACK도 낼 수 없다
        assertTrue(acks.isEmpty());
    }

    @Test
    void rejectsForeignTarget() {
        for (CommandClaims.Target t : List.of(new CommandClaims.Target("HHI-D01-P04", E, D, 1201, "weld/current_sp"),
                new CommandClaims.Target(G, "WELD-EDGE-013", D, 1201, "weld/current_sp"),
                new CommandClaims.Target(G, E, "PLC-99", 1201, "weld/current_sp"))) {
            acks.clear();
            CommandClaims c = claims(id(), 245.0, null);
            proc.onRequest(sign(new CommandClaims(c.schemaVersion(), c.commandId(), t, c.value(), c.valueType(), c.unit(), null,
                    c.riskLevel(), c.requester(), c.issuedAt(), c.expiresAt(), c.nonce())));
            assertRejected(ReasonCodes.E_TARGET);
        }
    }

    @Test
    void rejectsExpiredAndDuplicate() { // S3-14
        String jws = sign(claims(id(), 245.0, null));
        clock.addAndGet(10_000);
        proc.onRequest(jws);
        assertRejected(ReasonCodes.E_EXPIRED);

        acks.clear();
        plc.set(CommandField.HB_EDGE, 1); // 실행부의 1초 하트비트에 해당
        plc.writes.clear();
        String again = sign(claims(id(), 245.0, null));
        proc.onRequest(again);
        assertEquals(List.of("RECEIVED", "EXECUTED", "VERIFIED"), stages());
        acks.clear();
        int before = plc.writes.size();
        proc.onRequest(again); // 같은 commandId 재전송
        assertEquals(List.of("RECEIVED", "REJECTED:E_DUP"), stages());
        assertEquals(before, plc.writes.size());
        assertEquals(1, plc.executions);
    }

    @Test
    void rejectsEverythingWhenLocalSwitchIsOff() { // S3-15
        switchOn = false;
        proc.onRequest(sign(claims(id(), 245.0, null)));
        assertRejected(ReasonCodes.E_LOCAL_DISABLED);
    }

    @Test
    void rejectsOutsideWhitelist() {
        proc.onRequest(sign(claims(id(), 400.0, null))); // 범위 밖
        assertRejected(ReasonCodes.E_WHITELIST);
        for (CommandClaims.Target t : List.of(new CommandClaims.Target(G, E, D, 9999, "weld/current_sp"),
                new CommandClaims.Target(G, E, D, 1201, "weld/current"))) {
            acks.clear();
            CommandClaims c = claims(id(), 245.0, null);
            proc.onRequest(sign(new CommandClaims(c.schemaVersion(), c.commandId(), t, c.value(), c.valueType(), c.unit(), null,
                    c.riskLevel(), c.requester(), c.issuedAt(), c.expiresAt(), c.nonce())));
            assertRejected(ReasonCodes.E_WHITELIST);
        }
    }

    @Test
    void rejectsWhenPreconditionDoesNotHold() {
        plc.tags.put("weld/current_sp", 200.0);
        proc.onRequest(sign(claims(id(), 245.0, new CommandClaims.Precondition("weld/current_sp", 240.0, 0.5))));
        assertRejected(ReasonCodes.E_PRECONDITION);
    }

    @Test
    void plcNakBecomesPlcRejectWithReason() {
        plc.forceNak = CommandArea.NAK_STATE;
        proc.onRequest(sign(claims(id(), 245.0, null)));
        assertEquals(List.of("RECEIVED", "REJECTED:E_PLC_REJECT"), stages());
        assertEquals(CommandArea.NAK_STATE, acks.get(1).plcReason());
        assertEquals("CMD_REQ=0", plc.writes.get(plc.writes.size() - 1));
        assertEquals(240.0, plc.tags.get("weld/current_sp"));
    }

    @Test
    void noAnswerWithinTwoSecondsIsPlcTimeout() {
        plc.silent = true;
        long t0 = clock.get();
        proc.onRequest(sign(claims(id(), 245.0, null)));
        assertEquals(List.of("RECEIVED", "REJECTED:E_PLC_TIMEOUT"), stages());
        long waited = clock.get() - t0;
        assertTrue(waited >= 2000 && waited < 2300, "ACK·NAK 대기는 2초: " + waited);
        assertEquals("CMD_REQ=0", plc.writes.get(plc.writes.size() - 1));
        acks.clear();
        plcConnected = false;
        proc.onRequest(sign(claims(id(), 245.0, null)));
        assertEquals(List.of("RECEIVED", "REJECTED:E_PLC_TIMEOUT"), stages());
    }

    @Test
    void readbackMismatchIsReported() {
        plc.drift = 3.0;
        proc.onRequest(sign(claims(id(), 245.0, null)));
        assertEquals(List.of("RECEIVED", "EXECUTED", "REJECTED:E_READBACK"), stages());
        assertEquals(248.0, ((Number) acks.get(2).readbackValue()).doubleValue(), 1e-6);
    }

    // ---------------------------------------------------------------- 검증 순서

    @Test
    void checksRunInSpecOrder() {
        // 모든 조건을 한꺼번에 어기고 앞에서부터 하나씩 고치면 사유가 표의 순서대로 나온다
        switchOn = false;
        plc.tags.put("weld/current_sp", 200.0);
        CommandClaims.Precondition pre = new CommandClaims.Precondition("weld/current_sp", 240.0, 0.5);
        java.util.function.BiFunction<String, Boolean, CommandClaims> build = (id, foreign) -> new CommandClaims("1.0", id,
                new CommandClaims.Target(foreign ? "HHI-D01-P04" : G, E, D, 1201, "weld/current_sp"), 999.0, "Float", "A", pre, "L2",
                null, clock.get() - 20_000, clock.get() - 10_000, "n");
        String dupId = id();

        proc.onRequest(CommandJws.sign(build.apply(dupId, true), otherKey.getPrivate(), KID));
        assertEquals("REJECTED:E_SIG", stages().get(1));
        acks.clear();
        proc.onRequest(sign(build.apply(dupId, true)));
        assertEquals("REJECTED:E_TARGET", stages().get(1));
        acks.clear();
        proc.onRequest(sign(build.apply(dupId, false)));
        assertEquals("REJECTED:E_EXPIRED", stages().get(1));
        acks.clear();
        // 만료를 고친다. 스위치·화이트리스트·precondition은 여전히 어긴다 → 5번
        CommandClaims live = new CommandClaims("1.0", dupId, new CommandClaims.Target(G, E, D, 1201, "weld/current_sp"), 999.0,
                "Float", "A", pre, "L2", null, clock.get(), clock.get() + 10_000, "n");
        proc.onRequest(sign(live));
        assertEquals("REJECTED:E_LOCAL_DISABLED", stages().get(1));
        acks.clear();
        proc.onRequest(sign(live)); // 같은 commandId → 4번이 5번보다 먼저
        assertEquals("REJECTED:E_DUP", stages().get(1));
        acks.clear();
        switchOn = true;
        CommandClaims c6 = new CommandClaims("1.0", id(), live.target(), 999.0, "Float", "A", pre, "L2", null, clock.get(), clock.get() + 10_000, "n");
        proc.onRequest(sign(c6));
        assertEquals("REJECTED:E_WHITELIST", stages().get(1));
        acks.clear();
        CommandClaims c7 = new CommandClaims("1.0", id(), live.target(), 245.0, "Float", "A", pre, "L2", null, clock.get(), clock.get() + 10_000, "n");
        proc.onRequest(sign(c7));
        assertEquals("REJECTED:E_PRECONDITION", stages().get(1));
        assertFalse(plc.commandWritten());
    }

    // ---------------------------------------------------------------- 동시 실행 제한

    @Test
    void secondCommandWaitsAndExpiresIfTtlPasses() {
        queueMode = true;
        proc.onRequest(sign(claims(id(), 245.0, null)));
        proc.onRequest(sign(claims(id(), 250.0, null)));
        assertEquals(List.of("RECEIVED", "RECEIVED"), stages());
        assertEquals(2, queued.size(), "장치별 실행기에 순서대로 쌓인다");
        queued.get(0).run();
        assertEquals(245.0, plc.tags.get("weld/current_sp"));
        clock.addAndGet(10_000); // 앞 명령이 오래 걸려 뒤 명령의 TTL이 지났다
        queued.get(1).run();
        assertEquals("EXPIRED:E_EXPIRED", stages().get(stages().size() - 1));
        assertEquals(245.0, plc.tags.get("weld/current_sp"));
        assertEquals(1, plc.executions);
    }

    // ---------------------------------------------------------------- 핸드셰이크 단독

    @Test
    void handshakeAgainstFakePlc() throws Exception {
        LinkHandshake.Timing t = new LinkHandshake.Timing(2000, 5000, 50);
        com.myiot.edge.cmdlink.CommandLink link = plc.link();
        plc.set(CommandField.HB_EDGE, 1);
        LinkHandshake.Result ok = LinkHandshake.run(link, 77, 1201, 250f, t, clock::get, clock::addAndGet);
        assertEquals(LinkHandshake.Kind.DONE, ok.kind());
        assertEquals(250f, ok.result());
        // PLC 인터록: 범위 밖은 NAK 4, 모르는 코드는 NAK 5
        LinkHandshake.Result range = LinkHandshake.run(link, 78, 1201, 500f, t, clock::get, clock::addAndGet);
        assertEquals(LinkHandshake.Kind.NAK, range.kind());
        assertEquals(CommandArea.NAK_RANGE, range.reason());
        assertEquals(CommandArea.NAK_UNKNOWN_CODE, LinkHandshake.run(link, 79, 7, 250f, t, clock::get, clock::addAndGet).reason());
        // 하트비트가 5초 넘게 멈추면 NAK 9
        clock.addAndGet(6000);
        assertEquals(CommandArea.NAK_NO_HEARTBEAT, LinkHandshake.run(link, 80, 1201, 250f, t, clock::get, clock::addAndGet).reason());
        // 같은 CMD_SEQ는 다시 실행하지 않는다
        plc.set(CommandField.HB_EDGE, 2);
        int n = plc.executions;
        LinkHandshake.run(link, 81, 1201, 260f, t, clock::get, clock::addAndGet);
        LinkHandshake.run(link, 81, 1201, 270f, t, clock::get, clock::addAndGet);
        assertEquals(n + 1, plc.executions);
        assertEquals(260.0, plc.tags.get("weld/current_sp"));
        // ACK 뒤 DONE이 오지 않으면 TIMEOUT
        plc.doneDelay = 60_000;
        assertEquals(LinkHandshake.Kind.TIMEOUT, LinkHandshake.run(link, 82, 1201, 250f, t, clock::get, clock::addAndGet).kind());
    }

    // ---------------------------------------------------------------- 부속

    @Test
    void trustKeysSwitchAndHistory(@TempDir Path dir) throws Exception {
        String pem = "-----BEGIN PUBLIC KEY-----\n" + Base64.getMimeEncoder().encodeToString(key.getPublic().getEncoded()) + "\n-----END PUBLIC KEY-----\n";
        Files.writeString(dir.resolve(KID + ".pub"), pem);
        KeyPair ec = KeyPairGenerator.getInstance("EC").generateKeyPair(); // cosign.pub 같은 다른 키는 건너뛴다
        Files.writeString(dir.resolve("cosign.pub"), "-----BEGIN PUBLIC KEY-----\n"
                + Base64.getMimeEncoder().encodeToString(ec.getPublic().getEncoded()) + "\n-----END PUBLIC KEY-----\n");
        assertEquals(java.util.Set.of(KID), TrustKeys.load(dir).keySet());

        Path sw = dir.resolve("cmd-switch");
        assertFalse(LocalSwitch.enabled(sw), "파일이 없으면 꺼짐");
        Files.writeString(sw, "enabled\n");
        assertTrue(LocalSwitch.enabled(sw));
        Files.writeString(sw, "disabled\n");
        assertFalse(LocalSwitch.enabled(sw));

        try (History h = new History(dir.resolve("data"))) {
            h.remember("a", clock.get(), D, 1201, 245.0);
            assertTrue(h.seen("a"));
            assertFalse(h.seen("b"));
            assertEquals(0, h.purge(clock.get() + History.RETAIN_MS - 1));
            assertEquals(1, h.purge(clock.get() + History.RETAIN_MS + 1)); // 24시간 보관
            assertFalse(h.seen("a"));
        }
    }
}
