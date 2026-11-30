package com.myiot.edge.cmd;

import java.nio.file.Files;
import java.nio.file.Path;

/** 로컬 명령 스위치 (스펙 00 §9: /etc/iiot/local/cmd-switch). 내용이 enabled일 때만 켜진 것이다. 파일이 없으면 꺼짐. */
public final class LocalSwitch {
    private LocalSwitch() {}

    public static boolean enabled(Path file) {
        try {
            return Files.isReadable(file) && Files.readString(file).trim().equalsIgnoreCase("enabled");
        } catch (Exception e) {
            return false;
        }
    }
}
