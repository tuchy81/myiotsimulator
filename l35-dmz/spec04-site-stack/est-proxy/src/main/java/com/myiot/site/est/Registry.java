package com.myiot.site.est;

/**
 * 등록값·토큰·인증서 기록의 출처. 1차 개발은 사이트 콘솔 DB(간이 레지스트리, 스펙 04 §8.3)를 직접 읽고 쓴다.
 * 2차에서 C11로 바뀌면 이 인터페이스의 구현만 바꾼다.
 */
public interface Registry {
    record Edge(String edgeNodeId, String groupId, String status) {
        public boolean enabled() { return !"DISABLED".equals(status); }
    }

    record Token(long id, String edgeNodeId, long expiresAt, Long usedAt, Long revokedAt) {}

    record CertRow(String serial, String edgeNodeId, long notAfter, Long revokedAt) {}

    Edge findEdge(String edgeNodeId);

    Token findToken(String tokenHash);

    /** 미사용일 때만 사용 처리한다(원자적). 이미 쓰였으면 false. */
    boolean claimToken(long tokenId, long now);

    /** 발급 실패 시 사용 처리를 되돌린다. */
    void releaseToken(long tokenId);

    /** 폐기되지 않았고 만료되지 않은 인증서가 있는가. */
    boolean hasValidCert(String edgeNodeId, long now);

    CertRow findCert(String serial);

    void saveCert(String serial, String edgeNodeId, String subject, long notBefore, long notAfter, String issuedVia);

    void markEnrolled(String edgeNodeId);

    /** 요청마다 남긴다: 엣지 ID, 결과, 사유, 일련번호, 만료일 (스펙 04 §6 기록). */
    void recordEvent(long ts, String edgeNodeId, String action, String result, int httpStatus, String reason,
                     String serial, Long notAfter, String remoteAddr);
}
