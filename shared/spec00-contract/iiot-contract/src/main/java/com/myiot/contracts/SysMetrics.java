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
    public static final String JOURNAL_STATE = "journal_state";               // String: LIVE, HOLD, REPLAY, CONGESTED

    // v1.1 (B02 업링크 신뢰성) — 기존 4종은 유지하고 신규만 추가
    public static final String UPLINK_MODE = "uplink_mode";                         // String: S0..S3
    public static final String SAMPLING_DIVISOR = "sampling_divisor";               // UInt32: 1, 5, 10, 60
    public static final String JOURNAL_UNACKED = "journal_unacked";                 // UInt64
    public static final String JOURNAL_UNSENT = "journal_unsent";                   // UInt64
    public static final String JOURNAL_COMPLETE_UNTIL_TS = "journal_complete_until_ts"; // UInt64 (UTC ms)
    public static final String JOURNAL_RESENT = "journal_resent";                   // UInt64
    public static final String ACK_RTT_P95_MS = "ack_rtt_p95_ms";                   // UInt32
    public static final String LOCALBUS_DROPPED = "localbus_dropped";               // UInt64
    public static final String BUFFER_FULL_WARN = "buffer_full_warn";               // Boolean, 90% 경보 (X3)
    // v1.1 (B14, B08)
    public static final String LAST_LOCAL_OP = "last_local_op";                     // String
    public static final String IMAGE_VER = "image_ver";                             // String
    public static final String DEPLOYER_VER = "deployer_ver";                       // String

    public static final List<String> JOURNAL_STATES = List.of("LIVE", "HOLD", "REPLAY", "CONGESTED");
    public static final List<String> UPLINK_MODES = List.of("S0", "S1", "S2", "S3");

    private SysMetrics() {}

    public static String sparkplugName(String metric) { return PREFIX + metric; }

    public static String plcConn(String deviceId) { return PLC_CONN + "/" + deviceId; }

    public static String lastCollectTs(String deviceId) { return LAST_COLLECT_TS + "/" + deviceId; }
}
