package com.myiot.edge.cmd;

import com.myiot.contracts.edgeconfig.EdgeConfig;
import com.myiot.contracts.jws.CommandJws;
import com.myiot.contracts.jws.JwsException;
import com.myiot.contracts.payload.CommandClaims;
import com.myiot.contracts.payload.ReasonCodes;
import com.myiot.edge.cmd.plc.PlcLink;
import java.security.PublicKey;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * G4 검증 (스펙 03 §8.1). 순서대로 보고 하나라도 실패하면 그 사유로 끝낸다.
 * 1 서명·kid → 2 대상 → 3 만료 → 4 중복 → 5 로컬 스위치 → 6 화이트리스트 → 7 precondition.
 * 1–6은 수신할 때, 7은 PLC에 쓰기 직전에 본다 (현재값을 읽어야 하므로).
 */
public final class G4Verifier {
    /** reason이 null이면 통과. whitelist·targetTag는 통과했을 때만 채워진다. */
    public record Verdict(CommandClaims claims, String reason, String detail, EdgeConfig.Device device,
                          EdgeConfig.Whitelist whitelist, EdgeConfig.Tag targetTag) {
        public boolean ok() {
            return reason == null;
        }

        static Verdict fail(CommandClaims c, String reason, String detail) {
            return new Verdict(c, reason, detail, null, null, null);
        }
    }

    private final String site;
    private final String edgeNodeId;
    private final Supplier<Map<String, PublicKey>> keys;
    private final Map<String, EdgeConfig.Device> devices;
    private final History history;
    private final BooleanSupplier localSwitch;

    public G4Verifier(String site, String edgeNodeId, Supplier<Map<String, PublicKey>> keys,
                      Map<String, EdgeConfig.Device> devices, History history, BooleanSupplier localSwitch) {
        this.site = site;
        this.edgeNodeId = edgeNodeId;
        this.keys = keys;
        this.devices = devices;
        this.history = history;
        this.localSwitch = localSwitch;
    }

    /** 검사 1–6. */
    public Verdict verify(String jws, long nowMs) {
        // 1. 서명과 kid
        CommandClaims c;
        try {
            c = CommandJws.verifySignature(jws, keys.get());
        } catch (JwsException e) {
            return Verdict.fail(null, ReasonCodes.E_SIG, e.getMessage());
        }
        if (c.commandId() == null || c.commandId().isBlank()) return Verdict.fail(c, ReasonCodes.E_SIG, "commandId missing");
        // 2. 대상: site, edgeNodeId, deviceId가 자기 것인가
        CommandClaims.Target t = c.target();
        if (t == null || !site.equals(t.site()) || !edgeNodeId.equals(t.edgeNodeId())) {
            return Verdict.fail(c, ReasonCodes.E_TARGET, "target is not " + site + "/" + edgeNodeId);
        }
        EdgeConfig.Device dev = t.deviceId() == null ? null : devices.get(t.deviceId());
        if (dev == null) return Verdict.fail(c, ReasonCodes.E_TARGET, "unknown device " + t.deviceId());
        // 3. 만료 (엣지 시계 기준)
        if (nowMs >= c.expiresAt()) return Verdict.fail(c, ReasonCodes.E_EXPIRED, "expired at " + c.expiresAt());
        // 4. 중복: 24시간 안에 처리한 commandId
        try {
            if (history.seen(c.commandId())) return Verdict.fail(c, ReasonCodes.E_DUP, "commandId already processed");
            history.remember(c.commandId(), nowMs, t.deviceId(), t.commandCode(), c.value());
        } catch (Exception e) {
            return Verdict.fail(c, ReasonCodes.E_DUP, "history unavailable: " + e.getMessage()); // 중복 여부를 모르면 실행하지 않는다
        }
        // 5. 로컬 명령 스위치
        if (!localSwitch.getAsBoolean()) return Verdict.fail(c, ReasonCodes.E_LOCAL_DISABLED, "local command switch is off");
        // 6. 화이트리스트: commandCode, 대상 태그, 값 범위
        EdgeConfig.Whitelist wl = null;
        if (dev.command() != null && dev.command().whitelist() != null && t.commandCode() != null) {
            for (EdgeConfig.Whitelist w : dev.command().whitelist()) {
                if (t.commandCode().equals(w.commandCode()) && (t.tag() == null || t.tag().equals(w.tag()))) wl = w;
            }
        }
        if (wl == null) return Verdict.fail(c, ReasonCodes.E_WHITELIST, "commandCode " + t.commandCode() + " not whitelisted for " + t.tag());
        if (!(c.value() instanceof Number n)) return Verdict.fail(c, ReasonCodes.E_WHITELIST, "value must be a number");
        double v = n.doubleValue();
        if (Double.isNaN(v) || (wl.min() != null && v < wl.min()) || (wl.max() != null && v > wl.max())) {
            return Verdict.fail(c, ReasonCodes.E_WHITELIST, "value " + v + " outside " + wl.min() + ".." + wl.max());
        }
        EdgeConfig.Tag tag = tag(dev, wl.tag());
        if (tag == null) return Verdict.fail(c, ReasonCodes.E_WHITELIST, "whitelist tag " + wl.tag() + " is not a device tag");
        return new Verdict(c, null, null, dev, wl, tag);
    }

    /** 태그 현재값 읽기 (내장 경로는 PlcLink, 쓰기 대행 경로는 로컬 버스의 최근 수집값). */
    @FunctionalInterface
    public interface TagReader {
        double read(EdgeConfig.Tag tag) throws Exception;
    }

    public static String precondition(Verdict v, PlcLink plc) {
        return precondition(v, (TagReader) plc::readTag);
    }

    /** 검사 7: precondition의 태그 현재값이 equals ± tolerance 안인가. 통과하면 null, 아니면 사유 설명. */
    public static String precondition(Verdict v, TagReader plc) {
        CommandClaims.Precondition p = v.claims().precondition();
        if (p == null || p.tag() == null) return null;
        EdgeConfig.Tag tag = tag(v.device(), p.tag());
        if (tag == null) return "precondition tag " + p.tag() + " is not a device tag";
        if (p.equals() == null) return "precondition.equals missing";
        try {
            double cur = plc.read(tag);
            double tol = p.tolerance() == null ? 0 : Math.abs(p.tolerance());
            return Math.abs(cur - p.equals()) <= tol + 1e-9 ? null : p.tag() + " is " + cur + ", expected " + p.equals() + " ± " + tol;
        } catch (Exception e) {
            return "cannot read " + p.tag() + ": " + e.getMessage();
        }
    }

    static EdgeConfig.Tag tag(EdgeConfig.Device dev, String name) {
        if (dev.tags() == null || name == null) return null;
        return dev.tags().stream().filter(x -> name.equals(x.tag())).findFirst().orElse(null);
    }
}
