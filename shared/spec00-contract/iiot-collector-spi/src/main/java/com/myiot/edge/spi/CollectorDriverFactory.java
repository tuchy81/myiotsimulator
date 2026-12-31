package com.myiot.edge.spi;

/**
 * 수집 드라이버 팩의 진입점 (B16-5, spiVersion "2"). META-INF/services/com.myiot.edge.spi.CollectorDriverFactory로 등록한다.
 * 컨테이너 하나에 드라이버 하나만 올린다.
 */
public interface CollectorDriverFactory {
    /** 현재 SPI 버전. 수집 호스트는 이 값과 같은 팩만 올린다. */
    String SPI_VERSION = "2";

    /** driver.yaml의 name과 같아야 한다. */
    String name();

    /** "2". */
    String spiVersion();

    /** 장치 1대당 1개. */
    CollectorDriver create(DriverContext ctx);
}
