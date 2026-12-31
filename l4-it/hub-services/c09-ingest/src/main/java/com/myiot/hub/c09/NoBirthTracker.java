package com.myiot.hub.c09;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * BIRTH 를 못 봐서 미매핑(NO_BIRTH)으로 보낸 장치를 기억한다 (B-09). DBIRTH 가 오면 그 장치의 NO_BIRTH 미매핑만 재처리한다.
 * <ul>
 *   <li>키 = "{site}|{edge}/{device}", 값 = 이 인스턴스가 그 장치의 NO_BIRTH 를 처음 낸 시각.</li>
 *   <li>한도: 장치 수 {@code maxDevices}, 시간 창 {@code windowMs}. 창보다 오래된 것은 버린다 (자동 재처리 대상 아님, 수동 재처리로).</li>
 *   <li>{@link #take} 는 꺼내면서 지운다 → DBIRTH 하나에 재처리 한 번. 다시 NO_BIRTH 가 나오기 전에는 또 돌지 않는다.</li>
 * </ul>
 */
public final class NoBirthTracker {
    public static final long DEFAULT_WINDOW_MS = 60 * 60_000L;
    public static final int DEFAULT_MAX_DEVICES = 10_000;

    private final Map<String, Long> since = new ConcurrentHashMap<>();
    private final long windowMs;
    private final int maxDevices;

    public NoBirthTracker() {
        this(DEFAULT_WINDOW_MS, DEFAULT_MAX_DEVICES);
    }

    public NoBirthTracker(long windowMs, int maxDevices) {
        this.windowMs = windowMs;
        this.maxDevices = maxDevices;
    }

    public static String key(String site, String deviceKey) {
        return site + "|" + deviceKey;
    }

    public long windowMs() { return windowMs; }

    /** 그 장치의 메트릭을 NO_BIRTH 로 보냈다. */
    public void seen(String site, String deviceKey, long now) {
        String k = key(site, deviceKey);
        if (since.containsKey(k)) return;
        if (since.size() >= maxDevices) {
            since.values().removeIf(t -> now - t > windowMs);
            if (since.size() >= maxDevices) return;   // 한도: 더 기억하지 않는다 (수동 재처리로)
        }
        since.putIfAbsent(k, now);
    }

    /** DBIRTH 를 받았다. 기억해 둔 NO_BIRTH 가 창 안에 있으면 그 처음 시각을 돌려주고 지운다. 없으면 null. */
    public Long take(String site, String deviceKey, long now) {
        Long t = since.remove(key(site, deviceKey));
        return t == null || now - t > windowMs ? null : t;
    }

    public int size() { return since.size(); }
}
