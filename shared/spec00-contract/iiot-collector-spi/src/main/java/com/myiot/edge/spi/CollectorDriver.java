package com.myiot.edge.spi;

import java.util.List;

/**
 * 장치 1대의 프로토콜 처리 (B05 (2)). 로컬 버스 토픽·JSON은 호스트가 만들고 드라이버는 프로토콜만 다룬다.
 * 연결·재연결의 백오프(1–30초)와 변경분 판정도 호스트가 한다. 드라이버가 만든 스레드·소켓은 close()에서 모두 닫는다.
 */
public interface CollectorDriver extends AutoCloseable {
    void connect() throws DriverException;

    /** birth에 실을 태그 목록 (tag, type, engUnit). */
    List<TagDescriptor> describe();

    Mode mode();

    /** POLL 전용. 태그별 현재값. */
    default List<TagSample> poll() throws DriverException {
        throw new UnsupportedOperationException("poll not supported");
    }

    /** SUBSCRIBE 전용. sink는 호스트가 준다. */
    default void subscribe(SampleSink sink) throws DriverException {
        throw new UnsupportedOperationException("subscribe not supported");
    }

    /**
     * 명령 영역 핸드셰이크를 1회 수행하고 결과를 돌려준다. write 권한 드라이버만 구현한다.
     * 드라이버는 아무것도 판정하지 않는다 (G4는 C04, 인터록은 PLC).
     */
    default WriteOutcome write(CommandWrite cmd) throws DriverException {
        throw new UnsupportedOperationException("write not supported");
    }

    /** 쓰기 허용 장치의 HB_EDGE를 올린다. 호스트가 C04 생존 신호를 받는 동안만 1초마다 부른다. */
    default void heartbeat(long counter) throws DriverException {}

    DriverHealth health();

    @Override
    void close();

    enum Mode { POLL, SUBSCRIBE }
}
