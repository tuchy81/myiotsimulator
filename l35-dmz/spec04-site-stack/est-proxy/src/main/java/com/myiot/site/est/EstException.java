package com.myiot.site.est;

/** EST 오류 (스펙 00 §7): 400 CSR 형식, 401 토큰, 403 ID 불일치·폐기·접속 금지, 409 이미 유효한 인증서, 429 갱신 횟수 초과(v2.2), 503 PKI 불통. */
public class EstException extends RuntimeException {
    public final int status;
    /** 429·503의 Retry-After 초. 0이면 기본값(503: 300). */
    public final long retryAfterSec;

    public EstException(int status, String reason) {
        this(status, reason, 0);
    }

    /** cert_event.result 값. 기본 null = 상태 코드로 정한다(503 ERROR, 그 외 DENIED). 접속 금지 거부는 BANNED. */
    public final String result;

    public EstException(int status, String reason, long retryAfterSec) {
        this(status, reason, retryAfterSec, null);
    }

    private EstException(int status, String reason, long retryAfterSec, String result) {
        super(reason);
        this.status = status;
        this.retryAfterSec = retryAfterSec;
        this.result = result;
    }

    /** 접속 금지(edge_ban) 중인 엣지의 갱신 거부: 403, cert_event.result = BANNED (점검 A-03). */
    public static EstException banned(String edge) {
        return new EstException(403, "edge " + edge + " is banned — reissue (simpleenroll with a new token) required", 0, "BANNED");
    }
}
