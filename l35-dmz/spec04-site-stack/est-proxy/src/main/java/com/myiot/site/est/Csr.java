package com.myiot.site.est;

import java.nio.charset.StandardCharsets;
import java.security.PublicKey;
import java.security.interfaces.ECPublicKey;
import java.util.Base64;
import org.bouncycastle.asn1.pkcs.PKCSObjectIdentifiers;
import org.bouncycastle.asn1.x500.RDN;
import org.bouncycastle.asn1.x500.style.BCStyle;
import org.bouncycastle.asn1.x500.style.IETFUtils;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.Extensions;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.asn1.x509.GeneralNames;
import org.bouncycastle.operator.jcajce.JcaContentVerifierProviderBuilder;
import org.bouncycastle.pkcs.PKCS10CertificationRequest;
import org.bouncycastle.pkcs.jcajce.JcaPKCS10CertificationRequest;

/** PKCS#10 CSR에서 검사에 쓰는 값만 꺼낸다. ou·sanUri는 CSR에 없으면 null (C15는 최초 등록 때 CN만 넣는다). */
public record Csr(String cn, String ou, String sanUri, PublicKey publicKey, byte[] der) {

    /** RFC 7030 본문(base64 DER), PEM, DER 바이너리를 모두 받는다. 형식·서명 오류는 EstException(400). */
    public static Csr parse(byte[] body) {
        try {
            byte[] der = decode(body);
            JcaPKCS10CertificationRequest req = new JcaPKCS10CertificationRequest(new PKCS10CertificationRequest(der));
            if (!req.isSignatureValid(new JcaContentVerifierProviderBuilder().build(req.getSubjectPublicKeyInfo()))) {
                throw new EstException(400, "CSR signature invalid (proof of possession failed)");
            }
            String cn = rdn(req, true);
            String ou = rdn(req, false);
            String san = null;
            for (var attr : req.getAttributes(PKCSObjectIdentifiers.pkcs_9_at_extensionRequest)) {
                Extensions exts = Extensions.getInstance(attr.getAttrValues().getObjectAt(0));
                Extension e = exts.getExtension(Extension.subjectAlternativeName);
                if (e == null) continue;
                for (GeneralName gn : GeneralNames.getInstance(e.getParsedValue()).getNames()) {
                    if (gn.getTagNo() == GeneralName.uniformResourceIdentifier) san = gn.getName().toString();
                }
            }
            return new Csr(cn, ou, san, req.getPublicKey(), der);
        } catch (EstException e) {
            throw e;
        } catch (Exception e) {
            throw new EstException(400, "CSR unreadable: " + e.getMessage());
        }
    }

    public boolean isP256() {
        return publicKey instanceof ECPublicKey ec && ec.getParams().getCurve().getField().getFieldSize() == 256;
    }

    private static String rdn(PKCS10CertificationRequest req, boolean cn) {
        RDN[] r = req.getSubject().getRDNs(cn ? BCStyle.CN : BCStyle.OU);
        return r.length == 0 ? null : IETFUtils.valueToString(r[0].getFirst().getValue());
    }

    static byte[] decode(byte[] body) {
        if (body == null || body.length == 0) throw new EstException(400, "empty CSR");
        if (body[0] == 0x30) return body; // DER SEQUENCE
        String s = new String(body, StandardCharsets.US_ASCII);
        s = s.replaceAll("-----(BEGIN|END)[A-Z ]*CERTIFICATE REQUEST-----", "").replaceAll("\\s", "");
        return Base64.getDecoder().decode(s);
    }
}
