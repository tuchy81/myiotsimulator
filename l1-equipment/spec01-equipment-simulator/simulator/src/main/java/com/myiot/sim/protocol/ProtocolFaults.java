package com.myiot.sim.protocol;

import com.myiot.sim.engine.VirtualPlc;

/**
 * 프로토콜 서버에 전달되는 장애 상태 (스펙 01 §5, B16-9). 공통 /api/faults 가 가상 PLC에 걸면 여기서 보인다.
 * <ul>
 *   <li>{@code disconnect}: 실행부가 서버를 {@code close()}하고, 끝나면 팩토리로 새로 만들어 연다. 서버가 따로 할 일은 없다.</li>
 *   <li>{@code slow}: 응답 전에 {@link #delayResponse()}를 부른다.</li>
 *   <li>{@code noResponse}: 접속은 유지하되 요청에 답하지 않는다. {@link #dropResponse()}가 참이면 응답을 버린다.</li>
 * </ul>
 */
public interface ProtocolFaults {
    boolean disconnected();

    /** slow 장애의 응답 지연(ms). 없으면 0. */
    long delayMs();

    /** noResponse 장애 중인가. */
    boolean noResponse();

    /** slow 장애면 그만큼 잔다. 가상 PLC 잠금 밖에서 부른다. */
    void delayResponse();

    /** 지연을 적용한 뒤, 이번 요청의 응답을 버려야 하면 참. 요청-응답형 서버의 기본 훅이다. */
    default boolean dropResponse() {
        delayResponse();
        return noResponse();
    }

    /** 가상 PLC의 장애 상태를 그대로 보여 준다. */
    static ProtocolFaults of(VirtualPlc plc) {
        return new ProtocolFaults() {
            @Override public boolean disconnected() { return plc.isDisconnected(); }

            @Override public long delayMs() { return plc.delayMs(); }

            @Override public boolean noResponse() { return plc.isNoResponse(); }

            @Override public void delayResponse() { plc.sleepIfSlow(); }
        };
    }
}
