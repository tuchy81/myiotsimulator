package com.myiot.edge.driver.cmdarea;

import com.myiot.edge.spi.CommandWrite;
import com.myiot.edge.spi.DriverException;
import com.myiot.edge.spi.WriteOutcome;
import java.util.function.Supplier;

/**
 * 쓰기 권한 드라이버의 공통 부분 (B05 (6)): 명령 영역 연결을 수집 연결과 따로 두고(C04 내장 경로와 같은 구조),
 * write()는 핸드셰이크 1회, heartbeat()는 HB_EDGE 쓰기다. 연결이 끊기면 다음 호출 때 다시 붙는다.
 */
public final class CommandAreaDriver implements AutoCloseable {
    private final Supplier<CmdLink> connector;
    private CmdLink link;

    /** connector: 연결된 CmdLink를 만든다 (실패하면 RuntimeException 또는 DriverException을 감싼 예외). */
    public CommandAreaDriver(Supplier<CmdLink> connector) {
        this.connector = connector;
    }

    private CmdLink link() throws DriverException {
        if (link == null) {
            try {
                link = connector.get();
            } catch (RuntimeException e) {
                Throwable c = e.getCause() != null ? e.getCause() : e;
                if (c instanceof DriverException de) throw de;
                throw new DriverException("cmd-link", "command link connect failed: " + c.getMessage(), c);
            }
        }
        return link;
    }

    private void drop() {
        if (link != null) link.close();
        link = null;
    }

    public synchronized WriteOutcome write(CommandWrite cmd) throws DriverException {
        if (!(cmd.value() instanceof Number n)) return WriteOutcome.nak("VALUE_NOT_NUMBER");
        long now = System.currentTimeMillis();
        long done = cmd.deadlineTs() > 0 ? Math.max(500, cmd.deadlineTs() - now - cmd.ackTimeoutMs()) : 10_000;
        try {
            Handshake.Result r = Handshake.run(link(), (int) (cmd.cmdSeq() & 0xFFFF), cmd.commandCode(), n.floatValue(),
                    cmd.ackTimeoutMs() > 0 ? cmd.ackTimeoutMs() : 2000, done, System::currentTimeMillis, Thread::sleep);
            return switch (r.kind()) {
                case DONE -> WriteOutcome.done(r.result(), r.plcTs());
                case NAK -> new WriteOutcome("NAK", String.valueOf(r.reason()), null, r.plcTs());
                case TIMEOUT -> WriteOutcome.timeout();
            };
        } catch (DriverException e) {
            drop();
            throw e;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new DriverException("interrupted", "write interrupted");
        } catch (Exception e) {
            drop();
            throw new DriverException("cmd-link", "command area I/O failed: " + e.getMessage(), e);
        }
    }

    public synchronized void heartbeat(long counter) throws DriverException {
        try {
            link().writeU16(CmdField.HB_EDGE, (int) (counter & 0xFFFF));
        } catch (DriverException e) {
            drop();
            throw e;
        } catch (Exception e) {
            drop();
            throw new DriverException("cmd-link", "HB_EDGE write failed: " + e.getMessage(), e);
        }
    }

    @Override
    public synchronized void close() {
        drop();
    }
}
