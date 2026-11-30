package com.myiot.site.est;

import com.myiot.contracts.tls.CertIdentity;
import com.myiot.contracts.tls.Pem;
import java.math.BigInteger;
import java.nio.file.Path;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.List;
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
 * 개발 모드 발급기: shared/dev-pki의 CA 키로 서명한다 (스펙 04 §6 개발 모드).
 * 프로파일 (스펙 00 §7): Subject CN={edge}, OU={group} / SAN URI urn:iiot:{G}:{E} / clientAuth / 365일.
 * RDN 순서는 dev-pki 스크립트와 같게 OU, CN 순으로 인코딩한다(RFC 2253 표기로 "CN=…,OU=…").
 */
public class DevCaIssuer implements Issuer {
    private final X509Certificate caCert;
    private final PrivateKey caKey;
    private final java.util.function.Supplier<Duration> validity;
    private final SecureRandom random = new SecureRandom();

    public DevCaIssuer(Path caCert, Path caKey, java.util.function.Supplier<Duration> validity) throws Exception {
        this(Pem.certificate(caCert), Pem.privateKey(caKey), validity);
    }

    public DevCaIssuer(X509Certificate caCert, PrivateKey caKey, java.util.function.Supplier<Duration> validity) {
        this.caCert = caCert;
        this.caKey = caKey;
        this.validity = validity;
    }

    @Override
    public X509Certificate issue(Csr csr, String edge, String group) {
        try {
            Instant now = Instant.now();
            X500Name subject = new X500NameBuilder(BCStyle.INSTANCE).addRDN(BCStyle.OU, group).addRDN(BCStyle.CN, edge).build();
            BigInteger serial = new BigInteger(127, random).add(BigInteger.ONE);
            JcaX509v3CertificateBuilder b = new JcaX509v3CertificateBuilder(caCert, serial,
                    Date.from(now.minusSeconds(60)), Date.from(now.plus(validity.get())), subject, csr.publicKey());
            JcaX509ExtensionUtils u = new JcaX509ExtensionUtils();
            b.addExtension(Extension.basicConstraints, true, new BasicConstraints(false));
            b.addExtension(Extension.keyUsage, true, new KeyUsage(KeyUsage.digitalSignature | KeyUsage.keyAgreement));
            b.addExtension(Extension.extendedKeyUsage, false, new ExtendedKeyUsage(KeyPurposeId.id_kp_clientAuth));
            b.addExtension(Extension.subjectAlternativeName, false,
                    new GeneralNames(new GeneralName(GeneralName.uniformResourceIdentifier, CertIdentity.sanUri(group, edge))));
            b.addExtension(Extension.subjectKeyIdentifier, false, u.createSubjectKeyIdentifier(csr.publicKey()));
            b.addExtension(Extension.authorityKeyIdentifier, false, u.createAuthorityKeyIdentifier(caCert));
            String alg = caKey.getAlgorithm().equals("RSA") ? "SHA256withRSA" : "SHA256withECDSA";
            return new JcaX509CertificateConverter().getCertificate(b.build(new JcaContentSignerBuilder(alg).build(caKey)));
        } catch (Exception e) {
            throw new EstException(503, "dev CA signing failed: " + e.getMessage());
        }
    }

    @Override
    public List<X509Certificate> caCertificates() {
        return List.of(caCert);
    }

    @Override
    public String mode() {
        return "dev";
    }
}
