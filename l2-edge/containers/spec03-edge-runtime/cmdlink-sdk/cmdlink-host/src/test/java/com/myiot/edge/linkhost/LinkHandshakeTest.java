package com.myiot.edge.linkhost;

import static org.junit.jupiter.api.Assertions.*;

import com.myiot.edge.cmdlink.CommandField;
import com.myiot.edge.cmdlink.CommandLink;
import com.myiot.edge.cmdlink.LinkException;
import com.myiot.edge.cmdlink.LinkHealth;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/** 핸드셰이크 결과가 뒤바뀌지 않는다 (점검 A-05): 묵은 ACK·NAK·DONE, CMD_REQ 내림 실패. */
class LinkHandshakeTest {
    private static final LinkHandshake.Timing T = new LinkHandshake.Timing(2000, 5000, 50);

    /** 손으로 조작하는 명령 영역. onWrite로 PLC 반응을 흉내 낸다. */
    private static class Area implements CommandLink {
        final Map<CommandField, Object> v = new EnumMap<>(CommandField.class);
        final List<String> writes = new ArrayList<>();
        /** REQ=0에 ACK·NAK·DONE을 내리는가 (정상 PLC). */
        boolean clearsOnRelease = true;
        /** REQ=1을 쓴 뒤의 CMD_REQ=0 쓰기가 예외를 낸다. */
        boolean failRelease;
        boolean requested;

        Area() {
            for (CommandField f : CommandField.values()) {
                v.put(f, switch (f.type()) {
                    case UINT16 -> 0;
                    case REAL -> 0f;
                    case BOOL -> false;
                });
            }
        }

        @Override
        public void connect() { }

        @Override
        public void write(CommandField f, Object value) throws LinkException {
            if (f == CommandField.CMD_REQ && Boolean.FALSE.equals(value) && requested && failRelease) {
                throw new LinkException("io", "connection lost while releasing CMD_REQ");
            }
            writes.add(f.name() + "=" + value);
            v.put(f, value);
            if (f == CommandField.CMD_REQ) {
                if (Boolean.TRUE.equals(value)) {
                    requested = true;
                    // PLC가 바로 실행한다
                    v.put(CommandField.CMD_ACK, true);
                    v.put(CommandField.CMD_DONE, true);
                    v.put(CommandField.CMD_RESULT, v.get(CommandField.CMD_VALUE));
                } else if (clearsOnRelease) {
                    v.put(CommandField.CMD_ACK, false);
                    v.put(CommandField.CMD_NAK, false);
                    v.put(CommandField.CMD_DONE, false);
                }
            }
        }

        @Override
        public Object read(CommandField f) {
            return v.get(f);
        }

        @Override
        public Object readTag(String tag) {
            return 0.0;
        }

        @Override
        public LinkHealth health() {
            return null;
        }

        @Override
        public void close() { }
    }

    @Test
    void staleDoneThatDoesNotClearAbortsWithoutWriting() throws Exception {
        Area plc = new Area();
        plc.clearsOnRelease = false;
        // 앞 요청의 DONE·RESULT가 남아 있다
        plc.v.put(CommandField.CMD_ACK, true);
        plc.v.put(CommandField.CMD_DONE, true);
        plc.v.put(CommandField.CMD_RESULT, 111f);
        AtomicLong clock = new AtomicLong(1_000_000);
        LinkHandshake.Result r = LinkHandshake.run(plc, 7, 1201, 250f, T, clock::get, clock::addAndGet);
        assertEquals(LinkHandshake.Kind.TIMEOUT, r.kind(), "묵은 DONE을 새 요청의 결과로 읽지 않는다");
        assertNull(r.result());
        assertEquals(List.of("CMD_REQ=false"), plc.writes, "SEQ·CODE·VALUE·REQ=1을 쓰지 않는다 (PLC 미실행 확정)");
        assertFalse(plc.requested);
        assertTrue(clock.get() - 1_000_000 >= T.ackTimeoutMs(), "정리 시간(ackTimeout)만큼 기다린다");
        assertTrue(clock.get() - 1_000_000 < T.ackTimeoutMs() + 2 * T.pollMs());
    }

    @Test
    void staleNakThatDoesNotClearAbortsToo() throws Exception {
        Area plc = new Area();
        plc.clearsOnRelease = false;
        plc.v.put(CommandField.CMD_NAK, true);
        plc.v.put(CommandField.CMD_REASON, 3);
        AtomicLong clock = new AtomicLong(0);
        LinkHandshake.Result r = LinkHandshake.run(plc, 8, 1201, 250f, T, clock::get, clock::addAndGet);
        assertEquals(LinkHandshake.Kind.TIMEOUT, r.kind(), "묵은 NAK를 새 요청의 거부로 읽지 않는다");
        assertEquals(List.of("CMD_REQ=false"), plc.writes);
    }

    @Test
    void flagsThatClearInTimeLetTheRequestProceed() throws Exception {
        Area plc = new Area();
        plc.v.put(CommandField.CMD_ACK, true);
        plc.v.put(CommandField.CMD_DONE, true);
        AtomicLong clock = new AtomicLong(0);
        LinkHandshake.Result r = LinkHandshake.run(plc, 9, 1201, 250f, T, clock::get, clock::addAndGet);
        assertEquals(LinkHandshake.Kind.DONE, r.kind());
        assertEquals(250f, r.result());
        assertEquals(List.of("CMD_REQ=false", "CMD_SEQ=9", "CMD_CODE=1201", "CMD_VALUE=250.0", "CMD_REQ=true", "CMD_REQ=false"), plc.writes);
    }

    @Test
    void releaseFailureDoesNotReplaceDone() throws Exception {
        Area plc = new Area();
        plc.failRelease = true;
        AtomicLong clock = new AtomicLong(0);
        LinkHandshake.Result r = assertDoesNotThrow(() -> LinkHandshake.run(plc, 10, 1201, 260f, T, clock::get, clock::addAndGet),
                "PLC가 실행(DONE)한 명령을 CMD_REQ 내림 실패 때문에 E_PLC_TIMEOUT으로 보고하지 않는다");
        assertEquals(LinkHandshake.Kind.DONE, r.kind());
        assertEquals(260f, r.result());
    }

    @Test
    void releaseFailureDoesNotHideTheOriginalError() {
        Area plc = new Area() {
            @Override
            public Object read(CommandField f) {
                if (requested && f == CommandField.CMD_NAK) throw new IllegalStateException("read failed");
                return super.read(f);
            }
        };
        plc.failRelease = true;
        AtomicLong clock = new AtomicLong(0);
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> LinkHandshake.run(plc, 11, 1201, 260f, T, clock::get, clock::addAndGet));
        assertEquals("read failed", e.getMessage());
        assertEquals(1, e.getSuppressed().length);
        assertInstanceOf(LinkException.class, e.getSuppressed()[0]);
    }
}
