package com.myiot.edge.collector.host;

import static org.junit.jupiter.api.Assertions.*;

import com.myiot.contracts.Json;
import com.myiot.contracts.payload.CmdWrite;
import com.myiot.contracts.payload.CmdWriteResult;
import com.myiot.edge.spi.CollectorDriver;
import com.myiot.edge.spi.CommandWrite;
import com.myiot.edge.spi.DriverException;
import com.myiot.edge.spi.DriverHealth;
import com.myiot.edge.spi.TagDescriptor;
import com.myiot.edge.spi.WriteOutcome;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/** 쓰기 대행 (B05 (6), INTERFACES §1.4): writeId 멱등(S3-29), 생존 신호 감시(S3-27), 결과 회신. */
class WriteProxyTest {
    record Pub(String topic, byte[] payload) {}

    static final class FakeDriver implements CollectorDriver {
        final List<CommandWrite> writes = new ArrayList<>();
        final List<Long> heartbeats = new ArrayList<>();
        WriteOutcome next = WriteOutcome.done(245.0f, 1L);
        RuntimeException throwRt;
        DriverException throwDe;

        public void connect() {}

        public List<TagDescriptor> describe() { return List.of(); }

        public Mode mode() { return Mode.POLL; }

        public WriteOutcome write(CommandWrite c) throws DriverException {
            writes.add(c);
            if (throwDe != null) throw throwDe;
            if (throwRt != null) throw throwRt;
            return next;
        }

        public void heartbeat(long n) { heartbeats.add(n); }

        public DriverHealth health() { return new DriverHealth(true, null, 0, "1"); }

        public void close() {}
    }

    final AtomicLong clock = new AtomicLong(1_798_685_000_000L);
    final List<Pub> pubs = new ArrayList<>();
    final FakeDriver drv = new FakeDriver();
    CollectorDriver current = drv;
    final WriteProxy proxy = new WriteProxy(Set.of("PLC-07"), id -> current, (t, p, r) -> pubs.add(new Pub(t, p)), clock::get);

    byte[] write(String writeId, double value, long deadline) {
        return Json.write(new CmdWrite(writeId, writeId.split("/")[0], "PLC-07", 41237, 1201, value, "Float", 2000, deadline));
    }

    CmdWriteResult lastResult() {
        Pub p = pubs.get(pubs.size() - 1);
        assertEquals("local/v1/cmd/result/PLC-07", p.topic());
        return Json.read(p.payload(), CmdWriteResult.class);
    }

    @Test
    void writeGoesToDriverAndResultIsPublished() {
        assertEquals("PLC-07", proxy.writeDevice("local/v1/cmd/write/PLC-07"));
        assertNull(proxy.writeDevice("local/v1/cmd/write/PLC-08"), "대행 장치가 아니면 받지 않는다");
        CmdWriteResult r = proxy.onWrite("PLC-07", write("c1/1", 245.0, clock.get() + 14_000));
        assertEquals(CmdWriteResult.DONE, r.outcome());
        assertEquals(1, drv.writes.size());
        CommandWrite c = drv.writes.get(0);
        assertEquals(41237, c.cmdSeq());
        assertEquals(1201, c.commandCode());
        assertEquals(245.0, ((Number) c.value()).doubleValue());
        CmdWriteResult got = lastResult();
        assertEquals("c1/1", got.writeId());
        assertEquals("c1", got.commandId());
        assertEquals(245.0, ((Number) got.result()).doubleValue(), 1e-6);
    }

    @Test
    void sameWriteIdIsNotWrittenTwice() { // S3-29
        proxy.onWrite("PLC-07", write("c2/1", 245.0, clock.get() + 14_000));
        drv.next = WriteOutcome.nak("3"); // 다시 쓰면 결과가 달라진다
        CmdWriteResult again = proxy.onWrite("PLC-07", write("c2/1", 245.0, clock.get() + 14_000));
        assertEquals(1, drv.writes.size(), "PLC 재실행 0");
        assertEquals(CmdWriteResult.DONE, again.outcome(), "직전 결과 회신");
        assertEquals(2, pubs.size());
        assertEquals(1, proxy.replayed.get());
        // 다른 writeId는 쓴다
        assertEquals(CmdWriteResult.NAK, proxy.onWrite("PLC-07", write("c3/1", 245.0, clock.get() + 14_000)).outcome());
        assertEquals("3", lastResult().plcReason());
        assertEquals(2, drv.writes.size());
    }

    @Test
    void failuresMapToTimeoutOrNakWithoutJudging() {
        current = null;
        assertEquals("NOT_CONNECTED", proxy.onWrite("PLC-07", write("d1/1", 245.0, clock.get() + 14_000)).plcReason());
        current = drv;
        assertEquals("DEADLINE_PASSED", proxy.onWrite("PLC-07", write("d2/1", 245.0, clock.get() - 1)).plcReason());
        assertEquals(0, drv.writes.size(), "기한이 지난 지시는 쓰지 않는다");
        drv.throwDe = new DriverException("cmd-link", "refused");
        CmdWriteResult r = proxy.onWrite("PLC-07", write("d3/1", 245.0, clock.get() + 14_000));
        assertEquals(CmdWriteResult.TIMEOUT, r.outcome());
        assertEquals("cmd-link", r.plcReason());
        drv.throwDe = null;
        drv.throwRt = new UnsupportedOperationException();
        assertEquals(CmdWriteResult.NAK, proxy.onWrite("PLC-07", write("d4/1", 245.0, clock.get() + 14_000)).outcome());
        drv.throwRt = new IllegalStateException("bug");
        assertEquals("DRIVER_ERROR", proxy.onWrite("PLC-07", write("d5/1", 245.0, clock.get() + 14_000)).plcReason());
        // 장치 ID가 토픽과 다르면 쓰지 않는다
        int before = drv.writes.size();
        byte[] other = Json.write(new CmdWrite("d6/1", "d6", "PLC-99", 1, 1201, 245.0, "Float", 2000, clock.get() + 14_000));
        assertEquals("DEVICE_MISMATCH", proxy.onWrite("PLC-07", other).plcReason());
        assertEquals(before, drv.writes.size());
        assertNull(proxy.onWrite("PLC-07", "{not json".getBytes()));
    }

    @Test
    void heartbeatRunsOnlyWhileAliveIsFresh() { // S3-27
        proxy.heartbeat("PLC-07");
        assertTrue(drv.heartbeats.isEmpty(), "생존 신호를 받기 전에는 HB_EDGE를 올리지 않는다");
        proxy.onAlive(new byte[0]);
        for (int i = 0; i < 3; i++) {
            clock.addAndGet(1000);
            proxy.heartbeat("PLC-07");
        }
        assertEquals(List.of(1L, 2L, 3L), drv.heartbeats);
        assertTrue(proxy.beating("PLC-07"));
        clock.addAndGet(1); // 마지막 생존 신호 뒤 3001ms
        proxy.heartbeat("PLC-07");
        assertEquals(3, drv.heartbeats.size(), "3초 넘게 못 받으면 멈춘다");
        assertFalse(proxy.beating("PLC-07"));
        clock.addAndGet(5000);
        proxy.heartbeat("PLC-07");
        assertEquals(3, drv.heartbeats.size());
        proxy.onAlive(new byte[0]); // C04 복귀
        proxy.heartbeat("PLC-07");
        assertEquals(4, drv.heartbeats.size());
    }
}
