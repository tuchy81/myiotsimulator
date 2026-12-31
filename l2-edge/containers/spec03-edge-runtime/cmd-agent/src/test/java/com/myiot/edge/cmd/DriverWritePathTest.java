package com.myiot.edge.cmd;

import static org.junit.jupiter.api.Assertions.*;

import com.myiot.contracts.CommandArea;
import com.myiot.contracts.Json;
import com.myiot.contracts.Yaml;
import com.myiot.contracts.edgeconfig.EdgeConfig;
import com.myiot.contracts.jws.CommandJws;
import com.myiot.contracts.payload.CmdWrite;
import com.myiot.contracts.payload.CmdWriteResult;
import com.myiot.contracts.payload.CommandClaims;
import com.myiot.contracts.payload.LocalTagValue;
import com.myiot.contracts.payload.Quality;
import com.myiot.edge.cmd.CommandProcessor.Ack;
import com.myiot.edge.cmd.plc.Handshake;
import com.myiot.edge.common.CollectorApi;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PublicKey;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** C04 쓰기 대행 경로 (B05 (6), INTERFACES §1.5, S3-25·S3-26): 단계 전이, 사유 대응, allowWrite, 사전조건 신선도. */
class DriverWritePathTest {
    static final String G = "HHI-D01-P03";
    static final String E = "WELD-EDGE-012";
    static final String KID = "cmd-sign-2026q4";
    static final EdgeConfig.Device XGT = Yaml.read("""
            deviceId: PLC-07
            connector: xgt
            endpoint: 10.20.3.17:2004
            scanIntervalMs: 1000
            tags:
              - { tag: weld/current,    addr: '%DW100', type: Float, engUnit: A }
              - { tag: weld/current_sp, addr: '%DW104', type: Float, engUnit: A }
            command:
              base: '%DW2000'
              whitelist: [ { commandCode: 1201, tag: weld/current_sp, min: 80.0, max: 320.0 } ]
            """, EdgeConfig.Device.class);
    /** 공식 opcua 팩의 쓰기 구현을 시험할 때: 내장 connector라도 writeVia: driver면 대행 경로 (S3-25). */
    static final EdgeConfig.Device OPCUA_VIA_DRIVER = Yaml.read("""
            deviceId: PLC-03
            connector: opcua
            endpoint: opc.tcp://plc-sim:4842
            tags:
              - { tag: weld/current_sp, nodeId: 'ns=3;s="DB10"."Weld"."CurrentSp"', type: Float, engUnit: A }
            command:
              base: 'ns=3;s="DB20"."Cmd"'
              options: { writeVia: driver }
              whitelist: [ { commandCode: 1201, tag: weld/current_sp, min: 80.0, max: 320.0 } ]
            """, EdgeConfig.Device.class);

    final class FakeWrites implements DriverWrites {
        Boolean allow = Boolean.TRUE;
        final List<CmdWrite> published = new ArrayList<>();
        final Deque<CmdWriteResult> replies = new ArrayDeque<>();
        boolean silent;

        @Override
        public Boolean allowWrite(EdgeConfig.Device device) {
            return allow;
        }

        @Override
        public CmdWriteResult write(CmdWrite w, long waitUntilTs) {
            published.add(w);
            if (silent) {
                clock.set(waitUntilTs);
                return null;
            }
            CmdWriteResult r = replies.poll();
            return r == null ? null : new CmdWriteResult(w.writeId(), w.commandId(), r.outcome(), r.plcReason(), r.result(), r.plcTs());
        }
    }

    KeyPair key;
    final AtomicLong clock = new AtomicLong(1_798_685_000_000L);
    final List<Ack> acks = new ArrayList<>();
    final List<Runnable> queued = new ArrayList<>();
    boolean queueMode;
    final FakeWrites writes = new FakeWrites();
    final LatestValues latest = new LatestValues();
    History history;
    CommandProcessor proc;
    boolean plcTouched;

    @BeforeEach
    void setUp() throws Exception {
        key = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        history = new History(null);
        Map<String, PublicKey> keys = Map.of(KID, key.getPublic());
        G4Verifier verifier = new G4Verifier(G, E, () -> keys, Map.of("PLC-07", XGT, "PLC-03", OPCUA_VIA_DRIVER), history, () -> true);
        proc = new CommandProcessor(verifier, history, d -> {
            plcTouched = true;
            return null;
        }, acks::add, (t, p) -> fail("vendor cmd/write must not be used"),
                d -> r -> {
                    if (queueMode) queued.add(r);
                    else r.run();
                },
                clock::get, clock::addAndGet, new CommandProcessor.Timing(new Handshake.Timing(2000, 10_000, 50), 1000, 100),
                writes, latest);
        raw("PLC-07", 240.0);
        raw("PLC-03", 240.0);
    }

    @AfterEach
    void tearDown() throws Exception {
        history.close();
    }

    void raw(String dev, double sp) {
        latest.onRaw(dev, Json.write(List.of(new LocalTagValue("weld/current_sp", clock.get(), (float) sp, Quality.GOOD))), clock.get());
    }

    String send(String dev, double value, CommandClaims.Precondition pre) {
        String id = UUID.randomUUID().toString();
        proc.onRequest(CommandJws.sign(new CommandClaims("1.0", id, new CommandClaims.Target(G, E, dev, 1201, "weld/current_sp"), value,
                "Float", "A", pre, "L2", new CommandClaims.Requester("user", "u1"), clock.get(), clock.get() + 10_000, "n"),
                key.getPrivate(), KID));
        return id;
    }

    List<String> stages() {
        return acks.stream().map(a -> a.stage() + (a.reasonCode() == null ? "" : ":" + a.reasonCode())).toList();
    }

    static CmdWriteResult reply(String outcome, String reason, Object result) {
        return new CmdWriteResult(null, null, outcome, reason, result, 1_798_685_006_080L);
    }

    @Test
    void acceptedWriteGoesReceivedExecutedVerified() { // S3-25
        writes.replies.add(reply(CmdWriteResult.DONE, null, 245.0));
        long t0 = clock.get();
        String id = send("PLC-07", 245.0, new CommandClaims.Precondition("weld/current_sp", 240.0, 0.5));
        assertEquals(List.of("RECEIVED", "EXECUTED", "VERIFIED"), stages());
        assertEquals(1, writes.published.size());
        CmdWrite w = writes.published.get(0);
        assertEquals(id + "/1", w.writeId());
        assertEquals(id, w.commandId());
        assertEquals("PLC-07", w.deviceId());
        assertEquals(CommandArea.seqOf(id), w.cmdSeq(), "cmdSeq는 C04가 정한다");
        assertEquals(1201, w.commandCode());
        assertEquals(245.0, ((Number) w.value()).doubleValue());
        assertEquals(2000, w.ackTimeoutMs());
        assertEquals(t0 + 2000 + 10_000 + CommandProcessor.PROXY_MARGIN_MS, w.deadlineTs());
        assertEquals(245.0, ((Number) acks.get(2).readbackValue()).doubleValue());
        assertEquals(1_798_685_006_080L, acks.get(2).plcTs());
        assertFalse(plcTouched, "대행 장치에는 PlcLink를 쓰지 않는다");
        assertEquals("VERIFIED", proc.last().stage());
        assertEquals(1, proc.verified.get());
    }

    @Test
    void allowWriteFalseRejectsWithoutPublishing() { // S3-26
        writes.allow = Boolean.FALSE;
        send("PLC-07", 245.0, null);
        assertEquals(List.of("RECEIVED", "REJECTED:E_WHITELIST"), stages());
        assertEquals(0, writes.published.size(), "cmd/write 발행 0");
        acks.clear();
        writes.allow = null; // 수집 호스트에 닿지 않음
        send("PLC-07", 245.0, null);
        assertEquals(List.of("RECEIVED", "REJECTED:E_PLC_TIMEOUT"), stages());
        assertEquals(0, writes.published.size());
    }

    @Test
    void outcomesMapToReasonCodes() {
        writes.replies.add(reply(CmdWriteResult.NAK, "3", null));
        send("PLC-07", 245.0, null);
        assertEquals(List.of("RECEIVED", "REJECTED:E_PLC_REJECT"), stages());
        assertEquals(3, acks.get(1).plcReason());
        acks.clear();
        writes.replies.add(reply(CmdWriteResult.TIMEOUT, null, null));
        send("PLC-07", 245.0, null);
        assertEquals(List.of("RECEIVED", "REJECTED:E_PLC_TIMEOUT"), stages());
        acks.clear();
        writes.replies.add(reply(CmdWriteResult.DONE, null, 248.0)); // 재읽기 불일치
        send("PLC-07", 245.0, null);
        assertEquals(List.of("RECEIVED", "EXECUTED", "REJECTED:E_READBACK"), stages());
        assertEquals(248.0, ((Number) acks.get(2).readbackValue()).doubleValue());
    }

    @Test
    void noReplyExpiresAfterDeadline() throws Exception {
        writes.silent = true;
        String id = send("PLC-07", 245.0, null);
        assertEquals(List.of("RECEIVED", "EXPIRED:E_EXPIRED"), stages());
        assertTrue(history.recent(5).stream().anyMatch(r -> id.equals(r.get("command_id")) && "EXPIRED".equals(r.get("stage"))
                && String.valueOf(r.get("reason")).endsWith(":UNCERTAIN")), "PLC 반영 여부 미확정으로 기록");
    }

    @Test
    void preconditionUsesRecentRawValueWithStaleness() {
        // 값이 다르면 E_PRECONDITION
        send("PLC-07", 245.0, new CommandClaims.Precondition("weld/current_sp", 100.0, 0.5));
        assertEquals(List.of("RECEIVED", "REJECTED:E_PRECONDITION"), stages());
        acks.clear();
        // 수집 주기(1000ms) × 2보다 오래된 값이면 E_PRECONDITION
        clock.addAndGet(2001);
        send("PLC-07", 245.0, new CommandClaims.Precondition("weld/current_sp", 240.0, 0.5));
        assertEquals(List.of("RECEIVED", "REJECTED:E_PRECONDITION"), stages());
        assertEquals(0, writes.published.size());
        // 새 raw가 오면 통과 (다른 태그의 raw라도 장치가 수집 중이면 마지막 값은 유효하다)
        acks.clear();
        latest.onRaw("PLC-07", Json.write(List.of(new LocalTagValue("weld/current", clock.get(), 201f, Quality.GOOD))), clock.get());
        writes.replies.add(reply(CmdWriteResult.DONE, null, 245.0));
        send("PLC-07", 245.0, new CommandClaims.Precondition("weld/current_sp", 240.0, 0.5));
        assertEquals(List.of("RECEIVED", "EXECUTED", "VERIFIED"), stages());
    }

    @Test
    void builtinConnectorWithWriteViaDriverUsesProxy() { // 공식 opcua 팩으로 S3-25를 시험하는 경로
        writes.replies.add(reply(CmdWriteResult.DONE, null, 245.0));
        send("PLC-03", 245.0, null);
        assertEquals(List.of("RECEIVED", "EXECUTED", "VERIFIED"), stages());
        assertEquals("PLC-03", writes.published.get(0).deviceId());
        assertFalse(plcTouched);
    }

    @Test
    void oneWriteAtATimePerDevice() {
        queueMode = true;
        writes.replies.add(reply(CmdWriteResult.DONE, null, 245.0));
        writes.replies.add(reply(CmdWriteResult.DONE, null, 250.0));
        send("PLC-07", 245.0, null);
        send("PLC-07", 250.0, null);
        assertEquals(0, writes.published.size(), "장치별 실행기에서 기다린다");
        queued.get(0).run();
        assertEquals(1, writes.published.size(), "앞 지시의 결과를 받기 전에는 다음 지시를 내지 않는다");
        queued.get(1).run();
        assertEquals(2, writes.published.size());
        assertEquals(List.of("RECEIVED", "RECEIVED", "EXECUTED", "VERIFIED", "EXECUTED", "VERIFIED"), stages());
    }

    @Test
    void busWritesMatchResultsByWriteIdAndAskCollectorForPermission() throws Exception {
        List<String> topics = new ArrayList<>();
        CollectorApi.Stats[] stats = {new CollectorApi.Stats("collector-xgt", "xgt", "1.0.0", "2.0.0", true, 0,
                List.of(new CollectorApi.Device("PLC-07", true, null, 1L, 2, 2, 1.0, 0, 1000, true)))};
        int[] fetches = {0};
        BusDriverWrites bw = new BusDriverWrites((t, p) -> topics.add(t), n -> {
            fetches[0]++;
            return stats[0];
        }, clock::get);
        assertEquals(Boolean.TRUE, bw.allowWrite(XGT));
        assertEquals(Boolean.TRUE, bw.allowWrite(XGT));
        assertEquals(1, fetches[0], "5초 캐시");
        assertEquals(Boolean.FALSE, BusDriverWrites.decide(new CollectorApi.Stats("c", "xgt", "1", "2", false, 0, List.of()), "PLC-07"));
        assertNull(BusDriverWrites.decide(null, "PLC-07"));
        assertNull(BusDriverWrites.decide(stats[0], "PLC-99"));

        CmdWrite w = new CmdWrite("x/1", "x", "PLC-07", 1, 1201, 245.0, "Float", 2000, clock.get() + 5000);
        Thread t = new Thread(() -> {
            try {
                Thread.sleep(100);
            } catch (InterruptedException ignored) {
                // 시험
            }
            bw.onResult("local/v1/cmd/result/PLC-07", Json.write(new CmdWriteResult("other/1", "other", "DONE", null, 1.0, 1L)));
            bw.onResult("local/v1/cmd/result/PLC-07", Json.write(new CmdWriteResult("x/1", "x", "DONE", null, 245.0, 1L)));
        });
        t.start();
        CmdWriteResult r = bw.write(w, clock.get() + 5000);
        t.join();
        assertEquals(List.of("local/v1/cmd/write/PLC-07"), topics);
        assertNotNull(r);
        assertEquals("x/1", r.writeId());
        assertNull(bw.write(new CmdWrite("y/1", "y", "PLC-07", 2, 1201, 245.0, "Float", 2000, 0), clock.get() + 50), "회신 없음");
    }
}
