package com.myiot.site.est;

/** EST 오류 (스펙 00 §7): 400 CSR 형식, 401 토큰, 403 ID 불일치·폐기, 409 이미 유효한 인증서, 429 갱신 횟수 초과(v2.2), 503 PKI 불통. */
public class EstException extends RuntimeException {
    public final int status;
    /** 429·503의 Retry-After 초. 0이면 기본값(503: 300). */
    public final long retryAfterSec;

    public EstException(int status, String reason) {
        this(status, reason, 0);
    }

    public EstException(int status, String reason, long retryAfterSec) {
        super(reason);
        this.status = status;
        this.retryAfterSec = retryAfterSec;
    }
}
