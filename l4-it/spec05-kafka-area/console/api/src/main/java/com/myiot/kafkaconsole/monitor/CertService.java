package com.myiot.kafkaconsole.monitor;

import com.myiot.kafkaarea.catalog.ClusterInspector;
import com.myiot.kafkaarea.catalog.SiteCode;
import com.myiot.kafkaconsole.common.ApiException;
import com.myiot.kafkaconsole.common.AuditLog;
import com.myiot.kafkaconsole.config.ConsoleProperties;
import com.myiot.kafkaconsole.config.KafkaClients;
import com.myiot.kafkaconsole.site.SiteRepository;
import java.io.ByteArrayInputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import javax.naming.ldap.LdapName;
import javax.naming.ldap.Rdn;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import org.apache.kafka.common.Node;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * 인증서 만료일 (스펙 05 K1·K4, §6.4 인증서 만료 경보).
 * <ul>
 *   <li>브로커 리스너: 각 브로커의 클라이언트 리스너에 TLS 로 붙어 서버가 내놓는 인증서를 읽는다 (날짜만 본다).</li>
 *   <li>콘솔 자신의 클라이언트 인증서 세 개와 CA: 파일을 읽는다.</li>
 *   <li>브리지: 콘솔은 브리지 인증서를 볼 수 없다. 화면에서 등록한 인증서(K4)가 있으면 그것을, 없으면 설정한 경로
 *       (bridge-cert-paths) 에서 CN=bridge-{site} 인 인증서를 찾는다. 둘 다 없으면 "등록 안 됨".</li>
 * </ul>
 */
@Service
public class CertService {
    private static final Logger log = LoggerFactory.getLogger(CertService.class);
    private static final long CACHE_MS = 60_000;

    private final ConsoleProperties props;
    private final KafkaClients clients;
    private final SiteRepository sites;
    private final AuditLog audit;
    private volatile List<Map<String, Object>> cache = List.of();
    private volatile long cacheTs;
    private volatile Map<String, X509Certificate> pathCerts = Map.of();
    private volatile long pathTs;

    public CertService(ConsoleProperties props, KafkaClients clients, SiteRepository sites, AuditLog audit) {
        this.props = props;
        this.clients = clients;
        this.sites = sites;
        this.audit = audit;
    }

    public static X509Certificate parse(String pem) {
        try {
            return (X509Certificate) CertificateFactory.getInstance("X.509").generateCertificate(new ByteArrayInputStream(pem.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw ApiException.badRequest("CERT_INVALID", "인증서(PEM)를 읽을 수 없습니다: " + e.getMessage());
        }
    }

    public static String cn(X509Certificate c) {
        try {
            for (Rdn r : new LdapName(c.getSubjectX500Principal().getName()).getRdns()) {
                if ("CN".equalsIgnoreCase(r.getType())) return String.valueOf(r.getValue());
            }
        } catch (Exception e) {
            // 아래에서 null
        }
        return null;
    }

    private Map<String, Object> row(String kind, String name, X509Certificate c, String source) {
        long now = System.currentTimeMillis();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("kind", kind);
        m.put("name", name);
        m.put("subject", c == null ? null : c.getSubjectX500Principal().getName());
        m.put("notAfter", c == null ? null : c.getNotAfter().getTime());
        m.put("daysLeft", c == null ? null : CertRules.daysLeft(c.getNotAfter().getTime(), now));
        m.put("state", c == null ? "UNKNOWN" : CertRules.state(c.getNotAfter().getTime(), now, props.certWarnDays()));
        m.put("source", source);
        return m;
    }

    /** 모든 인증서의 만료일. 1분 동안은 같은 결과를 돌려준다. */
    public List<Map<String, Object>> list(boolean fresh) {
        if (!fresh && System.currentTimeMillis() - cacheTs < CACHE_MS) return cache;
        List<Map<String, Object>> out = new ArrayList<>();
        try {
            for (Node n : clients.admin().describeCluster().nodes().get(10, TimeUnit.SECONDS)) {
                String name = "broker-" + n.id() + " (" + n.host() + ":" + n.port() + ")";
                try {
                    out.add(row("BROKER_LISTENER", name, serverCert(n.host(), n.port()), "TLS 접속"));
                } catch (Exception e) {
                    Map<String, Object> m = row("BROKER_LISTENER", name, null, "TLS 접속");
                    m.put("error", ClusterInspector.rootMessage(e));
                    out.add(m);
                }
            }
        } catch (Exception e) {
            log.debug("broker cert check skipped: {}", ClusterInspector.rootMessage(e));
        }
        file(out, "CONSOLE_CLIENT", "kafka-console (평소 계정)", props.viewerCert());
        file(out, "CONSOLE_CLIENT", "kafka-console-maint (운영 조작)", props.maintCert());
        file(out, "CONSOLE_CLIENT", props.adminPrincipal() + " (비상용 관리자)", props.adminCert());
        file(out, "CA", "신뢰 CA", props.caCert());
        for (Map<String, Object> s : sites.all()) out.add(bridgeRow((String) s.get("site_code"), s));
        cache = out;
        cacheTs = System.currentTimeMillis();
        return out;
    }

    private void file(List<Map<String, Object>> out, String kind, String name, String path) {
        try {
            out.add(row(kind, name, parse(Files.readString(Path.of(path))), path));
        } catch (Exception e) {
            Map<String, Object> m = row(kind, name, null, path);
            m.put("error", e.getMessage());
            out.add(m);
        }
    }

    /** 브로커가 내놓는 서버 인증서. 날짜만 읽으려는 것이라 검증은 하지 않고, 클라이언트 인증서도 내지 않는다. */
    static X509Certificate serverCert(String host, int port) throws Exception {
        X509Certificate[] seen = new X509Certificate[1];
        TrustManager tm = new X509TrustManager() {
            @Override public void checkClientTrusted(X509Certificate[] chain, String authType) {}
            @Override public void checkServerTrusted(X509Certificate[] chain, String authType) {
                if (chain != null && chain.length > 0) seen[0] = chain[0];
            }
            @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
        };
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(null, new TrustManager[] {tm}, null);
        try (SSLSocket s = (SSLSocket) ctx.getSocketFactory().createSocket()) {
            s.connect(new InetSocketAddress(host, port), 5_000);
            s.setSoTimeout(5_000);
            try {
                s.startHandshake();
            } catch (Exception e) {
                // mTLS 서버는 클라이언트 인증서가 없어 연결을 끊는다. 서버 인증서는 그 전에 받는다
                if (seen[0] == null) throw e;
            }
        }
        if (seen[0] == null) throw new IllegalStateException("서버 인증서를 받지 못했습니다");
        return seen[0];
    }

    // ---------- 브리지 인증서 ----------

    /** 설정한 경로에서 찾은 인증서 (CN → 인증서). 5분마다 다시 읽는다. */
    private Map<String, X509Certificate> pathCerts() {
        if (System.currentTimeMillis() - pathTs < 5 * 60_000L) return pathCerts;
        Map<String, X509Certificate> m = new HashMap<>();
        for (String p : props.bridgeCertPathList()) {
            Path root = Path.of(p);
            if (!Files.exists(root)) continue;
            try (Stream<Path> files = Files.walk(root, 3)) {
                for (Path f : files.filter(x -> Files.isRegularFile(x) && (x.toString().endsWith(".crt") || x.toString().endsWith(".pem"))).toList()) {
                    try {
                        X509Certificate c = parse(Files.readString(f));
                        String cn = cn(c);
                        if (cn != null && cn.startsWith("bridge-")) m.merge(cn, c, (a, b) -> a.getNotAfter().after(b.getNotAfter()) ? a : b);
                    } catch (Exception e) {
                        // 인증서가 아닌 파일
                    }
                }
            } catch (Exception e) {
                log.debug("bridge cert path {}: {}", p, e.toString());
            }
        }
        pathCerts = m;
        pathTs = System.currentTimeMillis();
        return m;
    }

    private Map<String, Object> bridgeRow(String site, Map<String, Object> siteRow) {
        String name = SiteCode.bridgePrincipal(site);
        if (siteRow != null && siteRow.get("bridge_cert_not_after") instanceof Timestamp t) {
            long now = System.currentTimeMillis();
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("kind", "BRIDGE");
            m.put("name", name);
            m.put("subject", siteRow.get("bridge_cert_subject"));
            m.put("notAfter", t.getTime());
            m.put("daysLeft", CertRules.daysLeft(t.getTime(), now));
            m.put("state", CertRules.state(t.getTime(), now, props.certWarnDays()));
            m.put("source", "등록 (" + siteRow.get("bridge_cert_registered_by") + ")");
            return m;
        }
        X509Certificate c = pathCerts().get(name);
        Map<String, Object> m = row("BRIDGE", name, c, c == null ? "등록 안 됨" : "설정 경로");
        if (c == null) m.put("hint", "콘솔은 브리지 인증서를 볼 수 없습니다. 사이트 화면에서 인증서(PEM, 공개 부분)를 등록하면 만료일을 보여 주고 경보합니다");
        return m;
    }

    /** 사이트 화면(K4)용. */
    public Map<String, Object> bridgeCert(String site, Map<String, Object> siteRow) {
        return bridgeRow(site, siteRow);
    }

    public Map<String, Object> registerBridgeCert(String site, String pem) {
        if (sites.find(site) == null) throw ApiException.notFound("사이트 " + site);
        if (pem == null || pem.isBlank()) throw ApiException.badRequest("CERT_INVALID", "인증서(PEM)를 넣으세요");
        if (pem.contains("PRIVATE KEY")) throw ApiException.badRequest("CERT_INVALID", "개인 키는 올리지 마세요. 인증서(공개 부분)만 등록합니다");
        X509Certificate c = parse(pem);
        String cn = cn(c), want = SiteCode.bridgePrincipal(site);
        if (!want.equals(cn)) throw ApiException.badRequest("CERT_CN_MISMATCH", "이 사이트의 브리지 인증서가 아닙니다 (CN 기대 " + want + ", 실제 " + cn + ")");
        sites.bridgeCert(site, pem, c.getSubjectX500Principal().getName(), new Timestamp(c.getNotAfter().getTime()), AuditLog.currentUser());
        cacheTs = 0;
        audit.ok("BRIDGE_CERT_REGISTER", site, Map.of("subject", c.getSubjectX500Principal().getName(), "notAfter", c.getNotAfter().getTime()));
        return bridgeRow(site, sites.find(site));
    }
}
