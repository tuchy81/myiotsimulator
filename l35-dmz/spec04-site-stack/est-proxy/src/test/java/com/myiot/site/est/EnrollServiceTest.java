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
        public boolean hasValidCert(String edge, long now) {
            return certs.values().stream().anyMatch(c -> c.edgeNodeId().equals(edge) && c.revokedAt() == null && c.notAfter() > now);
        }
        public CertRow findCert(String serial) { return certs.get(serial); }
        public void saveCert(String serial, String edge, String subject, long nb, long na, String via) { certs.put(serial, new CertRow(serial, edge, na, null)); }
        public void markEnrolled(String edge) { edges.computeIfPresent(edge, (k, v) -> new Edge(k, v.groupId(), "ENROLLED")); }
        public void recordEvent(long ts, String edge, String action, String result, int status, String reason, String serial, Long na, String remote) {
            events.add(action + ":" + result + ":" + status);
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
    void devModeIsRefusedOutsideDevInstall() {
        assertThrows(IllegalStateException.class, () -> new EstProperties(G, new EstProperties.Ra("dev", null, "prod", "c", "k"), 365, null));
        EstProperties p = new EstProperties(G, new EstProperties.Ra("dev", null, "dev", "c", "k"), 365, Duration.ofMinutes(10));
        assertEquals(Duration.ofMinutes(10), p.validity());
        assertEquals(Duration.ofDays(365), new EstProperties(G, new EstProperties.Ra("pki", "https://pki", "prod", "c", "k"), 365, Duration.ofMinutes(10)).validity());
    }
}
