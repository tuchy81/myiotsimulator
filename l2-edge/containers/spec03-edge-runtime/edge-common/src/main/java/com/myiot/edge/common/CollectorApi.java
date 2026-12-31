package com.myiot.edge.common;

import java.util.List;

/**
 * 수집 호스트(collector-host)의 {@code GET /internal/stats} 응답 (INTERFACES §1.4). C05가 읽어 상태 파일·헬스에 쓴다.
 * 앞의 필드는 INTERFACES §1.4 그대로이고 hostVer·errCount·scanIntervalMs는 이 파트가 더한 것이다.
 * 계약 2.0(B16-4): 수집 드라이버는 읽기 전용이라 allowWrite·writeProxy 항목은 없다.
 */
public final class CollectorApi {
    private CollectorApi() {}

    public record Stats(String service, String driver, String driverVer, String hostVer, long errCount, List<Device> devices) {}

    /** ratePerSec: 최근 10초 동안 raw로 낸 태그 값 수 / 10. tagsGood: 마지막 값의 품질이 GOOD인 태그 수. */
    public record Device(String deviceId, boolean connected, String reason, Long lastCollectTs, int tags, int tagsGood,
                         double ratePerSec, long errCnt, int scanIntervalMs) {}
}
