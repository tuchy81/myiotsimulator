package com.myiot.site.testkit.edgestub;

import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import javax.net.ssl.KeyManagerFactory;

/** 엣지 1대의 클라이언트 인증서와 키 (스펙 00 §7 프로파일). 스텁은 키를 메모리에만 둔다. */
public record EdgeCredentials(X509Certificate cert, PrivateKey key) {
    private static final char[] PASS = "changeit".toCharArray();

    public KeyManagerFactory keyManagerFactory() throws Exception {
        KeyStore ks = KeyStore.getInstance("PKCS12");
        ks.load(null, null);
        ks.setKeyEntry("client", key, PASS, new Certificate[] {cert});
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(ks, PASS);
        return kmf;
    }
}
