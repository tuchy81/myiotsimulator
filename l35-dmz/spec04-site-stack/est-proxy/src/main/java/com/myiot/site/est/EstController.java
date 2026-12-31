package com.myiot.site.est;

import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.security.cert.X509Certificate;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import org.bouncycastle.cert.jcajce.JcaCertStore;
import org.bouncycastle.cms.CMSAbsentContent;
import org.bouncycastle.cms.CMSSignedDataGenerator;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/**
 * EST 경로 (스펙 00 §7, RFC 7030). 요청 본문은 base64 PKCS#10(application/pkcs10), 응답은 base64 PKCS#7 certs-only.
 * simpleenroll·simplereenroll의 응답에는 발급된 인증서 1장만 담는다(RFC 7030 §4.2.3). CA는 cacerts로 받는다.
 */
@RestController
@RequestMapping("/.well-known/est")
public class EstController {
    private final EnrollService service;
    private final Issuer issuer;

    public EstController(EnrollService service, Issuer issuer) {
        this.service = service;
        this.issuer = issuer;
    }

    @GetMapping("/cacerts")
    public ResponseEntity<byte[]> cacerts() throws Exception {
        return pkcs7(issuer.caCertificates());
    }

    @PostMapping("/simpleenroll")
    public ResponseEntity<byte[]> enroll(@RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String auth,
                                         @RequestBody(required = false) byte[] body, HttpServletRequest req) throws Exception {
        String bearer = auth != null && auth.regionMatches(true, 0, "Bearer ", 0, 7) ? auth.substring(7) : null;
        return pkcs7(List.of(service.enroll(bearer, body, req.getRemoteAddr())));
    }

    @PostMapping("/simplereenroll")
    public ResponseEntity<byte[]> reenroll(@RequestBody(required = false) byte[] body, HttpServletRequest req) throws Exception {
        X509Certificate[] chain = (X509Certificate[]) req.getAttribute("jakarta.servlet.request.X509Certificate");
        return pkcs7(List.of(service.reenroll(chain == null || chain.length == 0 ? null : chain[0], body, req.getRemoteAddr())));
    }

    static byte[] certsOnly(List<X509Certificate> certs) throws Exception {
        CMSSignedDataGenerator gen = new CMSSignedDataGenerator();
        gen.addCertificates(new JcaCertStore(certs));
        return gen.generate(new CMSAbsentContent()).getEncoded();
    }

    private static ResponseEntity<byte[]> pkcs7(List<X509Certificate> certs) throws Exception {
        byte[] b64 = Base64.getMimeEncoder(76, "\n".getBytes(StandardCharsets.US_ASCII)).encode(certsOnly(certs));
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_TYPE, "application/pkcs7-mime; smime-type=certs-only")
                .header("Content-Transfer-Encoding", "base64")
                .body(b64);
    }

    @ExceptionHandler(EstException.class)
    ResponseEntity<Map<String, Object>> est(EstException e) {
        ResponseEntity.BodyBuilder b = ResponseEntity.status(e.status).header(HttpHeaders.CONTENT_TYPE, "application/json");
        if (e.status == 503) b.header(HttpHeaders.RETRY_AFTER, String.valueOf(e.retryAfterSec > 0 ? e.retryAfterSec : 300)); // 5분 뒤 재시도 (스펙 00 §7)
        if (e.status == 429) b.header(HttpHeaders.RETRY_AFTER, String.valueOf(Math.max(1, e.retryAfterSec))); // 갱신 횟수 제한 (B14 (9))
        return b.body(Map.of("status", e.status, "message", String.valueOf(e.getMessage())));
    }

    /** 등록값을 읽지 못하면(콘솔 DB 불통) 검사를 할 수 없으므로 503. */
    @ExceptionHandler(DataAccessException.class)
    ResponseEntity<Map<String, Object>> db(DataAccessException e) {
        return ResponseEntity.status(503).header(HttpHeaders.RETRY_AFTER, "300").header(HttpHeaders.CONTENT_TYPE, "application/json")
                .body(Map.of("status", 503, "message", "registry unavailable"));
    }
}
