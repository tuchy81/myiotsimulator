package com.myiot.edge.spi;

import java.util.List;

/**
 * 장치 1대의 수집 (B16-5, spiVersion "2"). <b>읽기 전용</b>이다: PLC 쓰기는 C04의 명령 링크만 한다 (B16-4).
 * 로컬 버스 토픽·JSON, 재연결 백오프(1–30초), 변경분 판정은 호스트가 한다. 드라이버는 프로토콜만 다룬다.
 * 드라이버가 만든 스레드·소켓은 close()에서 모두 닫는다.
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

    DriverHealth health();

    @Override
    void close();

    enum Mode { POLL, SUBSCRIBE }
}
