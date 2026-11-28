package com.myiot.contracts.payload;

public enum CmdStage {
    RECEIVED, EXECUTED, VERIFIED, REJECTED, EXPIRED;

    public boolean isFinal() {
        return this == VERIFIED || this == REJECTED || this == EXPIRED;
    }
}
