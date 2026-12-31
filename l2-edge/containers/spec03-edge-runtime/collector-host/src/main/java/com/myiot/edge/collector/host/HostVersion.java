package com.myiot.edge.collector.host;

import com.myiot.edge.spi.CollectorDriverFactory;

/**
 * 수집 호스트 이미지 버전 (bundle.yaml collectorHost.version). 드라이버 팩의 minHostVer와 비교한다 (B05 (5) 3단계).
 * 3.0.0 (B16-5): 수집 SPI "2"(읽기 전용) 팩만 올린다. "1" 팩은 거부한다 (D-1a 일괄 전환).
 */
public final class HostVersion {
    public static final String VERSION = "3.0.0";
    public static final String SPI_VERSION = CollectorDriverFactory.SPI_VERSION;

    private HostVersion() {}
}
