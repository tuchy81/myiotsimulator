package com.myiot.kafkaconsole.ops;

import java.util.Map;

/**
 * 운영 조작은 실행 전에 영향 범위를 보여주고 다시 확인받는다 (스펙 05 §6.6 MUST).
 * 확인 토큰 없이 부르면 이 예외로 영향 범위와 토큰을 돌려준다 (HTTP 409 CONFIRM_REQUIRED). 같은 요청에 토큰을 붙여 다시 부르면 실행한다.
 */
public class ConfirmRequiredException extends RuntimeException {
    private final transient Map<String, Object> impact;
    private final String confirmToken;

    public ConfirmRequiredException(String message, Map<String, Object> impact, String confirmToken) {
        super(message);
        this.impact = impact;
        this.confirmToken = confirmToken;
    }

    public Map<String, Object> impact() { return impact; }

    public String confirmToken() { return confirmToken; }
}
