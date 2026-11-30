package com.myiot.site.est;

import java.security.cert.X509Certificate;
import java.util.List;

/** 서명 주체. C20은 발급 권한이 없다: pki 모드는 사내 PKI에 넘기고, dev 모드만 내장 개발 CA로 서명한다 (스펙 04 §6). */
public interface Issuer {
    /** 등록값(엣지, 그룹)으로 프로파일(스펙 00 §7)을 채워 발급한다. PKI에 닿지 않으면 EstException(503). */
    X509Certificate issue(Csr csr, String edgeNodeId, String groupId);

    List<X509Certificate> caCertificates();

    String mode();
}
