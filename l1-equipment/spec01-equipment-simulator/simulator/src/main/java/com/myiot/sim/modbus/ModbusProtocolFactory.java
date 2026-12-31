package com.myiot.sim.modbus;

import com.myiot.sim.protocol.ProtocolContext;
import com.myiot.sim.protocol.ProtocolServer;
import com.myiot.sim.protocol.ProtocolServerFactory;

/** Modbus TCP 서버 팩토리 (B16-9). 포트는 설정 {@code plcs[].modbus.port} (없으면 502부터). */
public final class ModbusProtocolFactory implements ProtocolServerFactory {
    @Override public String name() { return "modbus"; }

    @Override public ProtocolServer create(ProtocolContext ctx) { return new ModbusTcpServer(ctx); }

    @Override public int defaultPort() { return 502; }
}
