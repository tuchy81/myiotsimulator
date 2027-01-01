package com.myiot.site.est;

import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/**
 * 등록 코드 → 등록 꾸러미. {@code POST /.well-known/iiot/enroll-pack}, 본문 {@code {"code":"K7QF-2M9P"}}.
 * 응답 200 은 EnrollPack JSON (iiot-agent enroll --pack 과 같은 형식). 오류는 EST 와 같은 모양({status, message}).
 * 인증은 코드 자체다 (클라이언트 인증서 없음: 아직 등록 전인 엣지가 부른다).
 */
@RestController
public class EnrollCodeController {
    public static final String PATH = "/.well-known/iiot/enroll-pack";
    private final EnrollCodes codes;

    public EnrollCodeController(EnrollCodes codes) {
        this.codes = codes;
    }

    public record Body(String code) {}

    @PostMapping(PATH)
    public ResponseEntity<Map<String, Object>> redeem(@RequestBody(required = false) Body body, HttpServletRequest req) {
        try {
            return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, "no-store").body(codes.redeem(body == null ? null : body.code(), req.getRemoteAddr()));
        } catch (EstException e) {
            ResponseEntity.BodyBuilder b = ResponseEntity.status(e.status).header(HttpHeaders.CACHE_CONTROL, "no-store");
            if (e.status == 429 || e.status == 503) b.header(HttpHeaders.RETRY_AFTER, String.valueOf(e.retryAfterSec > 0 ? e.retryAfterSec : 300));
            return b.body(Map.of("status", e.status, "message", String.valueOf(e.getMessage())));
        }
    }

    /** 코드·등록값을 읽지 못하면(콘솔 DB 불통) 503. */
    @org.springframework.web.bind.annotation.ExceptionHandler(org.springframework.dao.DataAccessException.class)
    ResponseEntity<Map<String, Object>> db(org.springframework.dao.DataAccessException e) {
        return ResponseEntity.status(503).header(HttpHeaders.RETRY_AFTER, "300").body(Map.of("status", 503, "message", "registry unavailable"));
    }
}
