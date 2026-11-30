package com.myiot.site.testkit.edgestub;

import com.myiot.contracts.tls.Pem;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Component;

/**
 * 엣지 인증서를 얻는 방법 (STUB_CERT_MODE).
 * ca: 개발 CA 키로 바로 발급 / dir: {STUB_CERT_DIR}/{E}/client.crt|client.key / est: C20에 1회용 토큰으로 등록.
 * 한 번 얻은 것은 프로세스가 사는 동안 다시 쓴다 (EST 토큰은 1회용이라 /stub/load 재시작에서 다시 등록하지 않는다).
 */
@Component
public class CertProvider {
    private final StubProperties props;
    private final Map<String, EdgeCredentials> cache = new ConcurrentHashMap<>();
    private DevCaIssuer issuer;
    private EstEnroller est;

    public CertProvider(StubProperties props) {
        this.props = props;
    }

    public EdgeCredentials obtain(String edge) throws Exception {
        EdgeCredentials c = cache.get(edge);
        if (c == null) {
            c = load(edge);
            cache.put(edge, c);
        }
        return c;
    }

    private synchronized EdgeCredentials load(String edge) throws Exception {
        String mode = props.certMode() == null ? "ca" : props.certMode().trim().toLowerCase();
        switch (mode) {
            case "ca" -> {
                if (issuer == null) issuer = new DevCaIssuer(Pem.certificate(Path.of(props.caCert())), Pem.privateKey(Path.of(props.caKey())));
                return issuer.issue(props.group(), edge);
            }
            case "dir" -> {
                Path d = Path.of(props.certDir(), edge);
                return new EdgeCredentials(Pem.certificate(d.resolve("client.crt")), Pem.privateKey(d.resolve("client.key")));
            }
            case "est" -> {
                String token = tokens(props.estTokens()).get(edge);
                if (token == null) throw new IllegalStateException("no EST token for " + edge + " in STUB_EST_TOKENS");
                if (est == null) est = new EstEnroller(props.estUrl(), Path.of(props.caCert()));
                return est.enroll(props.group(), edge, token);
            }
            default -> throw new IllegalStateException("unknown STUB_CERT_MODE " + props.certMode() + " (ca|dir|est)");
        }
    }

    /** "E1=token1,E2=token2" */
    static Map<String, String> tokens(String spec) {
        Map<String, String> m = new HashMap<>();
        if (spec == null) return m;
        for (String part : spec.split(",")) {
            int i = part.indexOf('=');
            if (i > 0) m.put(part.substring(0, i).trim(), part.substring(i + 1).trim());
        }
        return m;
    }
}
