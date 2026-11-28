package com.myiot.hub.common;

import java.security.SecureRandom;
import java.util.UUID;

/** UUIDv7 (RFC 9562): 48비트 ms 타임스탬프 + 난수. commandId에 쓴다. */
public final class Uuid7 {
    private static final SecureRandom RND = new SecureRandom();

    private Uuid7() {}

    public static UUID next() {
        long ms = System.currentTimeMillis();
        long msb = (ms << 16) | 0x7000L | (RND.nextInt() & 0x0FFFL);
        long lsb = (RND.nextLong() & 0x3FFFFFFFFFFFFFFFL) | 0x8000000000000000L;
        return new UUID(msb, lsb);
    }
}
