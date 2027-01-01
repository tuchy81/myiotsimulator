package com.myiot.site.est;

import com.myiot.contracts.tls.CertIdentity;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.cert.X509Certificate;
import java.util.HexFormat;
import java.util.function.LongSupplier;

/**
 * 등록·갱신 검사 (스펙 04 §6, 스펙 00 §7 오류표).
 * 최초 발급: 토큰(존재, 미사용, 미만료, 미폐기) → CSR의 CN이 토큰의 엣지와 같은지(OU·SAN은 CSR에 있으면 등록값과 같아야 함) → 이미 유효한 인증서 여부 → 발급.
 * 갱신: 클라이언트 인증서(폐기 여부 포함) → 접속 금지(edge_ban) 여부 → CSR의 ID가 인증서와 같은지 → 발급.
 * 접속 금지 중인 엣지는 갱신할 수 없다(403, BANNED). 금지는 토큰 등록(simpleenroll)으로 새 인증서가 나갈 때만 콘솔이 푼다 (점검 A-03).
 * OU와 SAN URI는 CSR이 아니라 등록값으로 채운다. 모든 요청은 결과와 사유를 기록한다.
 */
public class EnrollService {
    private final Registry registry;
    private final Issuer issuer;
    private final LongSupplier clock;

    public EnrollService(Registry registry, Issuer issuer, LongSupplier clock) {
        this.registry = registry;
        this.issuer = issuer;
        this.clock = clock;
    }

    public static String tokenHash(String token) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    public static String serialOf(X509Certificate c) {
        return c.getSerialNumber().toString(16).toUpperCase();
    }

    /** 최초 발급 (simpleenroll). bearer는 Authorization 헤더의 토큰(없으면 null). */
    public X509Certificate enroll(String bearer, byte[] csrBody, String remote) {
        long now = clock.getAsLong();
        String edge = null;
        Long tokenId = null;
        String keyFp = null;
        try {
            if (bearer == null || bearer.isBlank()) throw new EstException(401, "token missing");
            Registry.Token t = registry.findToken(tokenHash(bearer.trim()));
            if (t == null) throw new EstException(401, "token unknown");
            edge = t.edgeNodeId();
            tokenId = t.id();
            if (t.revokedAt() != null) throw new EstException(401, "token revoked");
            if (t.usedAt() != null) throw new EstException(401, "token already used");
            if (t.expiresAt() <= now) throw new EstException(401, "token expired");
            Csr csr = Csr.parse(csrBody);
            keyFp = keyFingerprint(csr);
            Registry.Edge e = registry.findEdge(edge);
            if (e == null || !e.enabled()) throw new EstException(403, "edge not registered or disabled");
            checkIdentity(csr, e);
            if (registry.hasValidCert(edge, now)) throw new EstException(409, "edge already has a valid certificate — use simplereenroll");
            if (!registry.claimToken(t.id(), now)) throw new EstException(401, "token already used");
            X509Certificate cert;
            try {
                cert = issuer.issue(csr, e.edgeNodeId(), e.groupId());
            } catch (RuntimeException ex) {
                registry.releaseToken(t.id()); // PKI 불통으로 토큰을 태우지 않는다
                throw ex;
            }
            // 토큰 사용 기록 (B14 (6)): 시각·출발지 IP·토큰 ID·CSR 공개키 지문
            saved(cert, edge, "enroll", now, remote, tokenId, keyFp, null);
            registry.markEnrolled(edge);
            try {
                registry.closeCodes(edge, now); // 등록 코드로 온 엣지면 그 코드를 닫는다
            } catch (RuntimeException ignored) {
                // 코드 닫기 실패가 발급 결과를 바꾸지 않게 한다 (코드는 유효 인증서가 있으면 어차피 409 다)
            }
            return cert;
        } catch (EstException ex) {
            record(now, edge, "enroll", ex, remote, tokenId, keyFp);
            throw ex;
        }
    }

    /** 갱신 (simplereenroll). client는 mTLS로 제시된 기존 인증서(없으면 null). */
    public X509Certificate reenroll(X509Certificate client, byte[] csrBody, String remote) {
        long now = clock.getAsLong();
        String edge = null;
        try {
            if (client == null) throw new EstException(401, "client certificate required");
            try {
                edge = CertIdentity.commonName(client);
            } catch (Exception ex) {
                throw new EstException(403, "client certificate subject unreadable");
            }
            Registry.CertRow row = registry.findCert(serialOf(client));
            if (row != null && row.revokedAt() != null) throw new EstException(403, "certificate revoked");
            // 접속 금지 중에는 같은 엣지의 다른 유효 인증서로도 새 인증서를 받을 수 없다 (점검 A-03)
            if (edge != null && registry.isBanned(edge)) throw EstException.banned(edge);
            Registry.Edge e = edge == null ? null : registry.findEdge(edge);
            if (e == null || !e.enabled()) throw new EstException(403, "edge not registered or disabled");
            Csr csr = Csr.parse(csrBody);
            checkIdentity(csr, e);
            // 갱신 횟수 제한 (B14 (9)): 최근 1시간 성공 3회면 429 + Retry-After. 기존 인증서는 그대로 유효
            long retry = RenewRateLimit.retryAfterSeconds(registry.successTimes(edge, "reenroll", now - RenewRateLimit.WINDOW_MS), now);
            if (retry > 0) throw new EstException(429, "simplereenroll limit " + RenewRateLimit.LIMIT + " per hour exceeded", retry);
            X509Certificate cert = issuer.issue(csr, e.edgeNodeId(), e.groupId());
            String oldSerial = serialOf(client);
            saved(cert, edge, "reenroll", now, remote, null, keyFingerprint(csr), null);
            // 대체된 인증서 표시 (B14 (9) "이전 인증서"): cert.replaced_by + cert_event(action=replace)
            String newSerial = serialOf(cert);
            registry.markReplaced(oldSerial, newSerial, now);
            registry.recordEvent(new Registry.Event(now, edge, "replace", "OK", 200, "replaced by " + newSerial, newSerial, client.getNotAfter().getTime(),
                    remote, null, null, oldSerial));
            return cert;
        } catch (EstException ex) {
            record(now, edge, "reenroll", ex, remote, null, null);
            throw ex;
        }
    }

    /** CSR의 ID가 등록값(갱신이면 인증서의 엣지)과 같은지. 다르면 403. */
    private static void checkIdentity(Csr csr, Registry.Edge e) {
        if (csr.cn() == null || !csr.cn().equals(e.edgeNodeId()))
            throw new EstException(403, "CSR CN " + csr.cn() + " does not match " + e.edgeNodeId());
        if (csr.ou() != null && !csr.ou().equals(e.groupId()))
            throw new EstException(403, "CSR OU " + csr.ou() + " does not match " + e.groupId());
        String san = CertIdentity.sanUri(e.groupId(), e.edgeNodeId());
        if (csr.sanUri() != null && !csr.sanUri().equals(san))
            throw new EstException(403, "CSR SAN " + csr.sanUri() + " does not match " + san);
        if (!csr.isP256()) throw new EstException(400, "key must be ECDSA P-256 (스펙 00 §7)");
    }

    /** CSR 공개키(SubjectPublicKeyInfo DER)의 SHA-256 hex. */
    public static String keyFingerprint(Csr csr) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(csr.publicKey().getEncoded()));
        } catch (Exception e) {
            return null;
        }
    }

    private void saved(X509Certificate cert, String edge, String action, long now, String remote, Long tokenId, String keyFp, String replaced) {
        String serial = serialOf(cert);
        registry.saveCert(serial, edge, cert.getSubjectX500Principal().getName(), cert.getNotBefore().getTime(), cert.getNotAfter().getTime(), action);
        registry.recordEvent(new Registry.Event(now, edge, action, "OK", 200, tokenId == null ? null : "token id=" + tokenId + " used",
                serial, cert.getNotAfter().getTime(), remote, tokenId, keyFp, replaced));
    }

    private void record(long now, String edge, String action, EstException ex, String remote, Long tokenId, String keyFp) {
        try {
            registry.recordEvent(new Registry.Event(now, edge, action, ex.result != null ? ex.result : ex.status == 503 ? "ERROR" : "DENIED", ex.status, ex.getMessage(), null, null, remote,
                    tokenId, keyFp, null));
        } catch (RuntimeException ignored) {
            // 기록 실패가 응답 코드를 바꾸지 않게 한다
        }
    }
}
