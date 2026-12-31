package com.myiot.edge.spi;

/** 구독형 드라이버가 값을 넘기는 곳. 연결이 끊기면 disconnected를 부른다 (호스트가 재연결). */
public interface SampleSink {
    void accept(TagSample sample);

    void disconnected(String reason);
}
