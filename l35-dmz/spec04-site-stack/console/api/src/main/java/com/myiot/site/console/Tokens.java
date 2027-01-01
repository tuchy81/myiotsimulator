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

    /** 등록 코드 글자: 헷갈리는 0·O·1·I·L 을 뺀 31자. 8자 ≈ 39.6비트 (1회 발급, 기한·교환 횟수·오답 횟수 제한과 같이 쓴다). */
    static final String CODE_ALPHABET = "ABCDEFGHJKMNPQRSTUVWXYZ23456789";
    public static final int CODE_LENGTH = 8;

    /** 새 등록 코드 원문 (정규형, 8자). 보여 줄 때는 {@link #formatCode}. */
    public static String newCode() {
        StringBuilder b = new StringBuilder(CODE_LENGTH);
        for (int i = 0; i < CODE_LENGTH; i++) b.append(CODE_ALPHABET.charAt(RANDOM.nextInt(CODE_ALPHABET.length())));
        return b.toString();
    }

    /** 정규형: 영숫자만, 대문자 (사람이 친 "k7qf-2m9p", "K7QF 2M9P" 를 같은 값으로). C20(EnrollCodes.normalize)과 같은 규칙이어야 한다. */
    public static String normalizeCode(String code) {
        return code == null ? "" : code.replaceAll("[^A-Za-z0-9]", "").toUpperCase(java.util.Locale.ROOT);
    }

    /** "K7QF2M9P" → "K7QF-2M9P". */
    public static String formatCode(String code) {
        return code.substring(0, CODE_LENGTH / 2) + "-" + code.substring(CODE_LENGTH / 2);
    }

    /** ACTIVE | USED | EXPIRED | REVOKED. */
    public static String status(Long usedAt, Long revokedAt, long expiresAt, long now) {
        if (revokedAt != null) return "REVOKED";
        if (usedAt != null) return "USED";
        return expiresAt <= now ? "EXPIRED" : "ACTIVE";
    }
}
