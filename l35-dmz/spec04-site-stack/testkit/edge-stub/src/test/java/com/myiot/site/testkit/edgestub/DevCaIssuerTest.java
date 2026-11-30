package com.myiot.site.testkit.edgestub;

import static org.assertj.core.api.Assertions.assertThat;

import com.myiot.contracts.tls.CertIdentity;
import java.math.BigInteger;
import java.security.KeyPair;
import java.security.cert.X509Certificate;
import java.util.Date;
import java.util.List;
import org.bouncycastle.asn1.pkcs.PKCSObjectIdentifiers;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.BasicConstraints;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.Extensions;
import org.bouncycastle.asn1.x509.GeneralNames;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.bouncycastle.operator.jcajce.JcaContentVerifierProviderBuilder;
import org.bouncycastle.pkcs.PKCS10CertificationRequest;
import org.junit.jupiter.api.Test;

class DevCaIssuerTest {
    private static final String G = "HHI-D01-P03";
    private static final String E = "STUB-EDGE-007";

    private static DevCaIssuer issuer(KeyPair ca) throws Exception {
        X500Name name = new X500Name("CN=test-ca");
        var b = new JcaX509v3CertificateBuilder(name, BigInteger.ONE, new Date(System.currentTimeMillis() - 1000),
                new Date(System.currentTimeMillis() + 86_400_000L), name, ca.getPublic());
        b.addExtension(Extension.basicConstraints, true, new BasicConstraints(true));
        X509Certificate cert = new JcaX509CertificateConverter()
                .getCertificate(b.build(new JcaContentSignerBuilder("SHA256withECDSA").build(ca.getPrivate())));
        return new DevCaIssuer(cert, ca.getPrivate());
    }

    @Test
    void issuedCertificateFollowsEdgeProfile() throws Exception {
        KeyPair ca = DevCaIssuer.newKeyPair();
        EdgeCredentials c = issuer(ca).issue(G, E);
        X509Certificate cert = c.cert();

        cert.verify(ca.getPublic());
        cert.checkValidity();
        // Subject CN={E}, OU={G} (스펙 00 §7)
        assertThat(CertIdentity.commonName(cert)).isEqualTo(E);
        assertThat(cert.getSubjectX500Principal().getName()).contains("CN=" + E).contains("OU=" + G);
        // SAN URI urn:iiot:{G}:{E}
        assertThat(cert.getSubjectAlternativeNames()).hasSize(1);
        List<?> san = cert.getSubjectAlternativeNames().iterator().next();
        assertThat(san.get(0)).isEqualTo(6);
        assertThat(san.get(1)).isEqualTo("urn:iiot:" + G + ":" + E);
        CertIdentity id = CertIdentity.from(cert);
        assertThat(id.group()).isEqualTo(G);
        assertThat(id.id()).isEqualTo(E);
        // EKU clientAuth, CA 아님, EC P-256, 365일
        assertThat(cert.getExtendedKeyUsage()).containsExactly("1.3.6.1.5.5.7.3.2");
        assertThat(cert.getBasicConstraints()).isEqualTo(-1);
        assertThat(cert.getPublicKey().getAlgorithm()).isEqualTo("EC");
        assertThat(((java.security.interfaces.ECPublicKey) cert.getPublicKey()).getParams().getOrder().bitLength()).isEqualTo(256);
        long days = (cert.getNotAfter().getTime() - System.currentTimeMillis()) / 86_400_000L;
        assertThat(days).isBetween(363L, 365L);
        // mTLS에 쓸 수 있는 키 저장소가 만들어진다
        assertThat(c.keyManagerFactory().getKeyManagers()).isNotEmpty();
    }

    @Test
    void csrCarriesSubjectAndSanExtensionRequest() throws Exception {
        KeyPair kp = DevCaIssuer.newKeyPair();
        PKCS10CertificationRequest csr = new PKCS10CertificationRequest(EstEnroller.csr(G, E, kp).getEncoded());
        assertThat(csr.isSignatureValid(new JcaContentVerifierProviderBuilder().build(kp.getPublic()))).isTrue();
        assertThat(csr.getSubject()).isEqualTo(DevCaIssuer.subject(G, E));
        var attrs = csr.getAttributes(PKCSObjectIdentifiers.pkcs_9_at_extensionRequest);
        assertThat(attrs).hasSize(1);
        Extensions ext = Extensions.getInstance(attrs[0].getAttrValues().getObjectAt(0));
        GeneralNames names = GeneralNames.fromExtensions(ext, Extension.subjectAlternativeName);
        assertThat(names.getNames()[0].getName().toString()).isEqualTo("urn:iiot:" + G + ":" + E);
    }

    @Test
    void tokenSpecParsing() {
        assertThat(CertProvider.tokens("E1=token1, E2=token2")).containsEntry("E1", "token1").containsEntry("E2", "token2").hasSize(2);
        assertThat(CertProvider.tokens("")).isEmpty();
        assertThat(CertProvider.tokens(null)).isEmpty();
    }

    @Test
    void backoffStaysWithinJitterBounds() {
        for (int i = 0; i < 200; i++) {
            assertThat(EdgeConnection.backoffMs(0)).isBetween(800L, 1200L);
            assertThat(EdgeConnection.backoffMs(3)).isBetween(6400L, 9600L);
            assertThat(EdgeConnection.backoffMs(20)).isBetween(48_000L, 72_000L);
        }
    }
}
