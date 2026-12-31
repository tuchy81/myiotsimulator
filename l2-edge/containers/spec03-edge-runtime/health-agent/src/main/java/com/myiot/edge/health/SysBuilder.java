package com.myiot.edge.health;

import com.myiot.contracts.SysMetrics;
import com.myiot.contracts.payload.HostMetrics;
import com.myiot.edge.common.CollectorApi;
import com.myiot.edge.common.EdgeVersion;
import com.myiot.edge.common.InternalApi;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/**
 * local/v1/sys의 metrics를 만든다 (스펙 00 §5.6, 스펙 03 §9).
 * 호스트 지표는 host-metrics.json, 저널 지표는 C03, 연결 상태는 local/v1/conn, 수집 오류·시각은 C01, 스위치 상태는 C04에서 온다.
 * 얻지 못한 출처의 메트릭은 넣지 않는다 (0으로 채우지 않는다).
 * v2.2: 수집기는 드라이버 팩마다 하나(collector-{name})이고 _sys/connector_ver는 "{name}@{version}" 목록(쉼표, 이름순)이다 (B05 (5)).
 * _sys/last_local_op·deployer_ver·image_ver는 host-metrics.json(계약 HostMetrics 1.1)의 lastLocalOp·deployerVer·imageVer를 그대로 올린다.
 */
public final class SysBuilder {
    private SysBuilder() {}

    public static Map<String, Object> build(HostMetrics host, InternalApi.JournalStats journal, Map<String, Boolean> conns,
                                            List<CollectorApi.Stats> collectors, InternalApi.CmdStats cmd, String contractVer) {
        return build(host, journal, conns, collectors, cmd, contractVer, null);
    }

    public static Map<String, Object> build(HostMetrics host, InternalApi.JournalStats journal, Map<String, Boolean> conns,
                                            List<CollectorApi.Stats> collectors, InternalApi.CmdStats cmd, String contractVer,
                                            String lastLocalOp) {
        Map<String, Object> m = new LinkedHashMap<>();
        if (host != null) {
            m.put(SysMetrics.CPU_PCT, host.cpuPct());
            m.put(SysMetrics.MEM_PCT, host.memPct());
            if (host.disk() != null) m.put(SysMetrics.DISK_PCT, host.disk().rootPct());
            m.put(SysMetrics.CLOCK_OFFSET_MS, host.clockOffsetMs());
            if (host.dockerVer() != null) m.put(SysMetrics.DOCKER_VER, host.dockerVer());
            if (host.deployRev() != null) m.put(SysMetrics.DEPLOY_REV, host.deployRev());
            m.put(SysMetrics.CERT_DAYS_LEFT, host.certDaysLeft());
            m.put(SysMetrics.UNHEALTHY_CNT, host.unhealthy());
            m.put(SysMetrics.CONTAINER_RESTARTS, host.restarts());
            // 계약 1.1 HostMetrics (C15): B14 감사 요약, B08 배포 에이전트 버전, B14 (1) 골든 이미지 버전
            if (lastLocalOp == null) lastLocalOp = host.lastLocalOp();
            if (host.deployerVer() != null) m.put(SysMetrics.DEPLOYER_VER, host.deployerVer());
            if (host.imageVer() != null) m.put(SysMetrics.IMAGE_VER, host.imageVer());
        }
        long errors = 0;
        boolean anyErrors = false;
        if (journal != null) {
            m.put(SysMetrics.BUFFER_BYTES, journal.bufferBytes());
            m.put(SysMetrics.BUFFER_REMAIN_H, journal.bufferRemainH());
            m.put(SysMetrics.BUFFER_OLDEST_AGE_S, journal.bufferOldestAgeS());
            m.put(SysMetrics.BUFFER_DROPPED_TOTAL, journal.bufferDroppedTotal());
            m.put(SysMetrics.REPLAY_RATE, journal.replayRate());
            m.put(SysMetrics.JOURNAL_STATE, journal.journalState());
            errors += journal.collectErrCnt();
            anyErrors = true;
        }
        TreeSet<String> connectorVer = new TreeSet<>();
        for (CollectorApi.Stats c : collectors) {
            errors += c.errCount();
            anyErrors = true;
            if (c.driver() != null) connectorVer.add(c.driver() + "@" + c.driverVer());
            if (c.devices() != null) for (CollectorApi.Device d : c.devices()) {
                if (d.lastCollectTs() != null && d.lastCollectTs() > 0) m.put(SysMetrics.lastCollectTs(d.deviceId()), d.lastCollectTs());
            }
        }
        if (anyErrors) m.put(SysMetrics.COLLECT_ERR_CNT, errors);
        conns.forEach((id, on) -> m.put(SysMetrics.plcConn(id), on));
        m.put(SysMetrics.AGENT_VER, EdgeVersion.VERSION);
        if (!connectorVer.isEmpty()) m.put(SysMetrics.CONNECTOR_VER, String.join(",", connectorVer));
        m.put(SysMetrics.CONTRACT_VER, contractVer);
        if (cmd != null) m.put(SysMetrics.CMD_LOCAL_ENABLED, cmd.localEnabled());
        if (lastLocalOp != null && !lastLocalOp.isBlank()) m.put(SysMetrics.LAST_LOCAL_OP, lastLocalOp);
        return m;
    }
}
