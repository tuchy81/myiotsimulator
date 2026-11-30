package com.myiot.contracts.tls;

import com.myiot.contracts.IdRules;
import java.nio.file.Path;
import java.security.cert.X509Certificate;
import java.util.Collection;
import java.util.List;
import javax.naming.ldap.LdapName;
import javax.naming.ldap.Rdn;

/**
 * 인증서에서 얻는 식별자. SAN URI {@code urn:iiot:{G}:{E}}가 {G}·{E}의 유일한 원천이다(컨셉 식별자 흐름 ②).
 */
public record CertIdentity(String group, String id, String commonName) {
    public static final String URN_PREFIX = "urn:iiot:";

    public static String sanUri(String group, String id) {
        return URN_PREFIX + group + ":" + id;
    }

    public static CertIdentity fromFile(Path certPem) throws Exception {
        return from(Pem.certificate(certPem));
    }

    /** SAN URI가 없거나 형식이 틀리거나 CN과 id가 다르면 IllegalStateException. */
    public static CertIdentity from(X509Certificate cert) throws Exception {
        String cn = commonName(cert);
        Collection<List<?>> sans = cert.getSubjectAlternativeNames();
        if (sans != null) {
            for (List<?> san : sans) {
                if (Integer.valueOf(6).equals(san.get(0))) { // 6 = uniformResourceIdentifier
                    String uri = String.valueOf(san.get(1));
                    if (!uri.startsWith(URN_PREFIX)) continue;
                    String[] p = uri.substring(URN_PREFIX.length()).split(":", -1);
                    if (p.length != 2 || !IdRules.isNodeId(p[0]) || !validId(p[1])) {
                        throw new IllegalStateException("malformed SAN URI " + uri);
                    }
                    if (!p[1].equals(cn)) throw new IllegalStateException("CN " + cn + " does not match SAN id " + p[1]);
                    return new CertIdentity(p[0], p[1], cn);
                }
            }
        }
        throw new IllegalStateException("certificate has no SAN URI " + URN_PREFIX + "{G}:{E}");
    }

    /** 엣지 ID 또는 bridge-{G}, site-admin-{G} 같은 서비스 ID. */
    private static boolean validId(String s) {
        return IdRules.isNodeId(s) || s.matches("^[a-z-]+-[A-Z0-9-]{1,32}$");
    }

    public static String commonName(X509Certificate cert) throws Exception {
        for (Rdn rdn : new LdapName(cert.getSubjectX500Principal().getName()).getRdns()) {
            if ("CN".equalsIgnoreCase(rdn.getType())) return String.valueOf(rdn.getValue());
        }
        return null;
    }
}
