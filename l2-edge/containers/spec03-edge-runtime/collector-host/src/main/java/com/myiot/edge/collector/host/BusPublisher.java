package com.myiot.edge.collector.host;

/** 로컬 버스 발행 추상화 (시험에서 가짜로 바꾼다). QoS 1. */
@FunctionalInterface
public interface BusPublisher {
    void publish(String topic, byte[] payload, boolean retain);
}
