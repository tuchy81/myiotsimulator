package com.myiot.hub.c09;

import com.myiot.contracts.std.StdRecord;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 현재값 캐시 (자산 키별 최신값). is_historical=true 값은 갱신하지 않는다 (B02 "P5·허브 변경", 아키텍처 §8.5).
 * 재전송·백필이 현재값을 과거로 되돌리지 않게 한다. ts 가 더 오래된 실시간 값도 무시한다.
 */
public final class LatestCache {
    private final Map<String, StdRecord> latest = new ConcurrentHashMap<>();

    /** @return 캐시를 바꿨으면 true */
    public boolean offer(StdRecord r) {
        if (r.getIsHistorical()) return false;
        String k = r.getAssetId() + "/" + r.getMetricId();
        boolean[] changed = {false};
        latest.compute(k, (kk, prev) -> {
            if (prev != null && prev.getTsMs() > r.getTsMs()) return prev;
            changed[0] = true;
            return r;
        });
        return changed[0];
    }

    public StdRecord get(String assetId, String metricId) {
        return latest.get(assetId + "/" + metricId);
    }

    public List<StdRecord> all() {
        return new ArrayList<>(latest.values());
    }

    public int size() { return latest.size(); }
}
