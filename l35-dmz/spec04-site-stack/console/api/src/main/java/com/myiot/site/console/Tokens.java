package com.myiot.site.console;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;

/** 1회용 등록 토큰 (스펙 04 §8.3): 원문은 한 번만 보여주고 SHA-256 해시만 저장한다. C20이 같은 해시로 찾는다. */
public final class Tokens {
    private static final SecureRandom RANDOM = new SecureRandom();

    private Tokens() {}

    public static String newToken() {
        byte[] b = new byte[32];
        RANDOM.nextBytes(b);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }

    public static String hash(String token) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** ACTIVE | USED | EXPIRED | REVOKED. */
    public static String status(Long usedAt, Long revokedAt, long expiresAt, long now) {
        if (revokedAt != null) return "REVOKED";
        if (usedAt != null) return "USED";
        return expiresAt <= now ? "EXPIRED" : "ACTIVE";
    }
}
