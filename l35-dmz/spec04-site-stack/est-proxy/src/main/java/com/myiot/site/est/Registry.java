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

    /** 등록 코드 (enroll_code): packJson 은 토큰이 빠진 꾸러미. */
    record Code(long id, String edgeNodeId, String packJson, long expiresAt, Long usedAt, Long revokedAt, int redeemCount) {}

    record CertRow(String serial, String edgeNodeId, long notAfter, Long revokedAt) {}

    Edge findEdge(String edgeNodeId);

    Token findToken(String tokenHash);

    /** 미사용일 때만 사용 처리한다(원자적). 이미 쓰였으면 false. */
    boolean claimToken(long tokenId, long now);

    /** 발급 실패 시 사용 처리를 되돌린다. */
    void releaseToken(long tokenId);

    Code findCode(String codeHash);

    /** 교환 1회를 센다(원자적). 그사이 닫혔거나(사용·폐기·만료) 상한에 닿았으면 false. */
    boolean redeemCode(long codeId, long now, String remoteAddr, int maxRedeems);

    /** 그 엣지의 이전 미사용 토큰을 무효화하고 새 토큰(해시)을 넣는다. 토큰 ID 를 돌려준다. */
    long issueToken(String edgeNodeId, String tokenHash, long now, long expiresAt, String createdBy);

    /** 인증서가 발급됐다: 그 엣지의 열린 코드를 닫는다 (used_at). */
    void closeCodes(String edgeNodeId, long now);

    /** 폐기되지 않았고 만료되지 않은 인증서가 있는가. */
    boolean hasValidCert(String edgeNodeId, long now);

    CertRow findCert(String serial);

    /** 접속 금지(edge_ban, 콘솔의 폐기·재발급·삭제가 건다)가 걸려 있는가. 금지 중에는 갱신(simplereenroll)을 거부한다 (점검 A-03). */
    boolean isBanned(String edgeNodeId);

    void saveCert(String serial, String edgeNodeId, String subject, long notBefore, long notAfter, String issuedVia);

    void markEnrolled(String edgeNodeId);

    /** 요청마다 남긴다: 엣지 ID, 결과, 사유, 일련번호, 만료일 (스펙 04 §6 기록). */
    default void recordEvent(long ts, String edgeNodeId, String action, String result, int httpStatus, String reason,
                             String serial, Long notAfter, String remoteAddr) {
        recordEvent(new Event(ts, edgeNodeId, action, result, httpStatus, reason, serial, notAfter, remoteAddr, null, null, null));
    }

    /**
     * cert_event 한 줄 (v2.2, B14 (6)): 토큰을 쓴 요청이면 tokenId와 CSR 공개키 지문(keyFp = SubjectPublicKeyInfo DER의 SHA-256 hex),
     * 갱신으로 대체된 인증서면 replacedSerial(action=replace).
     */
    record Event(long ts, String edgeNodeId, String action, String result, int httpStatus, String reason, String serial, Long notAfter,
                 String remoteAddr, Long tokenId, String keyFp, String replacedSerial) {}

    void recordEvent(Event e);

    /** 갱신으로 대체된 인증서를 표시한다 (폐기와 다르다. 폐기 반영(B04)이 되면 폐기 목록 대상). */
    void markReplaced(String oldSerial, String newSerial, long ts);

    /** since 이후 그 엣지의 action(예: reenroll) 성공 시각들 (갱신 횟수 제한용). */
    java.util.List<Long> successTimes(String edgeNodeId, String action, long since);
}
