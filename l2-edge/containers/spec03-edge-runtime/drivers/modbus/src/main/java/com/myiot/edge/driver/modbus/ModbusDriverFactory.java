package com.myiot.edge.driver.modbus;

import com.myiot.edge.spi.CollectorDriver;
import com.myiot.edge.spi.CollectorDriverFactory;
import com.myiot.edge.spi.DriverContext;

/** modbus 드라이버 팩의 진입점 (B05, 수집 SPI 2). 장치 1대당 {@link ModbusDriver} 1개. */
public final class ModbusDriverFactory implements CollectorDriverFactory {
    public static final String NAME = "modbus";
    public static final String VERSION = "2.0.1";

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public String spiVersion() {
        return SPI_VERSION;
    }

    @Override
    public CollectorDriver create(DriverContext ctx) {
        return new ModbusDriver(ctx);
    }
}
