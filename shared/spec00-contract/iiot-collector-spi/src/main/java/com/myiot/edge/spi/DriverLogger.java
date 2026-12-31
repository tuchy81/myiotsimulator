package com.myiot.edge.spi;

/** 드라이버 로그. 호스트가 장치 ID를 붙여 출력한다. */
public interface DriverLogger {
    void info(String msg);

    void warn(String msg, Throwable t);

    void debug(String msg);
}
