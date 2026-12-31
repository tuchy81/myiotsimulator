package com.myiot.hub.c11;

import com.myiot.contracts.BundleSpec;
import com.myiot.contracts.IdRules;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.regex.Pattern;

/** 엣지 등록 규칙 (아키텍처 §4.2·§4.3, 스펙 04 §8.3 과 같은 규칙). */
public final class EdgeRules {
    public static final Pattern SITE = Pattern.compile("^[A-Z][A-Z0-9]{1,7}-[A-Z][0-9]{2}-[A-Z][0-9]{2,3}$");
    public static final long TOKEN_TTL_MS = 24 * 3_600_000L;   // 1회용 토큰 24시간
    private static final SecureRandom RNG = new SecureRandom();

    private EdgeRules() {}

    public static List<String> edge(String edgeNodeId, String groupId, String ring) {
        List<String> e = new ArrayList<>();
        if (!IdRules.isNodeId(edgeNodeId)) e.add("edgeNodeId 형식: " + edgeNodeId);
        if (groupId == null || !SITE.matcher(groupId).matches()) e.add("groupId(사이트 코드) 형식: " + groupId);
        if (ring == null || !BundleSpec.RINGS.contains(ring)) e.add("ring 은 " + BundleSpec.RINGS + " 중 하나: " + ring);
        return e;
    }

    public static String newToken() {
        byte[] b = new byte[24];
        RNG.nextBytes(b);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }

    public static String hash(String token) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
