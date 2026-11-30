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
