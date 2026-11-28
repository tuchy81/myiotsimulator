package com.myiot.edge.cmdstub;

import com.myiot.contracts.jws.CommandJws;
import com.myiot.contracts.jws.JwsException;
import com.myiot.contracts.payload.CmdAck;
import com.myiot.contracts.payload.CmdStage;
import com.myiot.contracts.payload.CommandClaims;
import java.security.PublicKey;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.LongSupplier;

/**
 * 명령 검증과 ACK 순서 결정 (MQTT와 분리해 시험한다).
 * 순서: 서명·kid → 대상 → 만료 → 중복(10분) → 강제 거부. 통과하면 RECEIVED → EXECUTED → VERIFIED.
 */
public class CommandVerifier {
    static final long DUP_WINDOW_MS = 10 * 60 * 1000;

    private final Map<String, PublicKey> keys;
    private final String site;
    private final String edge;
    private final String forceReason;
    private final LongSupplier clock;
    private final LinkedHashMap<String, Long> seen = new LinkedHashMap<>();

    public CommandVerifier(Map<String, PublicKey> keys, String site, String edge, String forceReason, LongSupplier clock) {
        this.keys = keys;
        this.site = site;
        this.edge = edge;
        this.forceReason = forceReason == null || forceReason.isBlank() ? null : forceReason.trim();
        this.clock = clock;
    }

    /** 이 명령에 대해 보낼 ACK들 (순서대로, 200ms 간격). */
    public synchronized List<CmdAck> handle(String jws) {
        long now = clock.getAsLong();
        seen.values().removeIf(t -> now - t > DUP_WINDOW_MS);
        CommandClaims c;
        try {
            c = CommandJws.verify(jws, keys, site, edge, now / 1000);
        } catch (JwsException e) {
            return List.of(reject(commandIdOf(jws), e.reasonCode(), now));
        }
        if (seen.containsKey(c.commandId())) return List.of(reject(c.commandId(), "E_DUP", now));
        seen.put(c.commandId(), now);
        if (forceReason != null) return List.of(reject(c.commandId(), forceReason, now));
        List<CmdAck> out = new ArrayList<>();
        out.add(new CmdAck(c.commandId(), CmdStage.RECEIVED, null, null, now, null));
        out.add(new CmdAck(c.commandId(), CmdStage.EXECUTED, null, null, now + 200, now + 200));
        out.add(new CmdAck(c.commandId(), CmdStage.VERIFIED, null, c.value(), now + 400, now + 400));
        return out;
    }

    private static CmdAck reject(String commandId, String reason, long now) {
        return new CmdAck(commandId, CmdStage.REJECTED, reason, null, now, null);
    }

    /** 서명이 틀려도 허브가 결과를 연결할 수 있게 클레임의 commandId는 꺼내 둔다(신뢰하지 않음). */
    @SuppressWarnings("unchecked")
    static String commandIdOf(String jws) {
        try {
            Object claims = CommandJws.decodeUnverified(jws).get("claims");
            return claims instanceof Map<?, ?> m && m.get("commandId") != null ? String.valueOf(m.get("commandId")) : null;
        } catch (Exception e) {
            return null;
        }
    }
}
