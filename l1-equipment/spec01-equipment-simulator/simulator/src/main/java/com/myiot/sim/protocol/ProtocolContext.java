package com.myiot.sim.protocol;

import com.myiot.sim.engine.VirtualPlc;
import java.util.List;
import java.util.Map;

/**
 * 프로토콜 서버가 받는 실행 환경 (B16-9).
 * 태그 값은 {@link #plc()}로 읽고 쓴다 ({@code read}, {@code tagNames}, {@code tagDefs}, {@code setManual},
 * Modbus식 워드 접근은 {@code readHolding}·{@code writeHolding}). 명령 영역은 {@link #commandArea()}로만 다룬다.
 */
public interface ProtocolContext {
    /** 이 서버의 프로토콜 이름 (팩토리 {@code name()}). */
    String protocol();

    /** 노출할 가상 PLC. */
    VirtualPlc plc();

    /** 모든 가상 PLC (게이트웨이처럼 여러 대를 한 서버로 내는 프로토콜용). */
    List<VirtualPlc> plcs();

    /** 열 포트. 0이면 임의 포트다. */
    int port();

    /** 엔드포인트에 광고할 호스트 이름 (SIM_OPCUA_HOSTS). 첫 번째가 대표다. */
    List<String> advertisedHosts();

    /** {@code sim.yaml}의 {@code plcs[].params.<protocol>} 값 (port 포함). 없으면 빈 맵. */
    Map<String, Object> params();

    /** 명령 영역 필드 읽기·쓰기 어댑터. ACK·NAK·DONE·인터록 판정은 공통 command 패키지가 한다. */
    CommandAreaAccess commandArea();

    /** 끊기·지연·무응답 장애 (공통 /api/faults가 여기로 전달된다). */
    ProtocolFaults faults();

    /** 문자열 파라미터 하나. */
    default String param(String key, String def) {
        Object v = params().get(key);
        return v == null ? def : v.toString();
    }
}
