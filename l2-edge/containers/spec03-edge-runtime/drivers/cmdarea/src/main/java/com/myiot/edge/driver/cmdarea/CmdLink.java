package com.myiot.edge.driver.cmdarea;

/** 명령 영역 읽기·쓰기 (프로토콜별 구현). 하트비트와 쓰기가 같은 연결을 쓰므로 구현은 호출 단위로 동기화한다. */
public interface CmdLink extends AutoCloseable {
    void writeU16(CmdField f, int v) throws Exception;

    void writeReal(CmdField f, float v) throws Exception;

    void writeBool(CmdField f, boolean v) throws Exception;

    int readU16(CmdField f) throws Exception;

    boolean readBool(CmdField f) throws Exception;

    float readReal(CmdField f) throws Exception;

    @Override
    void close();
}
