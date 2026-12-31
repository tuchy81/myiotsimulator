package com.myiot.site.testkit.edgestub;

import com.myiot.contracts.ContractVersion;
import com.myiot.contracts.SysMetrics;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.eclipse.tahu.protobuf.SparkplugBProto.DataType;

/**
 * 엣지 1대의 발행 상태 기계 (스펙 00 §5.4). MQTT와 분리해 단위 테스트한다.
 * <ul>
 *   <li>STATE online을 확인한 뒤에만 NBIRTH → DBIRTH → DDATA를 발행한다.</li>
 *   <li>STATE offline·연결 끊김이면 발행을 멈추고 메모리 버퍼(저널 흉내)에만 쌓는다 → journal_state HOLD.</li>
 *   <li>다시 online이 되면 BIRTH 뒤에 "끊기기 직전 rewindSeconds분 + 밀린 분량"을 is_historical=true로,
 *       tick마다 실시간의 replayFactor배 이하로 다시 보낸다 → REPLAY, 다 보내면 LIVE.</li>
 *   <li>seq는 0–255 순환, NBIRTH에서 0. NCMD Rebirth를 받으면 같은 bdSeq로 BIRTH를 다시 보낸다.</li>
 * </ul>
 * 버퍼에는 (장치, 시각, tick)만 둔다. 값은 tick에서 다시 계산한다.
 */
public final class EdgeCore {
    public enum Journal { LIVE, HOLD, REPLAY }

    /** 발행 통로. qos1=false면 QoS 0. */
    public interface Transport {
        void publish(String topic, byte[] payload, boolean qos1);

        /** MQTT 5 User Property를 붙여 보낸다 (B02 DDATA의 jid·tier). 기본은 프로퍼티를 버린다. */
        default void publish(String topic, byte[] payload, boolean qos1, Map<String, String> userProperties) {
            publish(topic, payload, qos1);
        }
    }

    /** jid: true면 DDATA에 User Property jid·tier를 붙인다 (B02, 계약 1.1). false면 N-1(계약 1.0) 엣지처럼 보낸다. */
    public record Settings(long periodMs, long rewindMs, int replayFactor, int bufferMaxSamples, boolean jid) {
        public Settings(long periodMs, long rewindMs, int replayFactor, int bufferMaxSamples) {
            this(periodMs, rewindMs, replayFactor, bufferMaxSamples, true);
        }
    }

    /** 미확인 jid를 이만큼까지만 기억한다 (스텁은 저널이 없다: 상태 표시용). */
    static final int UNACKED_MAX = 100_000;

    private record Sample(int device, long ts, long tick) {}

    private final EdgeModel model;
    private final EdgePayloads payloads;
    private final Transport transport;
    private final Settings settings;

    private boolean connected;
    private boolean stateOnline;
    private long stateTs = Long.MIN_VALUE;
    private boolean born;
    private Journal journal = Journal.HOLD;
    private long bdSeq = -1;
    private int seq;
    private long tick;
    private final ArrayDeque<Sample> hold = new ArrayDeque<>();
    private final ArrayDeque<Sample> recent = new ArrayDeque<>();

    private long nbirthSent, dbirthSent, ddataSent, historicalSent, ndataSent, rebirthsReceived, dropped, seqGapsInjected;
    // B02: jid는 엣지별 단조 증가(재사용 금지). 스텁은 저널이 없어 시작 시각(ms × 1000)에서 시작해 재시작 후에도 겹치지 않게 한다
    private long nextJid = System.currentTimeMillis() * 1000L;
    private final java.util.TreeSet<Long> unacked = new java.util.TreeSet<>();
    private long jidAcked, acksReceived, lastAckTs, unackedEvicted;
    private Boolean backfillAllowed;
    private int backfillMaxKBps;
    private float replayRate;
    private String lastError;
    private long certNotAfterMs;
    private long lastErrorTs;

    public EdgeCore(EdgeModel model, EdgePayloads payloads, Transport transport, Settings settings) {
        this.model = model;
        this.payloads = payloads;
        this.transport = transport;
        this.settings = settings;
    }

    public String edgeId() { return model.edgeId; }

    /** _sys/cert_days_left 계산용. */
    public synchronized void certNotAfter(long ms) { certNotAfterMs = ms; }

    /** 접속 시도마다 bdSeq를 올리고 그 값의 Will(NDEATH) 페이로드를 돌려준다 (스펙 00 §5.1). */
    public synchronized byte[] newWill(long now) {
        bdSeq = (bdSeq + 1) & 0xFF;
        return payloads.ndeath(now, bdSeq);
    }

    public synchronized void onConnected() {
        connected = true;
        stateOnline = false; // retained STATE를 다시 받을 때까지 발행하지 않는다
        stateTs = Long.MIN_VALUE;
    }

    public synchronized void onDisconnected(long now) {
        connected = false;
        stateOnline = false;
        enterHold(now);
    }

    /** STATE 수신. 이전보다 오래된 timestamp는 무시한다 (Sparkplug 3.0). */
    public synchronized void onState(boolean online, long ts, long now) {
        if (ts < stateTs) return;
        stateTs = ts;
        stateOnline = online;
        if (online && connected) {
            if (!born) birth(now);
        } else {
            enterHold(now);
        }
    }

    /** NCMD Node Control/Rebirth (스펙 00 §5.4). */
    public synchronized void onRebirthRequest(long now) {
        rebirthsReceived++;
        if (connected && stateOnline) birth(now);
    }

    /** 수집 주기마다 호출. 장치마다 DDATA 1건을 발행하거나 버퍼에 쌓는다. */
    public synchronized void tick(long now) {
        tick++;
        int dn = model.devices.size();
        if (!born) {
            for (int d = 0; d < dn; d++) offer(new Sample(d, now, tick));
            replayRate = 0;
            return;
        }
        int replayed = 0;
        if (journal == Journal.REPLAY) {
            // 재전송 속도 상한: tick당 실시간 분량(장치 수)의 replayFactor배 (스펙 00 §5.4)
            int budget = settings.replayFactor() * dn;
            Sample s;
            while (replayed < budget && (s = hold.poll()) != null) {
                sendDdata(s.device(), payloads.ddata(s.device(), s.ts(), takeSeq(), s.tick(), true), "backfill");
                replayed++;
            }
            historicalSent += replayed;
            if (hold.isEmpty()) journal = Journal.LIVE;
        }
        replayRate = replayed * 1000f / Math.max(1, settings.periodMs());
        for (int d = 0; d < dn; d++) {
            sendDdata(d, payloads.ddata(d, now, takeSeq(), tick, false), "live");
            recent.add(new Sample(d, now, tick));
        }
        ddataSent += dn;
        while (!recent.isEmpty() && recent.peek().ts() < now - settings.rewindMs()) recent.poll();
    }

    /** DDATA 1건 (QoS 0). jid 모드면 User Property jid·tier를 붙이고 미확인 집합에 넣는다. */
    private void sendDdata(int device, byte[] payload, String tier) {
        if (!settings.jid()) {
            transport.publish(payloads.ddataTopic(device), payload, false);
            return;
        }
        long jid = nextJid++;
        unacked.add(jid);
        while (unacked.size() > UNACKED_MAX) {
            unacked.pollFirst();
            unackedEvicted++;
        }
        Map<String, String> up = new LinkedHashMap<>();
        up.put("jid", Long.toString(jid));
        up.put("tier", tier);
        transport.publish(payloads.ddataTopic(device), payload, false, up);
    }

    /** iiot/v1/{G}/{E}/data/ack 수신 (B02). 확인된 jid를 미확인 집합에서 지운다. */
    public synchronized void onDataAck(com.myiot.contracts.payload.DataAck ack, long now) {
        acksReceived++;
        lastAckTs = now;
        if (ack.ranges() != null) {
            for (long[] r : ack.ranges()) {
                var sub = unacked.subSet(r[0], true, r[1], true);
                jidAcked += sub.size();
                sub.clear();
            }
        }
        if (ack.backfill() != null) {
            backfillAllowed = ack.backfill().allowed();
            backfillMaxKBps = ack.backfill().maxKBps();
        }
    }

    public synchronized long jidUnacked() { return unacked.size(); }
    public synchronized long jidAcked() { return jidAcked; }
    public synchronized long acksReceived() { return acksReceived; }

    /** 헬스 주기마다 NDATA _sys/* (스펙 00 §5.6). */
    public synchronized void healthTick(long now) {
        if (!born) return;
        transport.publish(payloads.ndataTopic(), payloads.ndata(now, takeSeq(), sys(now)), false);
        ndataSent++;
    }

    /** seq를 n만큼 한 번 건너뛴다 → 브리지가 Rebirth를 요청해야 한다 (S4-07). */
    public synchronized void skipSeq(int n) {
        seq = (seq + Math.max(1, n)) & 0xFF;
        seqGapsInjected++;
    }

    public synchronized void error(String message, long now) {
        lastError = message;
        lastErrorTs = now;
    }

    private void birth(long now) {
        seq = 0;
        journal = hold.isEmpty() ? Journal.LIVE : Journal.REPLAY;
        transport.publish(payloads.nbirthTopic(), payloads.nbirth(now, bdSeq, takeSeq(), sys(now)), false);
        nbirthSent++;
        for (int d = 0; d < model.devices.size(); d++) {
            transport.publish(payloads.dbirthTopic(d), payloads.dbirth(d, now, takeSeq(), tick), false);
            dbirthSent++;
        }
        born = true;
    }

    /** 발행 중단. 직전 rewind 구간에 보낸 것을 재전송 대상으로 되돌린다 (스펙 00 §5.4 "끊기기 직전 10초분"). */
    private void enterHold(long now) {
        if (born) {
            for (Sample s : recent) if (s.ts() >= now - settings.rewindMs()) offer(s);
        }
        recent.clear();
        born = false;
        journal = Journal.HOLD;
        replayRate = 0;
    }

    private void offer(Sample s) {
        while (hold.size() >= settings.bufferMaxSamples()) {
            hold.poll();
            dropped++;
        }
        hold.add(s);
    }

    private int takeSeq() {
        int s = seq;
        seq = (seq + 1) & 0xFF;
        return s;
    }

    private List<EdgePayloads.Sys> sys(long now) {
        List<EdgePayloads.Sys> l = new ArrayList<>();
        HostStats h = HostStats.current();
        add(l, SysMetrics.JOURNAL_STATE, DataType.String, journal.name());
        add(l, SysMetrics.CPU_PCT, DataType.Float, h.cpuPct());
        add(l, SysMetrics.MEM_PCT, DataType.Float, h.memPct());
        add(l, SysMetrics.DISK_PCT, DataType.Float, h.diskPct());
        add(l, SysMetrics.BUFFER_BYTES, DataType.Int64, (long) hold.size() * payloads.approxDdataBytes());
        add(l, SysMetrics.BUFFER_OLDEST_AGE_S, DataType.UInt32, hold.isEmpty() ? 0L : Math.max(0, (now - hold.peek().ts()) / 1000));
        add(l, SysMetrics.BUFFER_DROPPED_TOTAL, DataType.UInt64, dropped);
        add(l, SysMetrics.REPLAY_RATE, DataType.Float, replayRate);
        // B02: 버퍼(저널 흉내)에 밀린 표본 수 → 브리지 백필 허가 판단에 쓰인다. 미확인 jid 수
        add(l, SysMetrics.JOURNAL_UNSENT, DataType.UInt64, (long) hold.size());
        if (settings.jid()) add(l, SysMetrics.JOURNAL_UNACKED, DataType.UInt64, (long) unacked.size());
        add(l, SysMetrics.CERT_DAYS_LEFT, DataType.Int64, Math.max(0, (certNotAfterMs - now) / 86_400_000L));
        add(l, SysMetrics.CONTRACT_VER, DataType.String, ContractVersion.CURRENT);
        add(l, SysMetrics.AGENT_VER, DataType.String, "edge-stub-1.0.0");
        add(l, SysMetrics.DEPLOY_REV, DataType.String, "stub");
        return l;
    }

    private static void add(List<EdgePayloads.Sys> l, String key, DataType type, Object value) {
        l.add(new EdgePayloads.Sys(SysMetrics.sparkplugName(key), type, value));
    }

    public synchronized boolean isConnected() { return connected; }
    public synchronized boolean isBorn() { return born; }
    public synchronized Journal journal() { return journal; }
    public synchronized long bdSeq() { return bdSeq; }
    public synchronized int nextSeq() { return seq; }
    public synchronized int buffered() { return hold.size(); }

    /** GET /stub/status 의 엣지 1대분. */
    public synchronized Map<String, Object> status() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("edge", model.edgeId);
        m.put("connected", connected);
        m.put("stateOnline", stateOnline);
        m.put("born", born);
        m.put("journalState", journal.name());
        m.put("bdSeq", bdSeq < 0 ? null : bdSeq);
        m.put("seq", seq);
        Map<String, Object> sent = new LinkedHashMap<>();
        sent.put("nbirth", nbirthSent);
        sent.put("dbirth", dbirthSent);
        sent.put("ddata", ddataSent);
        sent.put("ddataHistorical", historicalSent);
        sent.put("ndata", ndataSent);
        m.put("sent", sent);
        m.put("rebirthsReceived", rebirthsReceived);
        m.put("seqGapsInjected", seqGapsInjected);
        m.put("buffered", hold.size());
        m.put("bufferDropped", dropped);
        m.put("replayRate", replayRate);
        Map<String, Object> b02 = new LinkedHashMap<>();
        b02.put("enabled", settings.jid());
        b02.put("jidNext", nextJid);
        b02.put("jidUnacked", unacked.size());
        b02.put("jidUnackedEvicted", unackedEvicted);
        b02.put("jidAcked", jidAcked);
        b02.put("acksReceived", acksReceived);
        b02.put("lastAckTs", lastAckTs == 0 ? null : lastAckTs);
        b02.put("backfillAllowed", backfillAllowed);
        b02.put("backfillMaxKBps", backfillMaxKBps);
        m.put("uplink", b02);
        m.put("lastError", lastError);
        m.put("lastErrorTs", lastErrorTs == 0 ? null : lastErrorTs);
        return m;
    }
}
