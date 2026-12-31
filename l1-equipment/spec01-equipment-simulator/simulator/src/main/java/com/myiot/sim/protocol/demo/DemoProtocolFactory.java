package com.myiot.sim.protocol.demo;

import com.myiot.sim.protocol.ProtocolContext;
import com.myiot.sim.protocol.ProtocolServer;
import com.myiot.sim.protocol.ProtocolServerFactory;

/**
 * 예제 프로토콜 서버 {@code demo} (B16-9, 안내서용). 줄 단위 TCP 텍스트 프로토콜이다.
 * 설정: {@code protocol: [opcua, modbus, demo]}, 포트는 {@code params.demo.port} (없으면 7000부터).
 * 등록은 {@code META-INF/services/com.myiot.sim.protocol.ProtocolServerFactory} 한 줄뿐이다. SimRuntime은 고치지 않는다.
 */
public final class DemoProtocolFactory implements ProtocolServerFactory {
    @Override public String name() { return "demo"; }

    @Override public ProtocolServer create(ProtocolContext ctx) { return new DemoTextServer(ctx); }

    @Override public int defaultPort() { return 7000; }
}
