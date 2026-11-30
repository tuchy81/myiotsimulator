package com.myiot.contracts.jws;

import com.fasterxml.jackson.databind.JsonNode;
import com.myiot.contracts.Json;
import com.myiot.contracts.payload.CommandClaims;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 명령 JWS (EdDSA / Ed25519, compact serialization). JDK 내장 Ed25519를 쓴다.
 * 서명은 C10만, 검증은 엣지(C04·cmd-stub)만 한다. 중간 구간(C03·C07)은 이 클래스를 쓰지 않는다.
 */
public final class CommandJws {
    public static final String TYP = "iiot-cmd+jws";
    private static final Base64.Encoder ENC = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder DEC = Base64.getUrlDecoder();

    private CommandJws() {}

    public static String sign(CommandClaims claims, PrivateKey key, String kid) {
        Map<String, Object> header = new LinkedHashMap<>();
        header.put("alg", "EdDSA");
        header.put("kid", kid);
        header.put("typ", TYP);
        String signingInput = ENC.encodeToString(Json.write(header)) + "." + ENC.encodeToString(Json.write(claims));
        try {
            Signature s = Signature.getInstance("Ed25519");
            s.initSign(key);
            s.update(signingInput.getBytes(StandardCharsets.US_ASCII));
            return signingInput + "." + ENC.encodeToString(s.sign());
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Ed25519 signing failed", e);
        }
    }

    /** 서명·kid만 검증하고 클레임을 돌려준다. 만료·대상 검사는 {@link #verify(String, Map, String, String, long)}. */
    public static CommandClaims verifySignature(String jws, Map<String, PublicKey> keysByKid) throws JwsException {
        String[] parts = jws == null ? new String[0] : jws.trim().split("\\.", -1);
        if (parts.length != 3) throw new JwsException("E_SIG", "not a JWS compact string");
        try {
            JsonNode header = Json.MAPPER.readTree(DEC.decode(parts[0]));
            if (!"EdDSA".equals(header.path("alg").asText())) throw new JwsException("E_SIG", "alg must be EdDSA");
            String kid = header.path("kid").asText(null);
            PublicKey pub = kid == null ? null : keysByKid.get(kid);
            if (pub == null) throw new JwsException("E_SIG", "unknown kid " + kid);
            Signature s = Signature.getInstance("Ed25519");
            s.initVerify(pub);
            s.update((parts[0] + "." + parts[1]).getBytes(StandardCharsets.US_ASCII));
            if (!s.verify(DEC.decode(parts[2]))) throw new JwsException("E_SIG", "signature mismatch");
            return Json.read(DEC.decode(parts[1]), CommandClaims.class);
        } catch (JwsException e) {
            throw e;
        } catch (Exception e) {
            throw new JwsException("E_SIG", "malformed JWS: " + e.getMessage());
        }
    }

    /** 엣지 검증 순서 1–3: 서명·kid → 대상(site, edgeNodeId) → 만료(epoch ms). 나머지 G4 검사는 C04가 한다. */
    public static CommandClaims verify(String jws, Map<String, PublicKey> keysByKid, String site, String edgeNodeId, long nowMs)
            throws JwsException {
        CommandClaims c = verifySignature(jws, keysByKid);
        CommandClaims.Target t = c.target();
        if (t == null || !site.equals(t.site()) || !edgeNodeId.equals(t.edgeNodeId())) {
            throw new JwsException("E_TARGET", "target is not " + site + "/" + edgeNodeId);
        }
        if (nowMs >= c.expiresAt()) throw new JwsException("E_EXPIRED", "expired at " + c.expiresAt());
        return c;
    }

    /** 서명 검증 없이 헤더·클레임만 디코드 (콘솔 표시용). */
    public static Map<String, Object> decodeUnverified(String jws) {
        String[] parts = jws.trim().split("\\.", -1);
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            out.put("header", Json.MAPPER.readValue(DEC.decode(parts[0]), Map.class));
            out.put("claims", Json.MAPPER.readValue(DEC.decode(parts[1]), Map.class));
        } catch (Exception e) {
            out.put("error", e.getMessage());
        }
        return out;
    }
}
