package com.myiot.contracts.payload;

import java.util.Map;

/** iiot.device.state 레코드 (compacted). key = {site}/{E} 또는 {site}/{E}/{D}. */
public record DeviceState(
        Kind kind,
        String site,
        String edgeNodeId,
        String deviceId,
        State state,
        String reason,
        Long bdSeq,
        boolean buffering,
        long since,
        long lastSeen,
        Map<String, Object> health) {

    public enum Kind { EDGE, DEVICE }

    public enum State { ONLINE, OFFLINE, STALE }

    public static String key(String site, String edge, String device) {
        return device == null ? site + "/" + edge : site + "/" + edge + "/" + device;
    }
}
