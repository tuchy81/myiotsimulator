package com.myiot.edge.driver.demo;

import com.myiot.edge.spi.CollectorDriver;
import com.myiot.edge.spi.CollectorDriverFactory;
import com.myiot.edge.spi.DriverContext;

/**
 * 예제 드라이버 팩의 진입점. 등록은 META-INF/services/com.myiot.edge.spi.CollectorDriverFactory 파일로 한다 (B05 (2) MUST).
 * name()은 driver.yaml의 name과 같아야 한다.
 */
public final class DemoDriverFactory implements CollectorDriverFactory {
    public static final String VERSION = "1.0.0";

    @Override
    public String name() {
        return "demo";
    }

    @Override
    public String spiVersion() {
        return "1";
    }

    @Override
    public CollectorDriver create(DriverContext ctx) {
        return new DemoDriver(ctx);
    }
}
