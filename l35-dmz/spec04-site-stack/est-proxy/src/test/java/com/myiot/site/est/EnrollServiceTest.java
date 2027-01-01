package com.myiot.site.est;

import static org.junit.jupiter.api.Assertions.*;

import com.myiot.contracts.tls.CertIdentity;
import java.math.BigInteger;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.cert.X509Certificate;
import java.security.spec.ECGenParameterSpec;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.bouncycastle.asn1.pkcs.PKCSObjectIdentifiers;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.BasicConstraints;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.ExtensionsGenerator;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.asn1.x509.GeneralNames;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.cms.CMSSignedData;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.bouncycastle.pkcs.jcajce.JcaPKCS10CertificationRequestBuilder;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** EST 검사 (스펙 04 §6, S4-11, S4-12). */
class EnrollServiceTest {
    static final String G = "HHI-D01-P03";
    static final String E = "WELD-EDGE-012";
    static final long DAY = 86_400_000L;

    static class FakeRegistry implements Registry {
        final Map<String, Edge> edges = new HashMap<>();
        final Map<String, Token> tokens = new HashMap<>();
        final Map<String, CertRow> certs = new HashMap<>();
        final List<String> events = new ArrayList<>();
        long seq;

        String addToken(String edge, long expiresAt) {
            String t = "tok-" + (++seq);
            tokens.put(EnrollService.tokenHash(t), new Token(seq, edge, expiresAt, null, null));
            return t;
        }
        public Edge findEdge(String id) { return edges.get(id); }
        public Token findToken(String h) { return tokens.get(h); }
        public boolean claimToken(long id, long now) {
            for (var e : tokens.entrySet()) if (e.getValue().id() == id && e.getValue().usedAt() == null) {
                Token t = e.getValue();
                e.setValue(new Token(t.id(), t.edgeNodeId(), t.expiresAt(), now, t.revokedAt()));
                return true;
            }
            return false;
        }
        public void releaseToken(long id) {
            for (var e : tokens.entrySet()) if (e.getValue().id() == id) {
                Token t = e.getValue();
                e.setValue(new Token(t.id(), t.edgeNodeId(), t.expiresAt(), null, t.revokedAt()));
            }
        }
        final Map<String, Code> codes = new HashMap<>();
        String addCode(String code, String edge, long expiresAt) {
            codes.put(EnrollService.tokenHash(EnrollCodes.normalize(code)),
                    new Code(++seq, edge, "{\"v\":1,\"edgeNodeId\":\"" + edge + "\",\"ra\":\"https://est.p03.local:8443\"}", expiresAt, null, null, 0));
            return code;
        }
        public Code findCode(String h) { return codes.get(h); }
        public boolean redeemCode(long id, long now, String remote, int max) {
            for (var e : codes.entrySet()) {
                Code c = e.getValue();
                if (c.id() == id && c.usedAt() == null && c.revokedAt() == null && c.expiresAt() > now && c.redeemCount() < max) {
                    e.setValue(new Code(c.id(), c.edgeNodeId(), c.packJson(), c.expiresAt(), null, null, c.redeemCount() + 1));
                    return true;
                }
            }
            return false;
        }
        public long issueToken(String edge, String hash, long now, long expiresAt, String by) {
            tokens.replaceAll((k, t) -> t.edgeNodeId().equals(edge) && t.usedAt() == null && t.revokedAt() == null
                    ? new Token(t.id(), t.edgeNodeId(), t.expiresAt(), null, now) : t);
            tokens.put(hash, new Token(++seq, edge, expiresAt, null, null));
            return seq;
        }
        public void closeCodes(String edge, long now) {
            codes.replaceAll((k, c) -> c.edgeNodeId().equals(edge) && c.usedAt() == null && c.revokedAt() == null
                    ? new Code(c.id(), c.edgeNodeId(), c.packJson(), c.expiresAt(), now, null, c.redeemCount()) : c);
        }
        public boolean hasValidCert(String edge, long now) {
            return certs.values().stream().anyMatch(c -> c.edgeNodeId().equals(edge) && c.revokedAt() == null && c.notAfter() > now);
        }
        public CertRow findCert(String serial) { return certs.get(serial); }
        final java.util.Set<String> banned = new java.util.HashSet<>();
        public boolean isBanned(String edge) { return banned.contains(edge); }
        public void saveCert(String serial, String edge, String subject, long nb, long na, String via) { certs.put(serial, new CertRow(serial, edge, na, null)); }
        public void markEnrolled(String edge) { edges.computeIfPresent(edge, (k, v) -> new Edge(k, v.groupId(), "ENROLLED")); }
        final List<Event> rows = new ArrayList<>();
        final Map<String, String> replaced = new HashMap<>();
        public void recordEvent(Event e) {
            events.add(e.action() + ":" + e.result() + ":" + e.httpStatus());
            rows.add(e);
        }
        public void markReplaced(String oldSerial, String newSerial, long ts) { replaced.put(oldSerial, newSerial); }
        public List<Long> successTimes(String edge, String action, long since) {
            return rows.stream().filter(r -> edge.equals(r.edgeNodeId()) && action.equals(r.action()) && "OK".equals(r.result()) && r.ts() > since).map(Event::ts).toList();
        }
    }

    final AtomicLong now = new AtomicLong(System.currentTimeMillis());
    FakeRegistry reg;
    KeyPair caKeys;
    X509Certificate ca;
    Issuer issuer;
    EnrollService svc;

    static KeyPair ec() {
        try {
            KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
            g.initialize(new ECGenParameterSpec("secp256r1"));
            return g.generateKeyPair();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    static byte[] csr(KeyPair kp, String subject, String sanUri) {
        try {
            var b = new JcaPKCS10CertificationRequestBuilder(new X500Name(subject), kp.getPublic());
            if (sanUri != null) {
                ExtensionsGenerator eg = new ExtensionsGenerator();
                eg.addExtension(Extension.subjectAlternativeName, false, new GeneralNames(new GeneralName(GeneralName.uniformResourceIdentifier, sanUri)));
                b.addAttribute(PKCSObjectIdentifiers.pkcs_9_at_extensionRequest, eg.generate());
            }
            byte[] der = b.build(new JcaContentSignerBuilder("SHA256withECDSA").build(kp.getPrivate())).getEncoded();
            return Base64.getMimeEncoder().encode(der); // RFC 7030: base64 본문
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @BeforeEach
    void setUp() throws Exception {
        caKeys = ec();
        X500Name name = new X500Name("CN=test CA");
        var b = new JcaX509v3CertificateBuilder(name, BigInteger.ONE, new Date(now.get() - DAY), new Date(now.get() + 3650 * DAY), name, caKeys.getPublic());
        b.addExtension(Extension.basicConstraints, true, new BasicConstraints(true));
        ca = new JcaX509CertificateConverter().getCertificate(b.build(new JcaContentSignerBuilder("SHA256withECDSA").build(caKeys.getPrivate())));
        issuer = new DevCaIssuer(ca, caKeys.getPrivate(), () -> Duration.ofDays(365));
        reg = new FakeRegistry();
        reg.edges.put(E, new Registry.Edge(E, G, "REGISTERED"));
        svc = new EnrollService(reg, issuer, now::get);
    }

    int status(Runnable r) {
        return assertThrows(EstException.class, r::run).status;
    }

    @Test
    void validTokenIssuesCertWithProfileFilledFromRegistry() throws Exception {
        String token = reg.addToken(E, now.get() + DAY);
        KeyPair kp = ec();
        X509Certificate c = svc.enroll(token, csr(kp, "CN=" + E, null), "10.0.0.1"); // C15는 CN만 넣는다
        c.verify(ca.getPublicKey());
        CertIdentity id = CertIdentity.from(c);
        assertEquals(G, id.group());
        assertEquals(E, id.id());
        assertTrue(c.getSubjectX500Principal().getName().contains("OU=" + G));
        assertEquals(List.of("1.3.6.1.5.5.7.3.2"), c.getExtendedKeyUsage()); // clientAuth
        assertEquals(-1, c.getBasicConstraints());
        long days = (c.getNotAfter().getTime() - c.getNotBefore().getTime()) / DAY;
        assertEquals(365, days);
        assertArrayEquals(kp.getPublic().getEncoded(), c.getPublicKey().getEncoded());
        assertEquals("ENROLLED", reg.edges.get(E).status());
        assertEquals(List.of("enroll:OK:200"), reg.events);
        // 토큰은 1회용
        byte[] again = csr(ec(), "CN=" + E, null);
        assertEquals(401, status(() -> svc.enroll(token, again, null)));
    }

    @Test
    void missingUnknownExpiredRevokedTokensAre401() {
        byte[] csr = csr(ec(), "CN=" + E, null);
        assertEquals(401, status(() -> svc.enroll(null, csr, null)));
        assertEquals(401, status(() -> svc.enroll("nope", csr, null)));
        String expired = reg.addToken(E, now.get() - 1);
        assertEquals(401, status(() -> svc.enroll(expired, csr, null)));
        String revoked = reg.addToken(E, now.get() + DAY);
        reg.tokens.computeIfPresent(EnrollService.tokenHash(revoked), (k, t) -> new Registry.Token(t.id(), t.edgeNodeId(), t.expiresAt(), null, now.get()));
        assertEquals(401, status(() -> svc.enroll(revoked, csr, null)));
        assertTrue(reg.certs.isEmpty());
        assertEquals(4, reg.events.size());
    }

    @Test
    void idMismatchIs403AndDoesNotBurnTheToken() {
        String token = reg.addToken(E, now.get() + DAY);
        byte[] otherCn = csr(ec(), "CN=WELD-EDGE-013", null);
        assertEquals(403, status(() -> svc.enroll(token, otherCn, null)));
        byte[] otherOu = csr(ec(), "CN=" + E + ",OU=HHI-D01-P99", null);
        assertEquals(403, status(() -> svc.enroll(token, otherOu, null)));
        byte[] otherSan = csr(ec(), "CN=" + E, "urn:iiot:" + G + ":WELD-EDGE-013");
        assertEquals(403, status(() -> svc.enroll(token, otherSan, null)));
        // 같은 토큰으로 올바른 CSR은 여전히 발급된다 (OU·SAN을 넣은 CSR도 허용)
        assertNotNull(svc.enroll(token, csr(ec(), "OU=" + G + ",CN=" + E, "urn:iiot:" + G + ":" + E), null));
    }

    @Test
    void secondEnrollWhileCertValidIs409() {
        svc.enroll(reg.addToken(E, now.get() + DAY), csr(ec(), "CN=" + E, null), null);
        String t2 = reg.addToken(E, now.get() + DAY);
        byte[] csr = csr(ec(), "CN=" + E, null);
        assertEquals(409, status(() -> svc.enroll(t2, csr, null)));
        assertNull(reg.tokens.get(EnrollService.tokenHash(t2)).usedAt());
    }

    @Test
    void pkiFailureIs503AndReleasesTheToken() {
        Issuer down = new Issuer() {
            public X509Certificate issue(Csr c, String e, String g) { throw new EstException(503, "PKI unreachable"); }
            public List<X509Certificate> caCertificates() { return List.of(); }
            public String mode() { return "pki"; }
        };
        EnrollService s = new EnrollService(reg, down, now::get);
        String token = reg.addToken(E, now.get() + DAY);
        byte[] csr = csr(ec(), "CN=" + E, null);
        assertEquals(503, status(() -> s.enroll(token, csr, null)));
        assertNull(reg.tokens.get(EnrollService.tokenHash(token)).usedAt());
        assertEquals("enroll:ERROR:503", reg.events.get(0));
    }

    @Test
    void reenrollNeedsClientCertSameIdAndNotRevoked() {
        X509Certificate first = svc.enroll(reg.addToken(E, now.get() + DAY), csr(ec(), "CN=" + E, null), null);
        byte[] csr = csr(ec(), "CN=" + E, null);
        assertEquals(401, status(() -> svc.reenroll(null, csr, null)));
        byte[] other = csr(ec(), "CN=WELD-EDGE-013", null);
        assertEquals(403, status(() -> svc.reenroll(first, other, null)));
        X509Certificate second = svc.reenroll(first, csr, null);
        assertNotEquals(first.getSerialNumber(), second.getSerialNumber());
        // 폐기된 인증서로 갱신 요청 → 거부 (S4-12)
        String serial = EnrollService.serialOf(first);
        reg.certs.computeIfPresent(serial, (k, c) -> new Registry.CertRow(k, c.edgeNodeId(), c.notAfter(), now.get()));
        assertEquals(403, status(() -> svc.reenroll(first, csr, null)));
        // 비활성 엣지
        reg.edges.put(E, new Registry.Edge(E, G, "DISABLED"));
        assertEquals(403, status(() -> svc.reenroll(second, csr, null)));
    }

    /** 점검 A-03: 접속 금지 중에는 살아 있는 인증서로도 갱신할 수 없고, 토큰 등록은 된다. */
    @Test
    void reenrollIsRefusedWhileEdgeIsBannedButTokenEnrollStillWorks() {
        X509Certificate first = svc.enroll(reg.addToken(E, now.get() + DAY), csr(ec(), "CN=" + E, null), null);
        reg.banned.add(E);
        int certs = reg.certs.size();
        EstException ex = assertThrows(EstException.class, () -> svc.reenroll(first, csr(ec(), "CN=" + E, null), "10.0.0.7"));
        assertEquals(403, ex.status);
        assertEquals("reenroll:BANNED:403", reg.events.get(reg.events.size() - 1));
        assertEquals("10.0.0.7", reg.rows.get(reg.rows.size() - 1).remoteAddr());
        assertEquals(certs, reg.certs.size()); // 새 인증서가 나가지 않았다
        // 재발급 흐름: 콘솔이 옛 인증서를 폐기하고 새 토큰을 낸다 → simpleenroll은 금지 중에도 된다
        reg.certs.replaceAll((k, v) -> new Registry.CertRow(v.serial(), v.edgeNodeId(), v.notAfter(), now.get()));
        X509Certificate fresh = svc.enroll(reg.addToken(E, now.get() + DAY), csr(ec(), "CN=" + E, null), null);
        assertEquals(403, status(() -> svc.reenroll(fresh, csr(ec(), "CN=" + E, null), null))); // 콘솔 sweep이 풀기 전까지는 여전히 거부
        // 금지가 풀리면 갱신이 다시 된다
        reg.banned.clear();
        assertNotNull(svc.reenroll(fresh, csr(ec(), "CN=" + E, null), null));
    }

    @Test
    void badCsrIs400AndPkcs7CarriesTheCert() throws Exception {
        String token = reg.addToken(E, now.get() + DAY);
        assertEquals(400, status(() -> svc.enroll(token, "not a csr".getBytes(), null)));
        X509Certificate c = svc.enroll(token, csr(ec(), "CN=" + E, null), null);
        CMSSignedData p7 = new CMSSignedData(EstController.certsOnly(List.of(c)));
        assertEquals(1, p7.getCertificates().getMatches(null).size());
        assertEquals(0, p7.getSignerInfos().size());
    }

    @Test
    void tokenUseIsRecordedWithSourceIpAndCsrKeyFingerprint() throws Exception {
        String token = reg.addToken(E, now.get() + DAY);
        KeyPair kp = ec();
        svc.enroll(token, csr(kp, "CN=" + E, null), "10.20.30.40");
        Registry.Event ev = reg.rows.get(0);
        assertEquals("enroll", ev.action());
        assertEquals("10.20.30.40", ev.remoteAddr());
        assertNotNull(ev.tokenId());
        String fp = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(kp.getPublic().getEncoded()));
        assertEquals(fp, ev.keyFp());
        // 거부된 시도에도 토큰 ID·지문이 남는다 (CN 불일치)
        String t2 = reg.addToken(E, now.get() + DAY);
        KeyPair other = ec();
        byte[] bad = csr(other, "CN=WELD-EDGE-013", null);
        assertEquals(403, status(() -> svc.enroll(t2, bad, "10.20.30.41")));
        Registry.Event denied = reg.rows.get(1);
        assertEquals("DENIED", denied.result());
        assertNotNull(denied.tokenId());
        assertEquals(java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(other.getPublic().getEncoded())), denied.keyFp());
    }

    @Test
    void reenrollMarksReplacedCertificate() {
        X509Certificate first = svc.enroll(reg.addToken(E, now.get() + DAY), csr(ec(), "CN=" + E, null), null);
        X509Certificate second = svc.reenroll(first, csr(ec(), "CN=" + E, null), "10.0.0.9");
        assertEquals(EnrollService.serialOf(second), reg.replaced.get(EnrollService.serialOf(first)));
        Registry.Event rep = reg.rows.stream().filter(r -> r.action().equals("replace")).findFirst().orElseThrow();
        assertEquals(EnrollService.serialOf(first), rep.replacedSerial());
        assertEquals(EnrollService.serialOf(second), rep.serial());
    }

    @Test
    void fourthReenrollWithinAnHourIs429WithRetryAfter() {
        X509Certificate cur = svc.enroll(reg.addToken(E, now.get() + DAY), csr(ec(), "CN=" + E, null), null);
        long t0 = now.get();
        for (int i = 0; i < 3; i++) {
            now.set(t0 + i * 60_000L); // 0, 1, 2분
            cur = svc.reenroll(cur, csr(ec(), "CN=" + E, null), null);
        }
        now.set(t0 + 10 * 60_000L); // 10분
        X509Certificate last = cur;
        byte[] c = csr(ec(), "CN=" + E, null);
        EstException ex = assertThrows(EstException.class, () -> svc.reenroll(last, c, null));
        assertEquals(429, ex.status);
        assertEquals(50 * 60, ex.retryAfterSec); // 첫 갱신(0분)이 창에서 빠지는 60분까지
        assertEquals("reenroll:DENIED:429", reg.events.get(reg.events.size() - 1));
        int certs = reg.certs.size();
        // 거부는 횟수에 들어가지 않고, 창이 지나면 다시 된다
        now.set(t0 + 60 * 60_000L + 1);
        assertNotNull(svc.reenroll(last, c, null));
        assertEquals(certs + 1, reg.certs.size());
    }

    @Test
    void rateLimitRule() {
        long h = RenewRateLimit.WINDOW_MS;
        assertEquals(0, RenewRateLimit.retryAfterSeconds(List.of(), 10 * h));
        assertEquals(0, RenewRateLimit.retryAfterSeconds(List.of(10 * h - 1000, 10 * h - 2000), 10 * h));
        assertEquals(1, RenewRateLimit.retryAfterSeconds(List.of(9 * h + 1, 9 * h + 2000, 9 * h + 3000), 10 * h));
        // 창 밖(정확히 1시간 전)은 세지 않는다
        assertEquals(0, RenewRateLimit.retryAfterSeconds(List.of(9 * h, 9 * h + 2000, 9 * h + 3000), 10 * h));
    }

    @Test
    void devModeIsRefusedOutsideDevInstall() {
        assertThrows(IllegalStateException.class, () -> new EstProperties(G, new EstProperties.Ra("dev", null, "prod", "c", "k"), 365, null));
        EstProperties p = new EstProperties(G, new EstProperties.Ra("dev", null, "dev", "c", "k"), 365, Duration.ofMinutes(10));
        assertEquals(Duration.ofMinutes(10), p.validity());
        assertEquals(Duration.ofDays(365), new EstProperties(G, new EstProperties.Ra("pki", "https://pki", "prod", "c", "k"), 365, Duration.ofMinutes(10)).validity());
    }

    // ---------------------------------------------------------------- 등록 코드 (코드 → 꾸러미 → 토큰 등록)

    static int codeStatus(Runnable r) {
        return assertThrows(EstException.class, r::run).status;
    }

    @Test
    void enrollCodeIsExchangedForPackAndClosedOnceCertIssued() {
        EnrollCodes codes = new EnrollCodes(reg, now::get);
        reg.addCode("K7QF2M9P", E, now.get() + DAY);
        String old = reg.addToken(E, now.get() + DAY);

        // 사람이 친 모양(소문자, 줄표, 공백)도 같은 코드다
        Map<String, Object> pack = codes.redeem(" k7qf-2m9p ", "10.0.0.7");
        assertEquals(E, pack.get("edgeNodeId"));
        assertEquals("https://est.p03.local:8443", pack.get("ra"));
        assertEquals(now.get() + DAY, pack.get("expiresAt"));
        String token = (String) pack.get("token");
        assertNotNull(token);
        // 이전 미사용 토큰은 무효, 새 토큰으로 발급된다
        assertEquals(401, codeStatus(() -> svc.enroll(old, csr(ec(), "CN=" + E, null), null)));
        assertNotNull(svc.enroll(token, csr(ec(), "CN=" + E, null), "10.0.0.7"));
        // 인증서가 나가면 코드는 닫힌다
        assertEquals(401, codeStatus(() -> codes.redeem("K7QF-2M9P", "10.0.0.7")));
        assertTrue(reg.events.contains("code:OK:200"));
    }

    @Test
    void enrollCodeCanBeRetriedUntilLimitAndRejectsExpiredOrAlreadyEnrolled() {
        EnrollCodes codes = new EnrollCodes(reg, now::get);
        reg.addCode("AAAA2222", E, now.get() + DAY);
        String first = (String) codes.redeem("AAAA-2222", "10.0.0.7").get("token");
        for (int i = 1; i < EnrollCodes.MAX_REDEEMS; i++) assertNotEquals(first, codes.redeem("AAAA-2222", "10.0.0.7").get("token"));
        assertEquals(401, codeStatus(() -> codes.redeem("AAAA-2222", "10.0.0.7"))); // 상한
        assertEquals(401, codeStatus(() -> svc.enroll(first, csr(ec(), "CN=" + E, null), null))); // 다시 교환하면 앞 토큰은 무효

        reg.addCode("BBBB3333", E, now.get() - 1);
        assertEquals(401, codeStatus(() -> codes.redeem("BBBB3333", "10.0.0.8"))); // 만료

        reg.addCode("CCCC4444", E, now.get() + DAY);
        svc.enroll(reg.addToken(E, now.get() + DAY), csr(ec(), "CN=" + E, null), null);
        reg.addCode("DDDD5555", E, now.get() + DAY);
        assertEquals(409, codeStatus(() -> codes.redeem("DDDD5555", "10.0.0.8"))); // 이미 유효한 인증서

        reg.edges.put("WELD-EDGE-013", new Registry.Edge("WELD-EDGE-013", G, "DISABLED"));
        reg.addCode("EEEE6666", "WELD-EDGE-013", now.get() + DAY);
        assertEquals(403, codeStatus(() -> codes.redeem("EEEE6666", "10.0.0.8")));
    }

    @Test
    void wrongEnrollCodesAreRateLimitedPerRemoteAddress() {
        EnrollCodes codes = new EnrollCodes(reg, now::get);
        reg.addCode("K7QF2M9P", E, now.get() + DAY);
        for (int i = 0; i < EnrollCodes.FAIL_LIMIT; i++) assertEquals(401, codeStatus(() -> codes.redeem("ZZZZ9999", "10.0.0.66")));
        EstException ex = assertThrows(EstException.class, () -> codes.redeem("K7QF2M9P", "10.0.0.66")); // 맞는 코드도 잠긴 동안은 안 된다
        assertEquals(429, ex.status);
        assertTrue(ex.retryAfterSec > 0);
        assertNotNull(codes.redeem("K7QF2M9P", "10.0.0.7").get("token")); // 다른 주소는 영향 없다
        now.addAndGet(EnrollCodes.FAIL_WINDOW_MS + 1);
        assertNotNull(codes.redeem("K7QF2M9P", "10.0.0.66").get("token"));
    }
}
