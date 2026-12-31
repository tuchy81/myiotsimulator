package com.myiot.hub.c14;

import java.util.List;

/**
 * 시계열 저장소 (O-10: 제품 미정). 구현을 바꿔도 C14 의 소비·커밋 규칙은 그대로다.
 * upsert 키 = asset_id + metric_id + ts_ms. 같은 키가 다시 오면 값만 바꾼다 (행 수는 그대로).
 */
public interface TimeSeriesSink {
    /** @return 처리한 행 수 (새 행 + 바뀐 행) */
    int upsert(List<StdRow> rows);

    long count();

    List<StdRow> query(String assetId, String metricId, long fromTs, long toTs, int limit);
}
