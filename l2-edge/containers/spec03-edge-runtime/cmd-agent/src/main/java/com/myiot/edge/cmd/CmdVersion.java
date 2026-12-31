package com.myiot.edge.cmd;

/** C04 이미지 버전 (INTERFACES-v2.3 §1: iiot/cmd-agent 3.0.0, 명령 링크 SPI "1"). cmdlink.yaml minCmdVer와 비교하고 ACK agentVersion에 넣는다. */
public final class CmdVersion {
    public static final String VERSION = "3.0.0";

    private CmdVersion() {}
}
