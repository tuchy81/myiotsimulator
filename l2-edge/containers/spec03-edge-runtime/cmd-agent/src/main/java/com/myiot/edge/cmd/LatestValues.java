package com.myiot.edge.cmd;

import com.myiot.contracts.Json;
import com.myiot.contracts.payload.LocalTagValue;
import com.myiot.contracts.payload.Quality;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 쓰기 대행 장치의 최근 수집값 (B05 (6), INTERFACES §1.5). C04가 local/v1/raw/{dev}를 구독해 둔다. 사전조건(G4-7) 판정용.
 * raw는 변경분만 오므로 태그 하나가 오래 그대로여도 값은 유효하다. 그래서 신선도는 장치 단위로 본다:
 * 그 장치의 raw가 마지막으로 온 시각이 수집 주기 × 2보다 오래되면 E_PRECONDITION.
 * (값이 하나도 바뀌지 않는 장치는 raw가 오지 않아 사전조건 명령이 거부된다 — README 8장.)
 */
public final class LatestValues {
    private record Dev(Map<String, LocalTagValue> tags, long[] lastRx) {}

    private final Map<String, Dev> devices = new ConcurrentHashMap<>();

    public void onRaw(String deviceId, byte[] payload, long nowMs) {
        List<LocalTagValue> values;
        try {
            values = Json.readList(payload, LocalTagValue.class);
        } catch (RuntimeException e) {
            return;
        }
        Dev d = devices.computeIfAbsent(deviceId, k -> new Dev(new ConcurrentHashMap<>(), new long[1]));
        for (LocalTagValue v : values) if (v.tag() != null) d.tags().put(v.tag(), v);
        d.lastRx()[0] = nowMs;
    }

    /** 숫자 현재값. 없거나, 오래됐거나(maxAgeMs), BAD면 IllegalStateException(사유). */
    public double read(String deviceId, String tag, long nowMs, long maxAgeMs) {
        Dev d = devices.get(deviceId);
        if (d == null) throw new IllegalStateException("no collected value for " + deviceId + " yet");
        long age = nowMs - d.lastRx()[0];
        if (age > maxAgeMs) throw new IllegalStateException("collected values of " + deviceId + " are stale (" + age + " ms > " + maxAgeMs + " ms)");
        LocalTagValue v = d.tags().get(tag);
        if (v == null) throw new IllegalStateException("no collected value for " + tag);
        if (v.quality() == Quality.BAD || v.value() == null) throw new IllegalStateException(tag + " quality is BAD");
        if (v.value() instanceof Boolean b) return b ? 1 : 0;
        if (v.value() instanceof Number n) return n.doubleValue();
        throw new IllegalStateException(tag + " is not numeric");
    }
}
