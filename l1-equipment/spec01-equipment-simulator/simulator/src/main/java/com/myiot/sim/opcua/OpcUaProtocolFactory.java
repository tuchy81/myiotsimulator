package com.myiot.sim.opcua;

import com.myiot.sim.protocol.ProtocolContext;
import com.myiot.sim.protocol.ProtocolServer;
import com.myiot.sim.protocol.ProtocolServerFactory;

/** OPC UA 서버 팩토리 (B16-9). 포트는 설정 {@code plcs[].opcua.port} (없으면 4840부터), 호스트는 SIM_OPCUA_HOSTS. */
public final class OpcUaProtocolFactory implements ProtocolServerFactory {
    @Override public String name() { return "opcua"; }

    @Override public ProtocolServer create(ProtocolContext ctx) { return new PlcOpcUaServer(ctx); }

    @Override public int defaultPort() { return 4840; }
}
