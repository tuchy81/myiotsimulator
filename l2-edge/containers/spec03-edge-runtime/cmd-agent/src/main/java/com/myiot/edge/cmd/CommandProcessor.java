package com.myiot.edge.cmd;

import com.myiot.contracts.CommandArea;
import com.myiot.contracts.edgeconfig.EdgeConfig;
import com.myiot.contracts.jws.CommandJws;
import com.myiot.contracts.payload.CmdStage;
import com.myiot.contracts.payload.CommandClaims;
import com.myiot.contracts.payload.ReasonCodes;
import com.myiot.edge.cmd.G4Verifier.Verdict;
import com.myiot.edge.cmdlink.CommandLink;
import com.myiot.edge.cmdlink.LinkException;
import com.myiot.edge.common.ConnectorFiles;
import com.myiot.edge.linkhost.LinkHandshake;
import com.myiot.edge.linkhost.Readback;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 명령 처리 (스펙 03 §8.2, B16-4): RECEIVED → G4 1–6 → (장치별 직렬) G4-7 사전조건 → 프로토콜 중립 핸드셰이크 → EXECUTED → 재읽기 → VERIFIED.
 * PLC 필드 I/O는 장치의 명령 링크({@link CommandLink})가 하고, 순서·시간 초과·판정은 여기서 한다 (INTERFACES-v2.3 §4).
 * 한 장치에는 한 번에 한 명령만 실행한다. 겹치면 뒤 명령은 장치별 실행기에서 기다리고, 기다리다 TTL이 지나면 EXPIRED다.
 * <ul>
 *   <li>NAK → REJECTED(E_PLC_REJECT, plcReason = CMD_REASON)</li>
 *   <li>ACK·NAK·DONE 시간 초과 → REJECTED(E_PLC_TIMEOUT)</li>
 *   <li>{@link LinkException}(통신 오류) → REJECTED(E_PLC_TIMEOUT), 연결을 버리고 다음 하트비트 때 다시 붙는다</li>
 *   <li>CMD_RESULT 또는 재읽은 태그가 목표 ± 허용오차 밖 → REJECTED(E_READBACK)</li>
 * </ul>
 */
public final class CommandProcessor {
    private static final Logger log = LoggerFactory.getLogger(CommandProcessor.class);

    /**
     * cmd/ack 페이로드 (스펙 00 §5.5) + plcReason. plcReason은 E_PLC_REJECT일 때 PLC의 CMD_REASON이다
     * (스펙 03 §8.2-3 "사유 코드 포함". 계약의 CmdAck에 없는 필드라 여기 둔다).
     */
    public record Ack(String commandId, CmdStage stage, String reasonCode, Object readbackValue,
                      Long edgeTs, Long plcTs, String agentVersion, Integer plcReason) {}

    /** handshake: 기본 시간 (장치 command.params.ackTimeoutMs·doneTimeoutMs가 덮어쓴다). */
    public record Timing(LinkHandshake.Timing handshake, long readbackTimeoutMs, long readbackPollMs) {
        public static final Timing DEFAULT = new Timing(LinkHandshake.Timing.DEFAULT, 2000, 200);
    }

    /** 장치 → 연결된 명령 링크. */
    @FunctionalInterface
    public interface Links {
        /** 연결된 링크. 연결이 없으면 null. */
        CommandLink connected(String deviceId);

        /** 명령 중 통신 오류: 연결을 버린다. */
        default void failed(String deviceId, Exception e) { }
    }

    /** 마지막 ACK (상태 파일 cmd.last, B14 (8)). */
    public record Last(String commandId, String stage, String reasonCode, long ts) {}

    private final G4Verifier verifier;
    private final History history;
    private final Links links;
    private final Consumer<Ack> ackSink;
    private final Function<String, Executor> executors;
    private final LongSupplier clock;
    private final LinkHandshake.Sleeper sleeper;
    private final Timing timing;
    private final LatestValues latest;
    private final Map<String, Executor> byDevice = new ConcurrentHashMap<>();
    private volatile Last last;
    final AtomicLong received = new AtomicLong();
    final AtomicLong rejected = new AtomicLong();
    final AtomicLong verified = new AtomicLong();

    public CommandProcessor(G4Verifier verifier, History history, Links links, Consumer<Ack> ackSink,
                            Function<String, Executor> executors, LongSupplier clock, LinkHandshake.Sleeper sleeper, Timing timing) {
        this(verifier, history, links, ackSink, executors, clock, sleeper, timing, new LatestValues());
    }

    /**
     * @param links deviceId → 연결된 명령 링크
     * @param executors deviceId → 그 장치 전용 직렬 실행기
     * @param latest 로컬 버스 local/v1/raw/{deviceId}의 최근 수집값 (사전조건, B16-4)
     */
    public CommandProcessor(G4Verifier verifier, History history, Links links, Consumer<Ack> ackSink,
                            Function<String, Executor> executors, LongSupplier clock, LinkHandshake.Sleeper sleeper, Timing timing,
                            LatestValues latest) {
        this.verifier = verifier;
        this.history = history;
        this.links = links;
        this.ackSink = ackSink;
        this.executors = executors;
        this.clock = clock;
        this.sleeper = sleeper;
        this.timing = timing;
        this.latest = latest;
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

    private void execute(Verdict v) throws InterruptedException {
        CommandClaims c = v.claims();
        String id = c.commandId();
        String deviceId = v.device().deviceId();
        if (clock.getAsLong() >= c.expiresAt()) { // 앞 명령을 기다리다 TTL이 지났다
            history.update(id, CmdStage.EXPIRED.name(), ReasonCodes.E_EXPIRED, clock.getAsLong());
            ack(id, CmdStage.EXPIRED, ReasonCodes.E_EXPIRED, null, null, null);
            log.warn("command {} expired while waiting", id);
            return;
        }
        float value = ((Number) c.value()).floatValue();
        CommandLink plc = links.connected(deviceId);
        if (plc == null) {
            reject(id, ReasonCodes.E_PLC_TIMEOUT, "command link of " + deviceId + " (" + v.device().command().link() + ") not connected", true);
            return;
        }
        // 7. precondition: 로컬 버스 최근 수집값 (B16-4). 없거나 오래됐으면 링크로 직접 읽는다
        String pre = G4Verifier.precondition(v, tagReader(v.device(), plc));
        if (pre != null) {
            reject(id, ReasonCodes.E_PRECONDITION, pre, true);
            return;
        }
        LinkHandshake.Timing ht = timing.handshake().with(v.device().command().params());
        LinkHandshake.Result r;
        try {
            r = LinkHandshake.run(plc, CommandArea.seqOf(id), c.target().commandCode(), value, ht, clock, sleeper);
        } catch (LinkException e) {
            links.failed(deviceId, e);
            reject(id, ReasonCodes.E_PLC_TIMEOUT, "command link error: " + e.reason() + " " + e.getMessage(), true);
            return;
        }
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

    /** 사전조건 현재값: local/v1/raw/{deviceId} 최근값(수집 주기 × 2 이내) → 없으면 명령 링크 readTag. */
    private G4Verifier.TagReader tagReader(EdgeConfig.Device dev, CommandLink plc) {
        long maxAge = 2L * ConnectorFiles.scanIntervalMs(dev);
        return tag -> {
            try {
                return latest.read(dev.deviceId(), tag.tag(), clock.getAsLong(), maxAge);
            } catch (IllegalStateException fromBus) {
                return LinkHandshake.number(tag.tag(), plc.readTag(tag.tag()));
            }
        };
    }

    /** 재읽기: CMD_RESULT와 다시 읽은 대상 태그가 모두 목표값 ± 허용오차 안이면 VERIFIED, 아니면 E_READBACK. */
    private void readback(Verdict v, CommandLink plc, float target, Float plcResult, long plcTs) throws InterruptedException {
        String id = v.claims().commandId();
        double tol = tolerance(v, target);
        Readback.Verdict rb = Readback.judge(plc, v.targetTag().tag(), target, tol, plcResult, timing.readbackTimeoutMs(),
                timing.readbackPollMs(), clock, sleeper);
        if (rb.ok()) {
            verified.incrementAndGet();
            history.update(id, CmdStage.VERIFIED.name(), null, clock.getAsLong());
            ack(id, CmdStage.VERIFIED, null, rb.value(), plcTs, null);
            log.info("command {} verified: {} = {}", id, v.targetTag().tag(), rb.value());
            return;
        }
        rejected.incrementAndGet();
        history.update(id, CmdStage.REJECTED.name(), ReasonCodes.E_READBACK, clock.getAsLong());
        log.warn("command {} readback mismatch: {} is {} (target {} ± {}) {}", id, rb.resultMismatch() ? "CMD_RESULT" : v.targetTag().tag(),
                rb.value(), target, tol, rb.error() == null ? "" : rb.error());
        ack(id, CmdStage.REJECTED, ReasonCodes.E_READBACK, rb.value(), plcTs, null);
    }

    /** 허용오차: precondition.tolerance → command.params.readbackTolerance → 목표값의 0.1% (최소 0.001). */
    static double tolerance(Verdict v, float target) {
        CommandClaims.Precondition p = v.claims().precondition();
        if (p != null && p.tolerance() != null) return Math.abs(p.tolerance());
        Map<String, Object> params = v.device().command().params();
        if (params != null && params.get("readbackTolerance") instanceof Number n) return Math.abs(n.doubleValue());
        return Readback.defaultTolerance(target);
    }

    private void reject(String id, String reason, String detail, boolean record) {
        rejected.incrementAndGet();
        if (record) history.update(id, CmdStage.REJECTED.name(), reason, clock.getAsLong());
        log.warn("command {} rejected: {} ({})", id, reason, detail);
        ack(id, CmdStage.REJECTED, reason, null, null, null);
    }

    public Last last() {
        return last;
    }

    private void ack(String id, CmdStage stage, String reason, Object readback, Long plcTs, Integer plcReason) {
        last = new Last(id, stage.name(), reason, clock.getAsLong());
        ackSink.accept(new Ack(id, stage, reason, readback, clock.getAsLong(), plcTs, CmdVersion.VERSION, plcReason));
    }
}
