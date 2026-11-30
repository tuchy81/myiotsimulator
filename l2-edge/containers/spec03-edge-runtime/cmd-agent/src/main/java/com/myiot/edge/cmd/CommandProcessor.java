package com.myiot.edge.cmd;

import com.myiot.contracts.CommandArea;
import com.myiot.contracts.Json;
import com.myiot.contracts.Topics;
import com.myiot.contracts.jws.CommandJws;
import com.myiot.contracts.payload.CmdStage;
import com.myiot.contracts.payload.CommandClaims;
import com.myiot.contracts.payload.ReasonCodes;
import com.myiot.edge.cmd.G4Verifier.Verdict;
import com.myiot.edge.cmd.plc.Handshake;
import com.myiot.edge.cmd.plc.PlcLink;
import com.myiot.edge.common.EdgeVersion;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 명령 처리 (스펙 03 §8.2): RECEIVED → G4 → PLC 핸드셰이크 → EXECUTED → 재읽기 → VERIFIED.
 * 한 장치에는 한 번에 한 명령만 실행한다. 겹치면 뒤 명령은 장치별 실행기에서 기다리고, 기다리다 TTL이 지나면 EXPIRED다.
 */
public final class CommandProcessor {
    private static final Logger log = LoggerFactory.getLogger(CommandProcessor.class);

    /**
     * cmd/ack 페이로드 (스펙 00 §5.5) + plcReason. plcReason은 E_PLC_REJECT일 때 PLC의 CMD_REASON이다
     * (스펙 03 §8.2-3 "사유 코드 포함". 계약의 CmdAck에 없는 필드라 여기 둔다).
     */
    public record Ack(String commandId, CmdStage stage, String reasonCode, Object readbackValue,
                      Long edgeTs, Long plcTs, String agentVersion, Integer plcReason) {}

    public record Timing(Handshake.Timing handshake, long readbackTimeoutMs, long readbackPollMs) {
        public static final Timing DEFAULT = new Timing(Handshake.Timing.DEFAULT, 2000, 200);
    }

    private final G4Verifier verifier;
    private final History history;
    private final Function<String, PlcLink> links;
    private final Consumer<Ack> ackSink;
    private final BiConsumer<String, byte[]> localPublish;
    private final Function<String, Executor> executors;
    private final LongSupplier clock;
    private final Handshake.Sleeper sleeper;
    private final Timing timing;
    private final Map<String, Executor> byDevice = new ConcurrentHashMap<>();
    final AtomicLong received = new AtomicLong();
    final AtomicLong rejected = new AtomicLong();
    final AtomicLong verified = new AtomicLong();

    /**
     * @param links deviceId → 연결된 PlcLink (연결이 없으면 null)
     * @param localPublish 상용 SW가 쓰기를 대행하는 장치용: local/v1/cmd/write/{deviceId} 발행
     * @param executors deviceId → 그 장치 전용 직렬 실행기
     */
    public CommandProcessor(G4Verifier verifier, History history, Function<String, PlcLink> links, Consumer<Ack> ackSink,
                            BiConsumer<String, byte[]> localPublish, Function<String, Executor> executors,
                            LongSupplier clock, Handshake.Sleeper sleeper, Timing timing) {
        this.verifier = verifier;
        this.history = history;
        this.links = links;
        this.ackSink = ackSink;
        this.localPublish = localPublish;
        this.executors = executors;
        this.clock = clock;
        this.sleeper = sleeper;
        this.timing = timing;
    }

    /** local/v1/cmd/req 수신. */
    public void onRequest(String jws) {
        received.incrementAndGet();
        long now = clock.getAsLong();
        // 수신 즉시 RECEIVED. 서명을 보기 전이라 commandId는 검증되지 않은 값이다
        String unverifiedId = null;
        Object claims = CommandJws.decodeUnverified(jws == null ? "" : jws).get("claims");
        if (claims instanceof Map<?, ?> m && m.get("commandId") != null) unverifiedId = String.valueOf(m.get("commandId"));
        if (unverifiedId == null) {
            rejected.incrementAndGet();
            log.warn("dropping command without readable commandId (E_SIG)");
            return;
        }
        ack(unverifiedId, CmdStage.RECEIVED, null, null, null, null);

        Verdict v = verifier.verify(jws, now);
        String id = v.claims() != null && v.claims().commandId() != null ? v.claims().commandId() : unverifiedId;
        if (!v.ok()) {
            reject(id, v.reason(), v.detail(), !ReasonCodes.E_DUP.equals(v.reason()) && !ReasonCodes.E_SIG.equals(v.reason()));
            return;
        }
        String deviceId = v.device().deviceId();
        byDevice.computeIfAbsent(deviceId, executors).execute(() -> {
            try {
                execute(v);
            } catch (Exception e) {
                log.error("command {} failed: {}", id, e.toString());
                reject(id, ReasonCodes.E_PLC_TIMEOUT, e.toString(), true);
            }
        });
    }

    private void execute(Verdict v) throws Exception {
        CommandClaims c = v.claims();
        String id = c.commandId();
        if (clock.getAsLong() >= c.expiresAt()) { // 앞 명령을 기다리다 TTL이 지났다
            history.update(id, CmdStage.EXPIRED.name(), ReasonCodes.E_EXPIRED, clock.getAsLong());
            ack(id, CmdStage.EXPIRED, ReasonCodes.E_EXPIRED, null, null, null);
            log.warn("command {} expired while waiting", id);
            return;
        }
        float value = ((Number) c.value()).floatValue();
        if ("vendor".equals(v.device().connector())) { // 상용 SW가 쓰기를 대행 (스펙 03 §8.2)
            Map<String, Object> w = new LinkedHashMap<>();
            w.put("commandId", id);
            w.put("commandCode", c.target().commandCode());
            w.put("tag", v.whitelist().tag());
            w.put("value", c.value());
            localPublish.accept(Topics.Local.cmdWrite(v.device().deviceId()), Json.write(w));
            history.update(id, CmdStage.EXECUTED.name(), null, clock.getAsLong());
            ack(id, CmdStage.EXECUTED, null, null, null, null);
            return;
        }
        PlcLink plc = links.apply(v.device().deviceId());
        if (plc == null) {
            reject(id, ReasonCodes.E_PLC_TIMEOUT, "PLC not connected", true);
            return;
        }
        // 7. precondition
        String pre = G4Verifier.precondition(v, plc);
        if (pre != null) {
            reject(id, ReasonCodes.E_PRECONDITION, pre, true);
            return;
        }
        Handshake.Result r = Handshake.run(plc, CommandArea.seqOf(id), c.target().commandCode(), value,
                timing.handshake(), clock, sleeper);
        switch (r.kind()) {
            case NAK -> {
                rejected.incrementAndGet();
                history.update(id, CmdStage.REJECTED.name(), ReasonCodes.E_PLC_REJECT + ":" + r.reason(), clock.getAsLong());
                log.warn("command {} rejected by PLC, reason {}", id, r.reason());
                ack(id, CmdStage.REJECTED, ReasonCodes.E_PLC_REJECT, null, r.plcTs(), r.reason());
            }
            case TIMEOUT -> reject(id, ReasonCodes.E_PLC_TIMEOUT, "no ACK/NAK/DONE from PLC", true);
            case DONE -> {
                history.update(id, CmdStage.EXECUTED.name(), null, clock.getAsLong());
                ack(id, CmdStage.EXECUTED, null, r.result(), r.plcTs(), null);
                readback(v, plc, value, r.result(), r.plcTs());
            }
        }
    }

    /**
     * 재읽기: PLC가 돌려준 CMD_RESULT(적용 후 값)와 다시 읽은 대상 태그가 모두 목표값 ± 허용오차 안이면 VERIFIED, 아니면 E_READBACK.
     */
    private void readback(Verdict v, PlcLink plc, float target, Float plcResult, long plcTs) throws Exception {
        String id = v.claims().commandId();
        double tol = tolerance(v, target);
        if (plcResult != null && Math.abs(plcResult - target) > tol) {
            rejected.incrementAndGet();
            history.update(id, CmdStage.REJECTED.name(), ReasonCodes.E_READBACK, clock.getAsLong());
            log.warn("command {} readback mismatch: CMD_RESULT is {} (target {} ± {})", id, plcResult, target, tol);
            ack(id, CmdStage.REJECTED, ReasonCodes.E_READBACK, plcResult, plcTs, null);
            return;
        }
        long deadline = clock.getAsLong() + timing.readbackTimeoutMs();
        Double cur = null;
        String err = null;
        while (true) {
            try {
                cur = plc.readTag(v.targetTag());
                if (Math.abs(cur - target) <= tol) {
                    verified.incrementAndGet();
                    history.update(id, CmdStage.VERIFIED.name(), null, clock.getAsLong());
                    ack(id, CmdStage.VERIFIED, null, cur, plcTs, null);
                    log.info("command {} verified: {} = {}", id, v.targetTag().tag(), cur);
                    return;
                }
            } catch (Exception e) {
                err = e.getMessage();
            }
            if (clock.getAsLong() >= deadline) break;
            sleeper.sleep(timing.readbackPollMs());
        }
        rejected.incrementAndGet();
        history.update(id, CmdStage.REJECTED.name(), ReasonCodes.E_READBACK, clock.getAsLong());
        log.warn("command {} readback mismatch: {} is {} (target {} ± {}) {}", id, v.targetTag().tag(), cur, target, tol, err == null ? "" : err);
        ack(id, CmdStage.REJECTED, ReasonCodes.E_READBACK, cur, plcTs, null);
    }

    /** 허용오차: precondition.tolerance → command.options.readbackTolerance → 목표값의 0.1% (최소 0.001). */
    static double tolerance(Verdict v, float target) {
        CommandClaims.Precondition p = v.claims().precondition();
        if (p != null && p.tolerance() != null) return Math.abs(p.tolerance());
        Map<String, Object> opt = v.device().command().options();
        if (opt != null && opt.get("readbackTolerance") instanceof Number n) return Math.abs(n.doubleValue());
        return Math.max(0.001, Math.abs(target) * 0.001);
    }

    private void reject(String id, String reason, String detail, boolean record) {
        rejected.incrementAndGet();
        if (record) history.update(id, CmdStage.REJECTED.name(), reason, clock.getAsLong());
        log.warn("command {} rejected: {} ({})", id, reason, detail);
        ack(id, CmdStage.REJECTED, reason, null, null, null);
    }

    private void ack(String id, CmdStage stage, String reason, Object readback, Long plcTs, Integer plcReason) {
        ackSink.accept(new Ack(id, stage, reason, readback, clock.getAsLong(), plcTs, EdgeVersion.VERSION, plcReason));
    }
}
