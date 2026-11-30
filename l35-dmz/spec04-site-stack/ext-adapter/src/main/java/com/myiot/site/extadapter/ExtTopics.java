package com.myiot.site.extadapter;

/**
 * ext/v1 네임스페이스 (스펙 04 §4.1 ext 리스너의 mountpoint ext/v1/${username}/).
 * 계약 라이브러리 Topics에 아직 없어서 여기 둔다 (계약에 올릴 후보).
 */
public final class ExtTopics {
    public static final String PREFIX = "ext/v1/";
    public static final String ALL = "ext/v1/#";

    private ExtTopics() {}

    /** ext/v1/{username}/… 에서 username. 형식이 아니면 null. */
    public static String username(String topic) {
        if (topic == null || !topic.startsWith(PREFIX)) return null;
        int end = topic.indexOf('/', PREFIX.length());
        String u = end < 0 ? topic.substring(PREFIX.length()) : topic.substring(PREFIX.length(), end);
        return u.isEmpty() ? null : u;
    }
}
