package com.myiot.hub.c12;

import com.myiot.contracts.SysMetrics;
import com.myiot.contracts.payload.Health;
import com.myiot.contracts.payload.Lifecycle;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * C12 상태 기계 (구현 사양서 B09). 엣지·장치마다 ONLINE · DEGRADED · OFFLINE · MAINTENANCE.
 * <ul>
 *   <li>OFFLINE = NDEATH(현재 bdSeq 와 같을 때) 또는 헬스 180초 무수신 (tick 이 판정, 허브 수신 시각 기준).</li>
 *   <li>DEGRADED = 헬스 지표 경고: plc_conn/* false, unhealthy_cnt &gt; 0, journal_state = CONGESTED, buffer_full_warn, uplink_mode ≠ S0, cert_days_left &lt; 7.</li>
 *   <li>MAINTENANCE = 운영자가 REST 로 켠 점검 표시. 바탕 상태는 계속 계산하고, 끄면 바탕 상태로 돌아간다. 엣지 점검이면 그 장치도 MAINTENANCE.</li>
 *   <li>장치: DBIRTH → ONLINE, DDEATH → OFFLINE, 엣지 OFFLINE 이면 장치도 OFFLINE.</li>
 * </ul>
 * 실효 상태(state, reason)가 바뀐 레코드만 돌려준다 (iiot.device.state 로 낼 것).
 */
public final class StateMachine {
    public static final long HEALTH_TIMEOUT_MS = 180_000;
    public static final int CERT_WARN_DAYS = 7;

    static final class Dev {
        String base = StateRecord.ONLINE;
        String reason;
        long lastSeen;
        String emittedState;
        String emittedReason;
        long since;
    }

    static final class Edge {
        final String site, id;
        String base = StateRecord.ONLINE;
        String reason;
        Long bdSeq;
        long lastSeen;
        boolean maintenance;
        String maintenanceReason;
        Map<String, Object> health = Map.of();
        final Map<String, Dev> devices = new TreeMap<>();
        String emittedState;
        String emittedReason;
        long since;

        Edge(String site, String id) {
            this.site = site;
            this.id = id;
        }
    }

    private final Map<String, Edge> edges = new TreeMap<>();
    private final long timeoutMs;

    public StateMachine(long timeoutMs) {
        this.timeoutMs = timeoutMs;
    }

    private Edge edge(String site, String id) {
        return edges.computeIfAbsent(site + "/" + id, k -> new Edge(site, id));
    }

    public synchronized List<StateRecord> onLifecycle(Lifecycle l, long now) {
        if (l == null || l.site() == null || l.edgeNodeId() == null || l.type() == null) return List.of();
        Edge e = edge(l.site(), l.edgeNodeId());
        e.lastSeen = Math.max(e.lastSeen, now);
        switch (l.type()) {
            case "NBIRTH" -> {
                e.base = StateRecord.ONLINE;
                e.reason = "NBIRTH";
                e.bdSeq = l.bdSeq();
            }
            case "NDEATH" -> {
                // 이전 세션의 늦은 NDEATH(bdSeq 다름)는 무시한다 (Sparkplug bdSeq 규칙)
                if (e.bdSeq != null && l.bdSeq() != null && !e.bdSeq.equals(l.bdSeq())) return List.of();
                e.base = StateRecord.OFFLINE;
                e.reason = "NDEATH";
                for (Dev d : e.devices.values()) {
                    d.base = StateRecord.OFFLINE;
                    d.reason = "NDEATH";
                }
            }
            case "DBIRTH" -> {
                if (l.deviceId() == null) return List.of();
                Dev d = e.devices.computeIfAbsent(l.deviceId(), k -> new Dev());
                d.base = StateRecord.ONLINE;
                d.reason = "DBIRTH";
                d.lastSeen = now;
                if (StateRecord.OFFLINE.equals(e.base) && "HEALTH_TIMEOUT".equals(e.reason)) {
                    e.base = StateRecord.ONLINE;
                    e.reason = "DBIRTH";
                }
            }
            case "DDEATH" -> {
                if (l.deviceId() == null) return List.of();
                Dev d = e.devices.computeIfAbsent(l.deviceId(), k -> new Dev());
                d.base = StateRecord.OFFLINE;
                d.reason = "DDEATH";
                d.lastSeen = now;
            }
            default -> {
                return List.of();
            }
        }
        return emit(e, now);
    }

    public synchronized List<StateRecord> onHealth(String site, Health h, long now) {
        if (site == null || h == null || h.edgeNodeId() == null) return List.of();
        Edge e = edge(site, h.edgeNodeId());
        e.lastSeen = Math.max(e.lastSeen, now);
        e.health = h.metrics() == null ? Map.of() : h.metrics();
        boolean deadByNdeath = StateRecord.OFFLINE.equals(e.base) && "NDEATH".equals(e.reason);
        if (!deadByNdeath) {
            String why = degradedReason(e.health);
            if (why != null) {
                e.base = StateRecord.DEGRADED;
                e.reason = "DEGRADED:" + why;
            } else if (!StateRecord.ONLINE.equals(e.base) || e.reason == null || e.reason.startsWith("DEGRADED") || "HEALTH_TIMEOUT".equals(e.reason)) {
                e.base = StateRecord.ONLINE;
                e.reason = "HEALTH";
            }
            if (e.reason != null && !e.reason.startsWith("DEGRADED")) {
                for (Dev d : e.devices.values()) {
                    if ("HEALTH_TIMEOUT".equals(d.reason)) {
                        d.base = StateRecord.ONLINE;
                        d.reason = "HEALTH";
                    }
                }
            }
        }
        return emit(e, now);
    }

    /** 헬스 180초 무수신 판정. 주기적으로 부른다. */
    public synchronized List<StateRecord> tick(long now) {
        List<StateRecord> out = new ArrayList<>();
        for (Edge e : edges.values()) {
            if (!StateRecord.OFFLINE.equals(e.base) && now - e.lastSeen > timeoutMs) {
                e.base = StateRecord.OFFLINE;
                e.reason = "HEALTH_TIMEOUT";
                for (Dev d : e.devices.values()) {
                    if (!StateRecord.OFFLINE.equals(d.base)) {
                        d.base = StateRecord.OFFLINE;
                        d.reason = "HEALTH_TIMEOUT";
                    }
                }
                out.addAll(emit(e, now));
            }
        }
        return out;
    }

    /** 점검 표시 켜기·끄기 (REST). 모르는 엣지면 null. */
    public synchronized List<StateRecord> setMaintenance(String site, String edgeId, boolean on, String reason, long now) {
        Edge e = edges.get(site + "/" + edgeId);
        if (e == null) return null;
        e.maintenance = on;
        e.maintenanceReason = on ? reason : null;
        return emit(e, now);
    }

    /** iiot.device.state 에서 복원 (재기동). 실효 상태를 그대로 받아 바탕 상태·점검 표시를 되살린다. */
    public synchronized void restore(StateRecord r) {
        if (r == null || r.site() == null || r.edgeNodeId() == null) return;
        Edge e = edge(r.site(), r.edgeNodeId());
        String base = r.baseState() != null ? r.baseState() : StateRecord.MAINTENANCE.equals(r.state()) ? StateRecord.ONLINE : r.state();
        if (StateRecord.DEVICE.equals(r.kind()) && r.deviceId() != null) {
            Dev d = e.devices.computeIfAbsent(r.deviceId(), k -> new Dev());
            d.base = base;
            d.reason = r.reason();
            d.lastSeen = r.lastSeen();
            d.emittedState = r.state();
            d.emittedReason = r.reason();
            d.since = r.since();
        } else {
            e.base = base;
            e.reason = "MAINTENANCE".equals(r.reason()) ? "RESTORED" : r.reason();   // 점검 중에 저장된 것은 바탕 사유를 모른다
            e.bdSeq = r.bdSeq();
            e.lastSeen = Math.max(e.lastSeen, r.lastSeen());
            e.maintenance = r.maintenance();
            e.maintenanceReason = r.maintenanceReason();
            e.health = r.health() == null ? Map.of() : r.health();
            e.emittedState = r.state();
            e.emittedReason = r.reason();
            e.since = r.since();
        }
    }

    /** 복원 직후: 재기동 동안 시계가 흘렀으므로 마지막 수신 시각을 지금으로 미뤄 곧바로 OFFLINE 이 쏟아지지 않게 한다. */
    public synchronized void graceAfterRestore(long now) {
        for (Edge e : edges.values()) e.lastSeen = Math.max(e.lastSeen, now);
    }

    static String degradedReason(Map<String, Object> m) {
        List<String> why = new ArrayList<>();
        for (Map.Entry<String, Object> x : m.entrySet()) {
            if (x.getKey().startsWith(SysMetrics.PLC_CONN + "/") && Boolean.FALSE.equals(bool(x.getValue()))) {
                why.add(x.getKey() + "=false");
            }
        }
        Number unhealthy = num(m.get(SysMetrics.UNHEALTHY_CNT));
        if (unhealthy != null && unhealthy.longValue() > 0) why.add(SysMetrics.UNHEALTHY_CNT + "=" + unhealthy);
        if ("CONGESTED".equals(m.get(SysMetrics.JOURNAL_STATE))) why.add(SysMetrics.JOURNAL_STATE + "=CONGESTED");
        if (Boolean.TRUE.equals(bool(m.get(SysMetrics.BUFFER_FULL_WARN)))) why.add(SysMetrics.BUFFER_FULL_WARN);
        Object mode = m.get(SysMetrics.UPLINK_MODE);
        if (mode != null && !"S0".equals(mode)) why.add(SysMetrics.UPLINK_MODE + "=" + mode);
        Number cert = num(m.get(SysMetrics.CERT_DAYS_LEFT));
        if (cert != null && cert.doubleValue() < CERT_WARN_DAYS) why.add(SysMetrics.CERT_DAYS_LEFT + "=" + cert);
        return why.isEmpty() ? null : String.join(",", why);
    }

    private static Boolean bool(Object v) {
        if (v instanceof Boolean b) return b;
        if (v instanceof String s && (s.equalsIgnoreCase("true") || s.equalsIgnoreCase("false"))) return Boolean.parseBoolean(s);
        return null;
    }

    private static Number num(Object v) {
        if (v instanceof Number n) return n;
        try {
            return v == null ? null : Double.parseDouble(v.toString());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private List<StateRecord> emit(Edge e, long now) {
        List<StateRecord> out = new ArrayList<>();
        String eff = e.maintenance ? StateRecord.MAINTENANCE : e.base;
        String effReason = e.maintenance ? "MAINTENANCE" : e.reason;
        if (!eff.equals(e.emittedState) || !java.util.Objects.equals(effReason, e.emittedReason)) {
            if (!eff.equals(e.emittedState)) e.since = now;
            e.emittedState = eff;
            e.emittedReason = effReason;
            out.add(new StateRecord(StateRecord.EDGE, e.site, e.id, null, eff, e.base, effReason, e.bdSeq, e.maintenance, e.maintenanceReason,
                    e.since, e.lastSeen, new LinkedHashMap<>(e.health)));
        }
        for (Map.Entry<String, Dev> x : e.devices.entrySet()) {
            Dev d = x.getValue();
            String dBase = StateRecord.OFFLINE.equals(e.base) ? StateRecord.OFFLINE : d.base;
            String dReason = StateRecord.OFFLINE.equals(e.base) && !StateRecord.OFFLINE.equals(d.base) ? e.reason : d.reason;
            String dEff = e.maintenance ? StateRecord.MAINTENANCE : dBase;
            String dEffReason = e.maintenance ? "MAINTENANCE" : dReason;
            if (!dEff.equals(d.emittedState) || !java.util.Objects.equals(dEffReason, d.emittedReason)) {
                if (!dEff.equals(d.emittedState)) d.since = now;
                d.emittedState = dEff;
                d.emittedReason = dEffReason;
                out.add(new StateRecord(StateRecord.DEVICE, e.site, e.id, x.getKey(), dEff, dBase, dEffReason, null, e.maintenance,
                        e.maintenanceReason, d.since, Math.max(d.lastSeen, e.lastSeen), Map.of()));
            }
        }
        return out;
    }

    public synchronized List<StateRecord> snapshot() {
        List<StateRecord> out = new ArrayList<>();
        for (Edge e : edges.values()) {
            String eff = e.maintenance ? StateRecord.MAINTENANCE : e.base;
            out.add(new StateRecord(StateRecord.EDGE, e.site, e.id, null, eff, e.base, e.maintenance ? "MAINTENANCE" : e.reason, e.bdSeq,
                    e.maintenance, e.maintenanceReason, e.since, e.lastSeen, new LinkedHashMap<>(e.health)));
            for (Map.Entry<String, Dev> x : e.devices.entrySet()) {
                Dev d = x.getValue();
                String dBase = StateRecord.OFFLINE.equals(e.base) ? StateRecord.OFFLINE : d.base;
                out.add(new StateRecord(StateRecord.DEVICE, e.site, e.id, x.getKey(), e.maintenance ? StateRecord.MAINTENANCE : dBase, dBase,
                        e.maintenance ? "MAINTENANCE" : d.reason, null, e.maintenance, e.maintenanceReason, d.since,
                        Math.max(d.lastSeen, e.lastSeen), Map.of()));
            }
        }
        return out;
    }
}
