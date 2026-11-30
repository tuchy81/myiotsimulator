package com.myiot.contracts.payload;

import java.util.List;

/** 명령 ACK reasonCode (스펙 00 §5.5). */
public final class ReasonCodes {
    public static final String E_SIG = "E_SIG";
    public static final String E_TARGET = "E_TARGET";
    public static final String E_EXPIRED = "E_EXPIRED";
    public static final String E_DUP = "E_DUP";
    public static final String E_WHITELIST = "E_WHITELIST";
    public static final String E_PRECONDITION = "E_PRECONDITION";
    public static final String E_LOCAL_DISABLED = "E_LOCAL_DISABLED";
    public static final String E_PLC_REJECT = "E_PLC_REJECT";
    public static final String E_PLC_TIMEOUT = "E_PLC_TIMEOUT";
    public static final String E_READBACK = "E_READBACK";
    public static final List<String> ALL = List.of(E_SIG, E_TARGET, E_EXPIRED, E_DUP, E_WHITELIST, E_PRECONDITION,
            E_LOCAL_DISABLED, E_PLC_REJECT, E_PLC_TIMEOUT, E_READBACK);

    private ReasonCodes() {}
}
