package com.myiot.contracts.jws;

/** 명령 검증 실패. reasonCode는 cmd/ack reasonCode 값(E_SIG, E_TARGET, E_EXPIRED …). */
public class JwsException extends Exception {
    private final String reasonCode;

    public JwsException(String reasonCode, String message) {
        super(message);
        this.reasonCode = reasonCode;
    }

    public String reasonCode() {
        return reasonCode;
    }
}
