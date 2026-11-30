package com.myiot.site.est;

/** EST 오류 (스펙 00 §7): 400 CSR 형식, 401 토큰, 403 ID 불일치·폐기, 409 이미 유효한 인증서, 503 PKI 불통. */
public class EstException extends RuntimeException {
    public final int status;

    public EstException(int status, String reason) {
        super(reason);
        this.status = status;
    }
}
