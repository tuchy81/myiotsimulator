package com.myiot.hub.c12;

import java.util.Map;

/**
 * iiot.device.state 레코드 (compact, key = {site}/{E} 또는 {site}/{E}/{D}). 계약 payload.DeviceState 는 상태가 ONLINE·OFFLINE·STALE 뿐이라
 * B09 의 ONLINE·DEGRADED·OFFLINE·MAINTENANCE 를 담는 허브 형식을 따로 둔다 (계약에 올릴 후보).
 *
 * @param state       실효 상태 (점검 중이면 MAINTENANCE)
 * @param baseState   점검 표시를 뺀 상태 (ONLINE | DEGRADED | OFFLINE)
 * @param reason      NBIRTH | NDEATH | DBIRTH | DDEATH | HEALTH | HEALTH_TIMEOUT | DEGRADED:... | MAINTENANCE
 * @param since       실효 상태가 바뀐 시각
 * @param lastSeen    마지막으로 무엇이든 받은 시각 (허브 수신 기준)
 */
public record StateRecord(String kind, String site, String edgeNodeId, String deviceId, String state, String baseState, String reason,
                          Long bdSeq, boolean maintenance, String maintenanceReason, long since, long lastSeen, Map<String, Object> health) {
    public static final String EDGE = "EDGE", DEVICE = "DEVICE";
    public static final String ONLINE = "ONLINE", DEGRADED = "DEGRADED", OFFLINE = "OFFLINE", MAINTENANCE = "MAINTENANCE";

    public static String key(String site, String edge, String device) {
        return device == null ? site + "/" + edge : site + "/" + edge + "/" + device;
    }

    public String key() {
        return key(site, edgeNodeId, deviceId);
    }
}
