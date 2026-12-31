package com.myiot.hub.c13;

import java.util.List;

/** 검사 실패(400), 없음(404), 충돌(409), 읽기 전용(403). */
public class RegistryException extends RuntimeException {
    public final int status;
    public final List<String> errors;

    public RegistryException(int status, String message, List<String> errors) {
        super(message);
        this.status = status;
        this.errors = errors == null ? List.of() : List.copyOf(errors);
    }

    public static RegistryException invalid(List<String> errors) {
        return new RegistryException(400, String.join("; ", errors), errors);
    }

    public static RegistryException notFound(String what) {
        return new RegistryException(404, "없습니다: " + what, List.of());
    }

    public static RegistryException conflict(String msg) {
        return new RegistryException(409, msg, List.of(msg));
    }
}
