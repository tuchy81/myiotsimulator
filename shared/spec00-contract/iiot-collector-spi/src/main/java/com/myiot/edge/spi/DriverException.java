package com.myiot.edge.spi;

/** 연결·통신 오류. reason은 conn(false)의 사유로 쓰인다 (예: "timeout", "refused"). */
public class DriverException extends Exception {
    private final String reason;

    public DriverException(String reason, String message, Throwable cause) {
        super(message, cause);
        this.reason = reason;
    }

    public DriverException(String reason, String message) {
        this(reason, message, null);
    }

    public String reason() { return reason; }
}
