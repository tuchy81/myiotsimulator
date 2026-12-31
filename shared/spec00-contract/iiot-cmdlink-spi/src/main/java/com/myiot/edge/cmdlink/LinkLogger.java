package com.myiot.edge.cmdlink;

/** 링크 로그. C04가 장치 ID를 붙여 출력한다. */
public interface LinkLogger {
    void info(String msg);

    void warn(String msg, Throwable t);

    void debug(String msg);
}
