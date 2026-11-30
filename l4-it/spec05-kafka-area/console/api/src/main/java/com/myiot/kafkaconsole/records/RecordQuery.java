package com.myiot.kafkaconsole.records;

import com.myiot.kafkaconsole.common.ApiException;

/**
 * 레코드 조회 조건과 한도 (스펙 05 §6.2: 한 번에 최대 500건, 시간 범위 최대 1시간. S5-09).
 * 한도를 넘는 요청은 줄여서 처리하지 않고 거부한다.
 */
public record RecordQuery(String topic, Integer partition, Long offset, Long from, Long to, String key, int limit, Mode mode) {
    public enum Mode { TAIL, OFFSET, TIME }

    public static final int DEFAULT_LIMIT = 100;

    public static RecordQuery of(String topic, Integer partition, Long offset, Long from, Long to, String key, Integer limit,
                                 int maxLimit, long maxWindowMs, long nowMs) {
        if (topic == null || topic.isBlank()) throw ApiException.badRequest("TOPIC_REQUIRED", "토픽을 지정하세요");
        int lim = limit == null ? Math.min(DEFAULT_LIMIT, maxLimit) : limit;
        if (lim < 1) throw ApiException.badRequest("LIMIT_INVALID", "limit 은 1 이상이어야 합니다");
        if (lim > maxLimit) {
            throw ApiException.badRequest("LIMIT_EXCEEDED", "한 번에 최대 " + maxLimit + "건까지 조회할 수 있습니다 (요청 " + lim + "건)");
        }
        if (partition != null && partition < 0) throw ApiException.badRequest("PARTITION_INVALID", "partition 은 0 이상이어야 합니다");
        String k = key == null || key.isBlank() ? null : key.trim();
        if (offset != null) {
            if (partition == null) throw ApiException.badRequest("PARTITION_REQUIRED", "오프셋으로 조회하려면 파티션을 지정하세요");
            if (from != null || to != null) throw ApiException.badRequest("QUERY_INVALID", "오프셋과 시간 범위는 함께 쓸 수 없습니다");
            if (offset < 0) throw ApiException.badRequest("OFFSET_INVALID", "offset 은 0 이상이어야 합니다");
            return new RecordQuery(topic, partition, offset, null, null, k, lim, Mode.OFFSET);
        }
        if (from == null && to == null) return new RecordQuery(topic, partition, null, null, null, k, lim, Mode.TAIL);
        long f, t;
        if (from != null && to != null) {
            f = from;
            t = to;
        } else if (from != null) {
            f = from;
            t = Math.min(from + maxWindowMs, Math.max(nowMs, from));
        } else {
            t = to;
            f = to - maxWindowMs;
        }
        if (t < f) throw ApiException.badRequest("RANGE_INVALID", "끝 시각이 시작 시각보다 앞섭니다");
        if (t - f > maxWindowMs) {
            throw ApiException.badRequest("RANGE_EXCEEDED", "조회 시간 범위는 최대 " + (maxWindowMs / 60_000) + "분입니다 (요청 "
                    + ((t - f) / 60_000) + "분)");
        }
        return new RecordQuery(topic, partition, null, f, t, k, lim, Mode.TIME);
    }

    public boolean keyMatches(String recordKey) {
        return key == null || (recordKey != null && recordKey.contains(key));
    }
}
