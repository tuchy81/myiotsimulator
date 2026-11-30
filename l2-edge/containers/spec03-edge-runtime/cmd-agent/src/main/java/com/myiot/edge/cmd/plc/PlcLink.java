package com.myiot.edge.cmd.plc;

import com.myiot.contracts.edgeconfig.EdgeConfig;

/**
 * 명령 영역과 태그를 읽고 쓰는 PLC 연결 (스펙 00 §3.3). 구현은 OPC UA와 Modbus TCP다.
 * 하트비트 스레드와 명령 실행 스레드가 함께 쓰므로 구현은 호출 단위로 동기화한다.
 */
public interface PlcLink extends AutoCloseable {
    void connect() throws Exception;

    void writeU16(CmdField f, int v) throws Exception;

    void writeReal(CmdField f, float v) throws Exception;

    void writeBool(CmdField f, boolean v) throws Exception;

    int readU16(CmdField f) throws Exception;

    boolean readBool(CmdField f) throws Exception;

    float readReal(CmdField f) throws Exception;

    /** 수집 태그의 현재값 (precondition, 재읽기). 숫자가 아니면 예외. */
    double readTag(EdgeConfig.Tag tag) throws Exception;

    @Override
    void close();
}
