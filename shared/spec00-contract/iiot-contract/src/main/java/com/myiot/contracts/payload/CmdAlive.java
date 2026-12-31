package com.myiot.contracts.payload;

/** local/v1/cmd/alive (B05 (6), C04 → 쓰기 허용 드라이버, QoS 0, 1초 주기). 3초 넘게 없으면 드라이버는 HB_EDGE를 멈춘다. */
public record CmdAlive(long ts) {
    public static final long PERIOD_MS = 1000;
    public static final long STALE_MS = 3000;
}
