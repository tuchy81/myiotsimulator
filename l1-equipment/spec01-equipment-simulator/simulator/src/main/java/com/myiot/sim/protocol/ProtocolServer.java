package com.myiot.sim.protocol;

/**
 * 가상 PLC 1대의 태그와 명령 영역을 한 프로토콜로 노출하는 서버 (B16-9).
 * 생명 주기: create → start → close. close 뒤에는 다시 쓰지 않는다. 다시 열 때는 실행부가 팩토리로 새로 만든다
 * (disconnect 장애 복귀가 이 경로다).
 */
public interface ProtocolServer extends AutoCloseable {
    /** 리스너를 연다. 실패하면 예외를 던진다 (기동 실패로 처리된다). */
    void start() throws Exception;

    /** 리스너를 닫고 붙어 있는 접속을 모두 끊는다. 여러 번 불러도 된다. */
    @Override void close();

    /** 접속을 받는 중인가. 기본은 항상 참이다. */
    default boolean isRunning() { return true; }

    /** 접속 중인 클라이언트 수 (지표 sim_clients, 화면). 모르면 0. */
    default int clients() { return 0; }

    /** 화면·로그에 보일 주소 (예: opc.tcp://plc-sim:4842, tcp://:7000). 모르면 null. */
    default String endpoint() { return null; }
}
