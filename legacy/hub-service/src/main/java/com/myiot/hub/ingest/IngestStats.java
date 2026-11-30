package com.myiot.hub.ingest;

import com.myiot.hub.common.RateTracker;
import org.springframework.stereotype.Component;

/** 사이트별 분 단위 집계: raw 메시지, std 레코드, DLQ 레코드. */
@Component
public class IngestStats {
    public final RateTracker raw = new RateTracker();
    public final RateTracker std = new RateTracker();
    public final RateTracker dlq = new RateTracker();
}
