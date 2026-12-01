package com.myiot.kafkaconsole.common;

import com.myiot.kafkaarea.catalog.ClusterInspector;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

@RestControllerAdvice
public class ApiExceptionHandler {
    private static final Logger log = LoggerFactory.getLogger(ApiExceptionHandler.class);

    @ExceptionHandler(ApiException.class)
    ResponseEntity<Map<String, String>> api(ApiException e) {
        return ResponseEntity.status(e.status()).body(Map.of("code", e.code(), "message", String.valueOf(e.getMessage())));
    }

    /** 운영 조작의 영향 범위와 확인 토큰 (스펙 05 §6.6). */
    @ExceptionHandler(com.myiot.kafkaconsole.ops.ConfirmRequiredException.class)
    ResponseEntity<Map<String, Object>> confirm(com.myiot.kafkaconsole.ops.ConfirmRequiredException e) {
        Map<String, Object> m = new java.util.LinkedHashMap<>();
        m.put("code", "CONFIRM_REQUIRED");
        m.put("message", String.valueOf(e.getMessage()));
        m.put("impact", e.impact());
        m.put("confirmToken", e.confirmToken());
        return ResponseEntity.status(HttpStatus.CONFLICT).body(m);
    }

    @ExceptionHandler({IllegalArgumentException.class, MissingServletRequestParameterException.class,
            MethodArgumentTypeMismatchException.class})
    ResponseEntity<Map<String, String>> badRequest(Exception e) {
        return ResponseEntity.badRequest().body(Map.of("code", "BAD_REQUEST", "message", String.valueOf(e.getMessage())));
    }

    @ExceptionHandler(AccessDeniedException.class)
    ResponseEntity<Map<String, String>> denied(AccessDeniedException e) {
        return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of("code", "FORBIDDEN", "message", "권한이 없습니다"));
    }

    @ExceptionHandler({ExecutionException.class, TimeoutException.class, org.apache.kafka.common.KafkaException.class})
    ResponseEntity<Map<String, String>> kafka(Exception e) {
        log.warn("kafka error: {}", ClusterInspector.rootMessage(e));
        return ResponseEntity.status(HttpStatus.BAD_GATEWAY)
                .body(Map.of("code", "KAFKA_ERROR", "message", "Kafka 요청 실패: " + ClusterInspector.rootMessage(e)));
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<Map<String, String>> other(Exception e) {
        log.error("unhandled", e);
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .body(Map.of("code", "INTERNAL", "message", e.getClass().getSimpleName() + ": " + e.getMessage()));
    }
}
