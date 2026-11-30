package com.myiot.contracts.payload;

public enum CmdStage {
    RECEIVED, REJECTED, EXECUTED, VERIFIED, EXPIRED;

    public boolean isFinal() {
        return this == VERIFIED || this == REJECTED || this == EXPIRED;
    }
}
