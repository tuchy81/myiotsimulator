package com.myiot.edge.driver.lora;

import com.myiot.edge.spi.CollectorDriver;
import com.myiot.edge.spi.CollectorDriverFactory;
import com.myiot.edge.spi.DriverContext;

/** lora 드라이버 팩의 진입점 (B05). 센서 1대당 {@link LoraDriver} 1개, LNS 브로커 접속은 팩토리의 {@link LoraHub}가 공유한다. */
public final class LoraDriverFactory implements CollectorDriverFactory {
    public static final String NAME = "lora";
    public static final String VERSION = "2.0.0";

    private final LoraHub hub = new LoraHub(LoraBroker::new);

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
        return new LoraDriver(ctx, hub);
    }
}
