package com.myiot.edge.spi;

/** quality: GOOD | UNCERTAIN | BAD. ts: 수집 시각 (UTC ms). 0이면 호스트가 현재 시각을 넣는다. */
public record TagSample(String tag, Object value, String quality, long ts) {
    public static TagSample good(String tag, Object value) { return new TagSample(tag, value, "GOOD", 0); }

    public static TagSample bad(String tag) { return new TagSample(tag, null, "BAD", 0); }
}
