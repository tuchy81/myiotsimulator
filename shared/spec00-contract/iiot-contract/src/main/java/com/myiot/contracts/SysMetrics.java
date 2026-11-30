package com.myiot.contracts;

import java.util.List;

/**
 * 헬스 메트릭 이름 (스펙 00 §5.6). Sparkplug NBIRTH·NDATA에서는 "_sys/" 접두어를 붙이고,
 * local/v1/sys와 iiot.device.health의 metrics 키에서는 접두어 없이 쓴다.
 */
public final class SysMetrics {
    public static final String PREFIX = "_sys/";

    public static final String CPU_PCT = "cpu_pct";
    public static final String MEM_PCT = "mem_pct";
    public static final String DISK_PCT = "disk_pct";
    public static final String BUFFER_BYTES = "buffer_bytes";
    public static final String BUFFER_REMAIN_H = "buffer_remain_h";
    public static final String CLOCK_OFFSET_MS = "clock_offset_ms";
    /** 뒤에 "/{deviceId}"가 붙는다. */
    public static final String PLC_CONN = "plc_conn";
    /** 뒤에 "/{deviceId}"가 붙는다. */
    public static final String LAST_COLLECT_TS = "last_collect_ts";
    public static final String COLLECT_ERR_CNT = "collect_err_cnt";
    public static final String AGENT_VER = "agent_ver";
    public static final String CONNECTOR_VER = "connector_ver";
    public static final String CONTRACT_VER = "contract_ver";
    public static final String DEPLOY_REV = "deploy_rev";
    public static final String DOCKER_VER = "docker_ver";
    public static final String UNHEALTHY_CNT = "unhealthy_cnt";
    public static final String CONTAINER_RESTARTS = "container_restarts";
    public static final String CERT_DAYS_LEFT = "cert_days_left";
    public static final String CMD_LOCAL_ENABLED = "cmd_local_enabled";
    // v1.0 신규
    public static final String BUFFER_OLDEST_AGE_S = "buffer_oldest_age_s";   // UInt32
    public static final String BUFFER_DROPPED_TOTAL = "buffer_dropped_total"; // UInt64
    public static final String REPLAY_RATE = "replay_rate";                   // Float, 건/초
    public static final String JOURNAL_STATE = "journal_state";               // String: LIVE, HOLD, REPLAY

    public static final List<String> JOURNAL_STATES = List.of("LIVE", "HOLD", "REPLAY");

    private SysMetrics() {}

    public static String sparkplugName(String metric) { return PREFIX + metric; }

    public static String plcConn(String deviceId) { return PLC_CONN + "/" + deviceId; }

    public static String lastCollectTs(String deviceId) { return LAST_COLLECT_TS + "/" + deviceId; }
}
