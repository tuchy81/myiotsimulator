package com.myiot.edge.link.modbus;

import com.myiot.edge.cmdlink.CommandLink;
import com.myiot.edge.cmdlink.CommandLinkFactory;
import com.myiot.edge.cmdlink.LinkContext;

/** 공식 명령 링크 팩 modbus의 진입점 (B16-6). 명령 영역이 있는 장치 1대당 {@link ModbusCommandLink} 1개. */
public final class ModbusCommandLinkFactory implements CommandLinkFactory {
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
    public CommandLink create(LinkContext ctx) {
        return new ModbusCommandLink(ctx);
    }
}
