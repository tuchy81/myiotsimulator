package com.myiot.edge.uplink;

import com.myiot.contracts.SysMetrics;
import java.util.LinkedHashMap;
import java.util.Map;
import org.eclipse.tahu.protobuf.SparkplugBProto.DataType;

/** 헬스 메트릭의 Sparkplug 타입 (스펙 00 §5.6). 표에 없는 이름은 값에서 추정한다. */
final class SysTypes {
    static final Map<String, DataType> TYPES = new LinkedHashMap<>();

    static {
        for (String k : new String[] {SysMetrics.CPU_PCT, SysMetrics.MEM_PCT, SysMetrics.DISK_PCT,
                SysMetrics.BUFFER_REMAIN_H, SysMetrics.REPLAY_RATE}) TYPES.put(k, DataType.Float);
        for (String k : new String[] {SysMetrics.BUFFER_BYTES, SysMetrics.CLOCK_OFFSET_MS, SysMetrics.COLLECT_ERR_CNT,
                SysMetrics.UNHEALTHY_CNT, SysMetrics.CONTAINER_RESTARTS, SysMetrics.CERT_DAYS_LEFT}) TYPES.put(k, DataType.Int64);
        for (String k : new String[] {SysMetrics.AGENT_VER, SysMetrics.CONNECTOR_VER, SysMetrics.CONTRACT_VER,
                SysMetrics.DEPLOY_REV, SysMetrics.DOCKER_VER, SysMetrics.JOURNAL_STATE}) TYPES.put(k, DataType.String);
        TYPES.put(SysMetrics.CMD_LOCAL_ENABLED, DataType.Boolean);
        TYPES.put(SysMetrics.BUFFER_OLDEST_AGE_S, DataType.UInt32);
        TYPES.put(SysMetrics.BUFFER_DROPPED_TOTAL, DataType.UInt64);
        // B02 (계약 1.1): 기존 4종은 그대로 두고 신규만 더한다 (아키텍처 §9.4)
        TYPES.put(SysMetrics.UPLINK_MODE, DataType.String);
        TYPES.put(SysMetrics.SAMPLING_DIVISOR, DataType.UInt32);
        for (String k : new String[] {SysMetrics.JOURNAL_UNACKED, SysMetrics.JOURNAL_UNSENT, SysMetrics.JOURNAL_COMPLETE_UNTIL_TS,
                SysMetrics.JOURNAL_RESENT, SysMetrics.LOCALBUS_DROPPED}) TYPES.put(k, DataType.UInt64);
        TYPES.put(SysMetrics.ACK_RTT_P95_MS, DataType.UInt32);
        TYPES.put(SysMetrics.BUFFER_FULL_WARN, DataType.Boolean);
    }

    private SysTypes() {}

    static DataType of(String key, Object value) {
        DataType t = TYPES.get(key);
        if (t != null) return t;
        if (key.startsWith(SysMetrics.PLC_CONN + "/")) return DataType.Boolean;
        if (key.startsWith(SysMetrics.LAST_COLLECT_TS + "/")) return DataType.Int64;
        if (value instanceof Boolean) return DataType.Boolean;
        if (value instanceof Double || value instanceof Float) return DataType.Double;
        if (value instanceof Number) return DataType.Int64;
        return DataType.String;
    }
}
