package com.myiot.edge.spi;

/**
 * 연결·통신 오류. 호스트는 message를 conn(false)의 사유와 상태 파일의 reason으로 쓰고(사람이 읽는 문장), message가 없으면 reason을 쓴다.
 * reason은 짧은 사유 코드(예: "timeout", "refused", "config")로 로그와 분류에 쓴다.
 */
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
