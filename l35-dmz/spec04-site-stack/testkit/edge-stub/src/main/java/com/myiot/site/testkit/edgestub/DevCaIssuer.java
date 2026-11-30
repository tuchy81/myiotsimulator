package com.myiot.site.testkit.edgestub;

import com.myiot.contracts.IdRules;
import com.myiot.contracts.tls.CertIdentity;
import java.math.BigInteger;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.security.spec.ECGenParameterSpec;
import java.util.Date;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x500.X500NameBuilder;
import org.bouncycastle.asn1.x500.style.BCStyle;
import org.bouncycastle.asn1.x509.BasicConstraints;
import org.bouncycastle.asn1.x509.ExtendedKeyUsage;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.asn1.x509.GeneralNames;
import org.bouncycastle.asn1.x509.KeyPurposeId;
import org.bouncycastle.asn1.x509.KeyUsage;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509ExtensionUtils;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;

/**
 * 개발 CA 키로 엣지 인증서를 바로 발급한다 (STUB_CERT_MODE=ca, 개발 환경 전용).
 * 프로파일은 스펙 00 §7: Subject CN={E}, OU={G} / SAN URI urn:iiot:{G}:{E} / ECDSA P-256 / clientAuth / 365일.
 */
public final class DevCaIssuer {
    private static final SecureRandom RANDOM = new SecureRandom();

    private final X509Certificate caCert;
    private final PrivateKey caKey;

    public DevCaIssuer(X509Certificate caCert, PrivateKey caKey) {
        this.caCert = caCert;
        this.caKey = caKey;
    }

    public static KeyPair newKeyPair() throws Exception {
        KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
        g.initialize(new ECGenParameterSpec("secp256r1"), RANDOM);
        return g.generateKeyPair();
    }

    public static X500Name subject(String group, String edge) {
        IdRules.requireNodeId(group, "group");
        IdRules.requireNodeId(edge, "edgeNodeId");
        return new X500NameBuilder(BCStyle.INSTANCE).addRDN(BCStyle.CN, edge).addRDN(BCStyle.OU, group).build();
    }

    public static GeneralNames san(String group, String edge) {
        return new GeneralNames(new GeneralName(GeneralName.uniformResourceIdentifier, CertIdentity.sanUri(group, edge)));
    }

    public EdgeCredentials issue(String group, String edge) throws Exception {
        KeyPair kp = newKeyPair();
        long now = System.currentTimeMillis();
        JcaX509ExtensionUtils ext = new JcaX509ExtensionUtils();
        JcaX509v3CertificateBuilder b = new JcaX509v3CertificateBuilder(
                caCert, new BigInteger(120, RANDOM).add(BigInteger.ONE),
                new Date(now - 300_000L), new Date(now + 365L * 86_400_000L),
                subject(group, edge), kp.getPublic());
        b.addExtension(Extension.basicConstraints, true, new BasicConstraints(false));
        b.addExtension(Extension.keyUsage, true, new KeyUsage(KeyUsage.digitalSignature));
        b.addExtension(Extension.extendedKeyUsage, false, new ExtendedKeyUsage(KeyPurposeId.id_kp_clientAuth));
        b.addExtension(Extension.subjectAlternativeName, false, san(group, edge));
        b.addExtension(Extension.subjectKeyIdentifier, false, ext.createSubjectKeyIdentifier(kp.getPublic()));
        b.addExtension(Extension.authorityKeyIdentifier, false, ext.createAuthorityKeyIdentifier(caCert));
        X509Certificate cert = new JcaX509CertificateConverter()
                .getCertificate(b.build(new JcaContentSignerBuilder("SHA256withECDSA").build(caKey)));
        return new EdgeCredentials(cert, kp.getPrivate());
    }
}
