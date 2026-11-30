package com.myiot.edge.testkit;

import com.myiot.contracts.jws.CommandJws;
import com.myiot.contracts.payload.CommandClaims;
import com.myiot.contracts.tls.Pem;
import java.nio.file.Path;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.util.Base64;
import java.util.UUID;

/**
 * 명령 시험 서명기 (스펙 03 §11.2). 개발 키로 v1.0 명령 봉투(JWS, EdDSA)를 만든다. 개발 환경 전용이다.
 * 운영에서는 C10만 서명한다. kid는 키 파일 이름(확장자 제외)이다.
 */
public final class CommandSigner {
    /** 사이트 스텁 POST /cmd 본문이자 CLI 인자. mutate: badSig | unknownKid | wrongSite | wrongEdge | expired (거부 시험용). */
    public record Request(String commandId, String site, String edgeNodeId, String deviceId, Integer commandCode, String tag,
                          Double value, Long ttlMs, CommandClaims.Precondition precondition, String mutate) {}

    public record Signed(String commandId, String kid, long expiresAt, String jws) {}

    private CommandSigner() {}

    public static Signed sign(Request r, Path keyFile, long nowMs) throws Exception {
        String kid = keyFile.getFileName().toString().replaceFirst("\\.[^.]+$", "");
        PrivateKey key = Pem.ed25519PrivateKey(keyFile);
        String mutate = r.mutate() == null ? "" : r.mutate();
        String id = r.commandId() == null || r.commandId().isBlank() ? UUID.randomUUID().toString() : r.commandId();
        long ttl = r.ttlMs() == null ? 10_000 : r.ttlMs();
        long issued = mutate.equals("expired") ? nowMs - ttl - 60_000 : nowMs;
        String site = mutate.equals("wrongSite") ? "XXX-D99-P99" : r.site();
        String edge = mutate.equals("wrongEdge") ? "NONE-EDGE-999" : r.edgeNodeId();
        CommandClaims c = new CommandClaims("1.0", id,
                new CommandClaims.Target(site, edge, r.deviceId(), r.commandCode(), r.tag()),
                r.value(), "Float", null, r.precondition(), "L2", new CommandClaims.Requester("user", "testkit"),
                issued, issued + ttl, "b64:" + Base64.getEncoder().encodeToString(UUID.randomUUID().toString().substring(0, 12).getBytes()));
        if (mutate.equals("badSig")) key = KeyPairGenerator.getInstance("Ed25519").generateKeyPair().getPrivate();
        if (mutate.equals("unknownKid")) kid = "cmd-sign-unknown";
        return new Signed(id, kid, c.expiresAt(), CommandJws.sign(c, key, kid));
    }

    static int main(String[] a) throws Exception {
        String key = TestkitApplication.arg(a, "key", "/pki/cmd-sign/cmd-sign-2026q4.key");
        String value = TestkitApplication.arg(a, "value", null);
        if (value == null) {
            System.err.println("usage: sign-cmd --key cmd-sign-2026q4.key --site G --edge E --device D --code N --tag T --value V "
                    + "[--ttl-ms 10000] [--command-id ID] [--pre-tag T --pre-equals V --pre-tolerance V] [--mutate badSig|unknownKid|wrongSite|wrongEdge|expired]");
            return 2;
        }
        String preTag = TestkitApplication.arg(a, "pre-tag", null);
        CommandClaims.Precondition pre = preTag == null ? null : new CommandClaims.Precondition(preTag,
                Double.valueOf(TestkitApplication.arg(a, "pre-equals", "0")), Double.valueOf(TestkitApplication.arg(a, "pre-tolerance", "0")));
        Request r = new Request(TestkitApplication.arg(a, "command-id", null), TestkitApplication.arg(a, "site", "HHI-D01-P03"),
                TestkitApplication.arg(a, "edge", "WELD-EDGE-012"), TestkitApplication.arg(a, "device", "PLC-03"),
                Integer.valueOf(TestkitApplication.arg(a, "code", "1201")), TestkitApplication.arg(a, "tag", "weld/current_sp"),
                Double.valueOf(value), Long.valueOf(TestkitApplication.arg(a, "ttl-ms", "10000")), pre, TestkitApplication.arg(a, "mutate", null));
        Signed s = sign(r, Path.of(key), System.currentTimeMillis());
        System.err.println("commandId=" + s.commandId() + " kid=" + s.kid() + " expiresAt=" + s.expiresAt());
        System.out.println(s.jws());
        return 0;
    }
}
