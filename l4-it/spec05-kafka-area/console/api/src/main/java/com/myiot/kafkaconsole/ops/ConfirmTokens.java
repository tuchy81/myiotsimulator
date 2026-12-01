package com.myiot.kafkaconsole.ops;

import com.myiot.kafkaconsole.common.ApiException;
import com.myiot.kafkaconsole.common.AuditLog;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Component;

/**
 * 운영 조작의 확인 토큰 (스펙 05 §6.6: 영향 범위를 보여주고 다시 확인받는다).
 * 토큰은 미리 보기 때 발급하고, 같은 사용자의 같은 조작·같은 조건에 한 번만 쓸 수 있다. 5분 뒤 만료한다.
 */
@Component
public class ConfirmTokens {
    static final long TTL_MS = 5 * 60_000L;

    private record Entry(String user, String opKey, long expiresAt) {}

    private final Map<String, Entry> tokens = new ConcurrentHashMap<>();

    public String issue(String opKey) {
        return issue(AuditLog.currentUser(), opKey, System.currentTimeMillis());
    }

    public String issue(String user, String opKey, long now) {
        tokens.values().removeIf(e -> e.expiresAt() < now);
        String t = UUID.randomUUID().toString();
        tokens.put(t, new Entry(user, opKey, now + TTL_MS));
        return t;
    }

    /** 토큰이 이 조작의 것인지 확인하고 없앤다. 아니면 409. */
    public void consume(String token, String opKey) {
        String problem = consume(token, AuditLog.currentUser(), opKey, System.currentTimeMillis());
        if (problem != null) throw ApiException.conflict("CONFIRM_INVALID", problem);
    }

    public String consume(String token, String user, String opKey, long now) {
        Entry e = token == null ? null : tokens.remove(token);
        if (e == null) return "확인 토큰이 없거나 이미 썼습니다. 영향 범위를 다시 확인하세요";
        if (e.expiresAt() < now) return "확인 토큰이 만료됐습니다 (5분). 영향 범위를 다시 확인하세요";
        if (!e.user().equals(user) || !e.opKey().equals(opKey)) return "확인한 내용과 실행하려는 조작이 다릅니다. 영향 범위를 다시 확인하세요";
        return null;
    }

    public static void requireReason(String reason) {
        if (reason == null || reason.isBlank()) throw ApiException.badRequest("REASON_REQUIRED", "사유를 입력하세요 (운영 조작은 사유가 필수입니다)");
    }
}
