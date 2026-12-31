package com.myiot.edge.cmdlink;

/** 통신·설정 오류. reason 예: "timeout", "refused", "config". C04는 이를 E_PLC_TIMEOUT 등으로 바꾼다. */
public class LinkException extends Exception {
    private final String reason;

    public LinkException(String reason, String message, Throwable cause) {
        super(message, cause);
        this.reason = reason;
    }

    public LinkException(String reason, String message) {
        this(reason, message, null);
    }

    public String reason() { return reason; }
}
