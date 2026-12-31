package com.myiot.edge.spi;

/**
 * 드라이버 팩의 진입점 (B05 (2)). META-INF/services/com.myiot.edge.spi.CollectorDriverFactory로 등록한다.
 * 컨테이너 하나에 드라이버 하나만 올린다.
 */
public interface CollectorDriverFactory {
    /** driver.yaml의 name과 같아야 한다. */
    String name();

    /** "1". */
    String spiVersion();

    /** 장치 1대당 1개. */
    CollectorDriver create(DriverContext ctx);
}
