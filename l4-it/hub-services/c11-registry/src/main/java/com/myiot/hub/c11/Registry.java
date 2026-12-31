package com.myiot.hub.c11;

/**
 * C20(est-proxy)의 Registry 인터페이스(l35-dmz/spec04-site-stack/est-proxy/.../Registry.java)와 같은 모양.
 * O-09 로 C11 로 옮길 때 C20 은 이 REST(/api/registry/*)를 부르는 구현으로 바꾸면 된다. 지금 사이트 스택은 바꾸지 않는다.
 * 파트 사이에 같은 인터페이스를 두 벌 두지 않으려면 계약 라이브러리로 올려야 한다 (계약에 올릴 후보).
 */
public interface Registry {
    record Edge(String edgeNodeId, String groupId, String status) {
        public boolean enabled() { return !"DISABLED".equals(status); }
    }

    record Token(long id, String edgeNodeId, long expiresAt, Long usedAt, Long revokedAt) {}

    record CertRow(String serial, String edgeNodeId, long notAfter, Long revokedAt) {}

    Edge findEdge(String edgeNodeId);

    Token findToken(String tokenHash);

    boolean claimToken(long tokenId, long now);

    void releaseToken(long tokenId);

    boolean hasValidCert(String edgeNodeId, long now);

    CertRow findCert(String serial);

    void saveCert(String serial, String edgeNodeId, String subject, long notBefore, long notAfter, String issuedVia);

    void markEnrolled(String edgeNodeId);

    void recordEvent(long ts, String edgeNodeId, String action, String result, int httpStatus, String reason,
                     String serial, Long notAfter, String remoteAddr);
}
