package com.myiot.hub.registry;

import com.myiot.contracts.tls.Pem;
import com.myiot.hub.common.HubProperties;
import java.io.StringWriter;
import java.math.BigInteger;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.security.spec.ECGenParameterSpec;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.BasicConstraints;
import org.bouncycastle.asn1.x509.ExtendedKeyUsage;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.asn1.x509.GeneralNames;
import org.bouncycastle.asn1.x509.KeyPurposeId;
import org.bouncycastle.asn1.x509.KeyUsage;
import org.bouncycastle.cert.X509v3CertificateBuilder;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509ExtensionUtils;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.openssl.jcajce.JcaPEMWriter;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.springframework.stereotype.Component;

/**
 * 허브 내장 dev CA (MVP의 사내 PKI 대체, 00-overview §7). 키는 서버에서 만들어 1회 내려주고 저장하지 않는다.
 * 2차에 CSR 기반 사내 PKI 연동으로 교체한다.
 */
@Component
public class CertificateIssuer {
    public enum Usage { CLIENT, SERVER }

    public record Issued(String serial, String certPem, String keyPem, String caPem, Instant notBefore, Instant notAfter) {}

    private static final SecureRandom RND = new SecureRandom();
    private final HubProperties props;

    public CertificateIssuer(HubProperties props) {
        this.props = props;
    }

    /** san: "URI:urn:..." 또는 "DNS:host" 목록. */
    public Issued issue(String cn, Usage usage, Duration validity, String... san) throws Exception {
        X509Certificate ca = Pem.certificate(Path.of(props.caCert()));
        PrivateKey caKey = Pem.privateKey(Path.of(props.caKey()));

        KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
        g.initialize(new ECGenParameterSpec("secp256r1"), RND);
        KeyPair kp = g.generateKeyPair();

        Instant nb = Instant.now().minusSeconds(60);
        Instant na = nb.plus(validity);
        BigInteger serial = new BigInteger(128, RND);
        X509v3CertificateBuilder b = new JcaX509v3CertificateBuilder(
                ca, serial, Date.from(nb), Date.from(na), new X500Name("O=myiotsimulator,CN=" + cn), kp.getPublic());
        JcaX509ExtensionUtils ext = new JcaX509ExtensionUtils();
        b.addExtension(Extension.basicConstraints, false, new BasicConstraints(false));
        b.addExtension(Extension.keyUsage, true, new KeyUsage(KeyUsage.digitalSignature | KeyUsage.keyAgreement));
        b.addExtension(Extension.extendedKeyUsage, false,
                new ExtendedKeyUsage(usage == Usage.SERVER ? KeyPurposeId.id_kp_serverAuth : KeyPurposeId.id_kp_clientAuth));
        b.addExtension(Extension.subjectKeyIdentifier, false, ext.createSubjectKeyIdentifier(kp.getPublic()));
        b.addExtension(Extension.authorityKeyIdentifier, false, ext.createAuthorityKeyIdentifier(ca));
        GeneralName[] names = new GeneralName[san.length];
        for (int i = 0; i < san.length; i++) {
            String s = san[i];
            if (s.startsWith("URI:")) names[i] = new GeneralName(GeneralName.uniformResourceIdentifier, s.substring(4));
            else if (s.startsWith("DNS:")) names[i] = new GeneralName(GeneralName.dNSName, s.substring(4));
            else throw new IllegalArgumentException("unsupported SAN " + s);
        }
        if (names.length > 0) b.addExtension(Extension.subjectAlternativeName, false, new GeneralNames(names));

        X509Certificate cert = new JcaX509CertificateConverter()
                .getCertificate(b.build(new JcaContentSignerBuilder("SHA256withECDSA").build(caKey)));
        return new Issued(serial.toString(16), pem(cert), pkcs8(kp.getPrivate()), pem(ca), nb, na);
    }

    private static String pem(Object o) throws Exception {
        StringWriter w = new StringWriter();
        try (JcaPEMWriter pw = new JcaPEMWriter(w)) {
            pw.writeObject(o);
        }
        return w.toString();
    }

    /** contracts Pem이 읽는 PKCS#8 "BEGIN PRIVATE KEY" 형식. */
    private static String pkcs8(PrivateKey k) {
        return "-----BEGIN PRIVATE KEY-----\n" + Base64.getMimeEncoder(64, "\n".getBytes()).encodeToString(k.getEncoded())
                + "\n-----END PRIVATE KEY-----\n";
    }
}
