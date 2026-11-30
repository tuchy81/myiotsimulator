package com.myiot.edge.cmd;

import com.myiot.contracts.tls.Pem;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.PublicKey;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 명령 서명 공개키 (스펙 00 §9: /etc/iiot/trust/*.pub). kid는 확장자를 뺀 파일 이름이다.
 * Ed25519가 아닌 키(cosign.pub 등)는 건너뛴다. 명령마다 다시 읽어 키 교체를 바로 반영한다.
 */
public final class TrustKeys {
    private static final Logger log = LoggerFactory.getLogger(TrustKeys.class);

    private TrustKeys() {}

    public static Map<String, PublicKey> load(Path dir) {
        Map<String, PublicKey> keys = new LinkedHashMap<>();
        if (!Files.isDirectory(dir)) return keys;
        try (Stream<Path> s = Files.list(dir)) {
            for (Path p : s.filter(f -> f.getFileName().toString().endsWith(".pub")).sorted().toList()) {
                String kid = p.getFileName().toString().replaceFirst("\\.pub$", "");
                try {
                    keys.put(kid, Pem.ed25519PublicKey(p));
                } catch (Exception e) {
                    log.debug("{} is not an Ed25519 public key, skipped", p);
                }
            }
        } catch (Exception e) {
            log.warn("cannot read trust dir {}: {}", dir, e.toString());
        }
        return keys;
    }
}
