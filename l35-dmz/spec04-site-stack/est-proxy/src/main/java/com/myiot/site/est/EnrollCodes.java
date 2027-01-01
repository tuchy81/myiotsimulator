package com.myiot.site.est;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.security.SecureRandom;
import java.util.ArrayDeque;
import java.util.Base64;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/**
 * 등록 코드 교환: 엣지가 낸 짧은 코드(사이트 콘솔이 발급)를 등록 꾸러미로 바꿔 준다.
 * 꾸러미의 주소·RA CA 지문·hosts는 콘솔이 코드와 같이 저장해 둔 값이고, 1회용 토큰은 여기서 새로 만든다
 * (원문은 응답에만 있고 해시만 저장한다. 그 엣지의 이전 미사용 토큰은 무효).
 * <ul>
 * <li>코드는 인증서가 발급될 때까지 다시 낼 수 있다 (사전 점검 실패 뒤 같은 코드로 재시도). 상한 {@link #MAX_REDEEMS}회</li>
 * <li>인증서가 발급되면 {@link EnrollService}가 그 엣지의 코드를 닫는다</li>
 * <li>틀린 코드는 출발지 주소별로 {@link #FAIL_WINDOW_MS} 동안 {@link #FAIL_LIMIT}회까지. 넘으면 429 (짧은 코드의 추측 방지)</li>
 * </ul>
 */
public class EnrollCodes {
    public static final int MAX_REDEEMS = 5;
    public static final int FAIL_LIMIT = 10;
    public static final long FAIL_WINDOW_MS = 10 * 60_000L;
    private static final int MAX_TRACKED = 10_000;
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final SecureRandom RANDOM = new SecureRandom();

    private final Registry registry;
    private final LongSupplier clock;
    private final Map<String, Deque<Long>> failures = new ConcurrentHashMap<>();

    public EnrollCodes(Registry registry, LongSupplier clock) {
        this.registry = registry;
        this.clock = clock;
    }

    /** 정규형: 영숫자만, 대문자. 콘솔(Tokens.normalizeCode)과 같은 규칙이어야 한다. */
    public static String normalize(String code) {
        return code == null ? "" : code.replaceAll("[^A-Za-z0-9]", "").toUpperCase(Locale.ROOT);
    }

    /** 코드 → 등록 꾸러미(JSON 객체). 실패는 {@link EstException} (401 코드, 403 엣지, 409 이미 유효한 인증서, 429 오답 횟수). */
    public Map<String, Object> redeem(String rawCode, String remote) {
        long now = clock.getAsLong();
        String who = remote == null ? "-" : remote;
        String edge = null;
        try {
            long wait = lockedFor(who, now);
            if (wait > 0) throw new EstException(429, "too many wrong enroll codes", wait);
            String code = normalize(rawCode);
            Registry.Code c = code.isEmpty() ? null : registry.findCode(EnrollService.tokenHash(code));
            if (c == null) {
                fail(who, now);
                throw new EstException(401, "enroll code unknown");
            }
            edge = c.edgeNodeId();
            if (c.revokedAt() != null) throw new EstException(401, "enroll code revoked");
            if (c.usedAt() != null) throw new EstException(401, "enroll code already used");
            if (c.expiresAt() <= now) throw new EstException(401, "enroll code expired");
            if (c.redeemCount() >= MAX_REDEEMS) throw new EstException(401, "enroll code redeem limit " + MAX_REDEEMS + " reached");
            Registry.Edge e = registry.findEdge(edge);
            if (e == null || !e.enabled()) throw new EstException(403, "edge not registered or disabled");
            if (registry.hasValidCert(edge, now)) throw new EstException(409, "edge already has a valid certificate");
            if (!registry.redeemCode(c.id(), now, remote, MAX_REDEEMS)) throw new EstException(401, "enroll code no longer valid");
            Map<String, Object> pack;
            try {
                @SuppressWarnings("unchecked") Map<String, Object> m = JSON.readValue(c.packJson(), LinkedHashMap.class);
                pack = m;
            } catch (Exception ex) {
                throw new EstException(503, "stored enroll pack unreadable");
            }
            byte[] b = new byte[32];
            RANDOM.nextBytes(b);
            String token = Base64.getUrlEncoder().withoutPadding().encodeToString(b);
            long tokenId = registry.issueToken(edge, EnrollService.tokenHash(token), now, c.expiresAt(), "code:" + c.id());
            pack.put("token", token);
            pack.put("expiresAt", c.expiresAt());
            failures.remove(who);
            registry.recordEvent(new Registry.Event(now, edge, "code", "OK", 200, "code id=" + c.id() + " redeemed; token id=" + tokenId, null, null, remote, tokenId, null, null));
            return pack;
        } catch (EstException ex) {
            try {
                registry.recordEvent(new Registry.Event(now, edge, "code", ex.status == 503 ? "ERROR" : "DENIED", ex.status, ex.getMessage(), null, null, remote, null, null, null));
            } catch (RuntimeException ignored) {
                // 기록 실패가 응답 코드를 바꾸지 않게 한다
            }
            throw ex;
        }
    }

    /** 잠겨 있으면 풀릴 때까지 남은 초, 아니면 0. */
    private long lockedFor(String who, long now) {
        Deque<Long> q = failures.get(who);
        if (q == null) return 0;
        synchronized (q) {
            while (!q.isEmpty() && q.peekFirst() <= now - FAIL_WINDOW_MS) q.pollFirst();
            if (q.size() < FAIL_LIMIT) return 0;
            return Math.max(1, (q.peekFirst() + FAIL_WINDOW_MS - now + 999) / 1000);
        }
    }

    private void fail(String who, long now) {
        if (failures.size() > MAX_TRACKED) failures.clear(); // 메모리 상한 (주소를 바꿔 가며 두드리는 경우)
        Deque<Long> q = failures.computeIfAbsent(who, k -> new ArrayDeque<>());
        synchronized (q) {
            q.addLast(now);
        }
    }
}
