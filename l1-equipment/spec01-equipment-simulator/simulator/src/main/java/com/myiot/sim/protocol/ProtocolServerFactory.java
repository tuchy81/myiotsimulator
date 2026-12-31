package com.myiot.sim.protocol;

/**
 * 시뮬레이터 프로토콜 서버 팩토리 (B16-9). {@link java.util.ServiceLoader}로 찾는다.
 * 등록: {@code META-INF/services/com.myiot.sim.protocol.ProtocolServerFactory}에 구현 클래스 이름 한 줄.
 * 설정: {@code sim.yaml}의 {@code plcs[].protocol}에 {@link #name()}을 적는다.
 */
public interface ProtocolServerFactory {
    /** 설정에서 쓰는 이름. 소문자 영숫자와 '-' (예: opcua, modbus, demo). */
    String name();

    /** 가상 PLC 1대에 대한 서버 하나를 만든다. 아직 열지 않는다 ({@link ProtocolServer#start()}에서 연다). */
    ProtocolServer create(ProtocolContext ctx);

    /**
     * {@code params.<name>.port}를 적지 않은 PLC가 받을 첫 포트. 이 번호부터 빈 번호를 차례로 준다.
     * 0이면 OS가 고르는 임의 포트다.
     */
    default int defaultPort() { return 0; }
}
