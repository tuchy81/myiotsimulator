package com.myiot.contracts.tls;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

/** PEM 읽기. 개인키는 PKCS#8("BEGIN PRIVATE KEY")만 지원한다(EC, RSA, Ed25519). */
public final class Pem {
    private Pem() {}

    public static List<X509Certificate> certificates(Path p) throws IOException, GeneralSecurityException {
        CertificateFactory cf = CertificateFactory.getInstance("X.509");
        List<X509Certificate> out = new ArrayList<>();
        for (var c : cf.generateCertificates(new ByteArrayInputStream(Files.readAllBytes(p)))) out.add((X509Certificate) c);
        if (out.isEmpty()) throw new GeneralSecurityException("no certificate in " + p);
        return out;
    }

    public static X509Certificate certificate(Path p) throws IOException, GeneralSecurityException {
        return certificates(p).get(0);
    }

    public static PrivateKey privateKey(Path p) throws IOException, GeneralSecurityException {
        byte[] der = der(Files.readString(p), "PRIVATE KEY");
        PKCS8EncodedKeySpec spec = new PKCS8EncodedKeySpec(der);
        for (String alg : new String[] {"EC", "Ed25519", "RSA"}) {
            try {
                return KeyFactory.getInstance(alg).generatePrivate(spec);
            } catch (GeneralSecurityException ignored) {
                // 다음 알고리즘 시도
            }
        }
        throw new GeneralSecurityException("unsupported private key in " + p + " (PKCS#8 EC/Ed25519/RSA expected)");
    }

    public static PublicKey ed25519PublicKey(Path p) throws IOException, GeneralSecurityException {
        return KeyFactory.getInstance("Ed25519").generatePublic(new X509EncodedKeySpec(der(Files.readString(p), "PUBLIC KEY")));
    }

    public static PrivateKey ed25519PrivateKey(Path p) throws IOException, GeneralSecurityException {
        return KeyFactory.getInstance("Ed25519").generatePrivate(new PKCS8EncodedKeySpec(der(Files.readString(p), "PRIVATE KEY")));
    }

    static byte[] der(String pem, String label) throws GeneralSecurityException {
        String begin = "-----BEGIN " + label + "-----";
        int i = pem.indexOf(begin);
        int j = pem.indexOf("-----END " + label + "-----");
        if (i < 0 || j < 0) throw new GeneralSecurityException("PEM block '" + label + "' not found");
        return Base64.getMimeDecoder().decode(pem.substring(i + begin.length(), j));
    }
}
