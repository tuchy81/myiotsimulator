package com.myiot.edge.collector.host;

import com.myiot.contracts.Json;
import com.myiot.contracts.Topics;
import com.myiot.contracts.payload.CmdAlive;
import com.myiot.contracts.payload.CmdWrite;
import com.myiot.contracts.payload.CmdWriteResult;
import com.myiot.edge.spi.CollectorDriver;
import com.myiot.edge.spi.CommandWrite;
import com.myiot.edge.spi.DriverException;
import com.myiot.edge.spi.WriteOutcome;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 쓰기 대행 (B05 (6), INTERFACES §1.4). C04가 G4를 끝낸 지시(local/v1/cmd/write/{dev})를 드라이버 write()로 넘기고
 * 결과를 local/v1/cmd/result/{dev}로 낸다. 호스트·드라이버는 아무것도 판정하지 않는다.
 * <ul>
 *   <li>같은 writeId는 PLC에 다시 쓰지 않고 직전 결과를 다시 회신한다 (장치마다 최근 {@value #CACHE}건).</li>
 *   <li>local/v1/cmd/alive를 {@link CmdAlive#STALE_MS}(3초) 넘게 못 받으면 heartbeat()(HB_EDGE) 호출을 멈춘다 → PLC가 원격 명령 불가로 전환.</li>
 *   <li>deadlineTs가 지난 지시는 쓰지 않고 TIMEOUT으로 회신한다 (C04는 이미 EXPIRED로 끝냈다).</li>
 * </ul>
 * 장치별 직렬 실행은 호출하는 쪽(장치마다 단일 스레드 실행기)이 보장한다.
 */
public final class WriteProxy {
    private static final Logger log = LoggerFactory.getLogger(WriteProxy.class);
    static final int CACHE = 64;

    private final Set<String> devices;
    private final Function<String, CollectorDriver> drivers;
    private final BusPublisher bus;
    private final LongSupplier clock;
    private final Map<String, Map<String, CmdWriteResult>> results = new ConcurrentHashMap<>();
    private final Map<String, AtomicLong> hb = new ConcurrentHashMap<>();
    private final Map<String, Boolean> beating = new ConcurrentHashMap<>();
    private volatile long lastAlive;
    final AtomicLong executed = new AtomicLong();
    final AtomicLong replayed = new AtomicLong();

    public WriteProxy(Set<String> devices, Function<String, CollectorDriver> drivers, BusPublisher bus, LongSupplier clock) {
        this.devices = Set.copyOf(devices);
        this.drivers = drivers;
        this.bus = bus;
        this.clock = clock;
    }

    public Set<String> devices() {
        return devices;
    }

    /** 로컬 버스 수신 중 cmd/write의 장치 ID. 대행 장치가 아니면 null. */
    public String writeDevice(String topic) {
        return Topics.Local.parse(topic).filter(t -> "cmd/write".equals(t.kind()) && devices.contains(t.deviceId()))
                .map(Topics.LocalTopic::deviceId).orElse(null);
    }

    public void onAlive(byte[] payload) {
        lastAlive = clock.getAsLong();
    }

    public boolean aliveFresh() {
        long a = lastAlive;
        return a > 0 && clock.getAsLong() - a <= CmdAlive.STALE_MS;
    }

    /** cmd/write 1건. 결과를 발행하고 돌려준다 (형식이 틀리면 null). */
    public CmdWriteResult onWrite(String deviceId, byte[] payload) {
        CmdWrite w;
        try {
            w = Json.read(payload, CmdWrite.class);
        } catch (RuntimeException e) {
            log.warn("{} invalid cmd/write payload: {}", deviceId, e.getMessage());
            return null;
        }
        if (w.writeId() == null || w.writeId().isBlank()) {
            log.warn("{} cmd/write without writeId ignored", deviceId);
            return null;
        }
        Map<String, CmdWriteResult> cache = results.computeIfAbsent(deviceId, k -> lru());
        CmdWriteResult prev;
        synchronized (cache) {
            prev = cache.get(w.writeId());
        }
        if (prev != null) { // 같은 writeId: PLC에 다시 쓰지 않는다 (S3-29)
            replayed.incrementAndGet();
            log.info("{} duplicate writeId {}: replaying previous result {}", deviceId, w.writeId(), prev.outcome());
            publish(deviceId, prev);
            return prev;
        }
        CmdWriteResult r = execute(deviceId, w);
        synchronized (cache) {
            cache.put(w.writeId(), r);
        }
        publish(deviceId, r);
        return r;
    }

    private CmdWriteResult execute(String deviceId, CmdWrite w) {
        if (w.deviceId() != null && !deviceId.equals(w.deviceId())) return result(w, CmdWriteResult.NAK, "DEVICE_MISMATCH", null, clock.getAsLong());
        if (w.deadlineTs() > 0 && clock.getAsLong() >= w.deadlineTs()) return result(w, CmdWriteResult.TIMEOUT, "DEADLINE_PASSED", null, null);
        CollectorDriver d = drivers.apply(deviceId);
        if (d == null) return result(w, CmdWriteResult.TIMEOUT, "NOT_CONNECTED", null, null);
        executed.incrementAndGet();
        try {
            WriteOutcome o = d.write(new CommandWrite(w.writeId(), w.commandId(), w.cmdSeq(), w.commandCode(), w.value(),
                    w.valueType(), w.ackTimeoutMs(), w.deadlineTs()));
            if (o == null) return result(w, CmdWriteResult.TIMEOUT, "NO_OUTCOME", null, null);
            String outcome = switch (o.outcome() == null ? "" : o.outcome()) {
                case CmdWriteResult.DONE -> CmdWriteResult.DONE;
                case CmdWriteResult.NAK -> CmdWriteResult.NAK;
                default -> CmdWriteResult.TIMEOUT;
            };
            log.info("{} write {} code={} value={} → {}{}", deviceId, w.writeId(), w.commandCode(), w.value(), outcome,
                    o.plcReason() == null ? "" : " reason=" + o.plcReason());
            return result(w, outcome, o.plcReason(), plain(o.result()), o.plcTs());
        } catch (DriverException e) {
            log.warn("{} write {} failed: {}", deviceId, w.writeId(), e.getMessage());
            return result(w, CmdWriteResult.TIMEOUT, e.reason(), null, null);
        } catch (UnsupportedOperationException e) {
            return result(w, CmdWriteResult.NAK, "UNSUPPORTED", null, clock.getAsLong());
        } catch (RuntimeException | LinkageError e) {
            log.warn("{} write {} driver error: {}", deviceId, w.writeId(), e.toString());
            return result(w, CmdWriteResult.TIMEOUT, "DRIVER_ERROR", null, null);
        }
    }

    /** 드라이버 쪽 클래스(드라이버 로더)의 값이 JSON에 섞이지 않게 JDK 타입으로 바꾼다. */
    private static Object plain(Object v) {
        if (v == null || v instanceof Boolean || v instanceof String) return v;
        if (v instanceof Float || v instanceof Double) return ((Number) v).doubleValue();
        if (v instanceof Number n) return n.getClass().getName().startsWith("java.") ? n : n.doubleValue();
        return String.valueOf(v);
    }

    private static CmdWriteResult result(CmdWrite w, String outcome, String reason, Object result, Long plcTs) {
        return new CmdWriteResult(w.writeId(), w.commandId(), outcome, reason, result, plcTs);
    }

    private void publish(String deviceId, CmdWriteResult r) {
        bus.publish(Topics.Local.cmdResult(deviceId), Json.write(r), false);
    }

    /** 1초마다 장치별로 부른다. C04 생존 신호가 살아 있을 때만 HB_EDGE를 올린다 (S3-27). */
    public void heartbeat(String deviceId) {
        boolean fresh = aliveFresh();
        Boolean was = beating.put(deviceId, fresh);
        if (!fresh) {
            if (Boolean.TRUE.equals(was)) log.warn("{} cmd/alive lost for more than {} ms: HB_EDGE stopped", deviceId, CmdAlive.STALE_MS);
            return;
        }
        if (!Boolean.TRUE.equals(was)) log.info("{} cmd/alive received: HB_EDGE running", deviceId);
        CollectorDriver d = drivers.apply(deviceId);
        if (d == null) return;
        long n = hb.computeIfAbsent(deviceId, k -> new AtomicLong()).incrementAndGet() & 0xFFFF;
        try {
            d.heartbeat(n);
        } catch (DriverException | RuntimeException e) {
            log.debug("{} heartbeat failed: {}", deviceId, e.toString());
        }
    }

    public boolean beating(String deviceId) {
        return Boolean.TRUE.equals(beating.get(deviceId));
    }

    private static Map<String, CmdWriteResult> lru() {
        return new LinkedHashMap<>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, CmdWriteResult> e) {
                return size() > CACHE;
            }
        };
    }
}
