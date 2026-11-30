package com.myiot.edge.uplink;

import com.myiot.contracts.IdRules;
import com.myiot.contracts.Json;
import com.myiot.contracts.MsgType;
import com.myiot.contracts.SysMetrics;
import com.myiot.contracts.Topics;
import com.myiot.contracts.payload.LocalBirth;
import com.myiot.contracts.payload.LocalConn;
import com.myiot.contracts.payload.LocalSys;
import com.myiot.contracts.payload.LocalTagValue;
import com.myiot.contracts.payload.Quality;
import com.myiot.contracts.payload.StatePayload;
import com.myiot.contracts.payload.TagDef;
import com.myiot.contracts.sparkplug.SparkplugCodec;
import com.myiot.edge.common.EdgeVersion;
import com.myiot.edge.common.InternalApi;
import com.myiot.edge.uplink.journal.Journal;
import com.myiot.edge.uplink.journal.Pos;
import com.myiot.edge.uplink.journal.Rec;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import org.eclipse.tahu.protobuf.SparkplugBProto.DataType;
import org.eclipse.tahu.protobuf.SparkplugBProto.Payload;
import org.eclipse.tahu.protobuf.SparkplugBProto.Payload.Metric;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * C03 업링크 핵심 로직 (스펙 03 §6, §7.2). MQTT 연결과 떨어져 있어 브로커 없이 시험할 수 있다.
 * 모든 메서드는 엔진 실행기 한 스레드에서만 부른다. 카운터와 상태는 다른 스레드에서 읽어도 된다.
 *
 * <pre>
 * 로컬 버스에서 받은 것은 모두 저널에 먼저 쓴다 (명령·ACK·섀도는 저널을 거치지 않는다).
 * LIVE   : 쓰고 바로 전송. 커서는 저널 끝을 따라간다.
 * HOLD   : 연결 끊김 또는 STATE offline. 쓰기만 하고 커서는 멈춘다.
 * REPLAY : 복귀. 새 기록은 바로 전송하고, 커서부터 복귀 시점의 끝(replayEnd)까지는 is_historical=true로 제한 속도 전송.
 * </pre>
 */
public final class UplinkEngine {
    private static final Logger log = LoggerFactory.getLogger(UplinkEngine.class);
    public static final int MAX_PAYLOAD = 256 * 1024;
    private static final String META_BIRTH = "birth:";
    private static final String META_BDSEQ = "bdSeq";
    private static final int ACK_QUEUE_MAX = 1000;

    public enum State { LIVE, HOLD, REPLAY }

    /** 저널·재전송 설정 (엣지 설정 번들의 journal, .env의 IIOT_JOURNAL_*). */
    public record Config(long rewindMs, int replayFactor, double replayMinRate, int seqSkipEvery) {
        public static final Config DEFAULT = new Config(10_000, 5, 1, 0);
    }

    static final class Device {
        final String id;
        final LinkedHashMap<String, TagDef> defs = new LinkedHashMap<>();
        final Map<String, Metric> last = new HashMap<>(); // 정규화된 마지막 값 (DBIRTH용)
        boolean connected = true; // local/v1/conn 기준. birth를 받으면 연결된 것으로 본다
        boolean birthed;          // 이번 세션에서 DBIRTH를 보냈는지

        Device(String id) {
            this.id = id;
        }
    }

    public record Status(State state, String group, String edgeNodeId, boolean connected, Boolean hostOnline,
                         long bdSeq, int nextSeq, String cursor, String replayEnd, Map<String, Boolean> devices,
                         long pendingBytes, long dropped, long errors, long replayed, long rebirths,
                         double inflowRate, double replayRate, Map<String, Long> published) {}

    private final String group;
    private final String edge;
    private final Publisher uplink;
    private final Publisher local;
    private final Journal journal;
    private final LongSupplier clock;
    private final Config cfg;

    private volatile State state = State.HOLD;
    private volatile boolean connected;
    private volatile Boolean hostOnline;
    private volatile long lastStateTs = -1;
    private volatile long bdSeq = -1;
    private int seq;
    private long dataMsgCount;

    private Pos cursor;
    private Pos replayEnd = Pos.START;
    private double tokens;
    private long lastRefillMs;
    private long pendingBytes;
    private long holdStartMs; // HOLD에 들어간 시각. 복귀하면 이 시각 − rewindMs 이후를 다시 보낸다

    private final Map<String, Device> devices = new LinkedHashMap<>();
    private final Map<String, Long> aliases = new HashMap<>();
    private long nextAlias = 1;
    private final Map<String, Metric> sysLast = new LinkedHashMap<>();
    private final Set<String> nbirthNames = new HashSet<>();
    private final Deque<byte[]> pendingAcks = new ArrayDeque<>();
    private byte[] shadowReported;

    private final Rate inflow = new Rate(10);
    private final Rate replayOut = new Rate(10);
    private final Rate writeBytes = new Rate(600);

    final AtomicLong errors = new AtomicLong();
    final AtomicLong replayed = new AtomicLong();
    final AtomicLong rebirths = new AtomicLong();
    final AtomicLong localIn = new AtomicLong();
    final Map<String, AtomicLong> published = new ConcurrentHashMap<>();
    private volatile InternalApi.JournalStats stats;

    public UplinkEngine(String group, String edge, Publisher uplink, Publisher local, Journal journal,
                        LongSupplier clock, Config cfg) throws Exception {
        this.group = IdRules.requireNodeId(group, "group");
        this.edge = IdRules.requireNodeId(edge, "edgeNodeId");
        this.uplink = uplink;
        this.local = local;
        this.journal = journal;
        this.clock = clock;
        this.cfg = cfg;
        this.cursor = journal.loadCursor();
        this.pendingBytes = journal.bytesAfter(cursor);
        this.holdStartMs = journal.tsAt(cursor); // 재기동: 마지막으로 보낸 기록의 시각을 끊긴 시각으로 본다
        this.lastRefillMs = clock.getAsLong();
        restoreDefinitions();
        refreshStats();
    }

    /**
     * 재기동 직후에는 로컬 버스 큐에 쌓인 raw가 birth보다 먼저 올 수 있다 (영속 세션).
     * 장치 정의를 cursor.db에 두었다가 되살려 그 raw를 버리지 않는다 (S3-08).
     */
    private void restoreDefinitions() throws Exception {
        journal.metaWithPrefix(META_BIRTH).forEach((k, v) -> {
            try {
                applyBirth(Json.read(v.getBytes(StandardCharsets.UTF_8), LocalBirth.class));
            } catch (RuntimeException e) {
                log.warn("ignoring stored definition {}: {}", k, e.getMessage());
            }
        });
        if (!devices.isEmpty()) log.info("restored {} device definitions", devices.size());
    }

    // ---------------------------------------------------------------- 접속

    /** 접속 시도마다 1 증가(0–255 순환). 저장해 두어 재기동 뒤에도 이어 간다. */
    public long nextBdSeq() {
        try {
            String v = journal.meta(META_BDSEQ);
            long next = v == null ? 0 : (Long.parseLong(v) + 1) % 256;
            journal.putMeta(META_BDSEQ, String.valueOf(next));
            return next;
        } catch (Exception e) {
            throw new IllegalStateException("cannot persist bdSeq", e);
        }
    }

    public byte[] ndeathPayload(long bdSeq) {
        long now = clock.getAsLong();
        return Payload.newBuilder().setTimestamp(now).addMetrics(SparkplugCodec.bdSeqMetric(bdSeq, now)).build().toByteArray();
    }

    public String ndeathTopic() {
        return Topics.Sparkplug.node(group, MsgType.NDEATH, edge);
    }

    public String stateTopic() {
        return Topics.Sparkplug.state(Topics.Sparkplug.hostId(group));
    }

    /** 접속 직후 구독할 토픽 (스펙 03 §6.2-3). */
    public List<String> uplinkSubscriptions() {
        return List.of(stateTopic(), Topics.Sparkplug.node(group, MsgType.NCMD, edge),
                Topics.Iiot.cmdReq(group, edge), Topics.Iiot.shadowDesired(group, edge));
    }

    public void onConnected(long bdSeq) {
        this.connected = true;
        this.bdSeq = bdSeq;
        this.hostOnline = null;
        log.info("connected to site broker (bdSeq={}), waiting for STATE online", bdSeq);
        while (!pendingAcks.isEmpty()) forwardAck(pendingAcks.poll());
        if (shadowReported != null) uplink.publish(Topics.Iiot.shadowReported(group, edge), shadowReported, 1, true);
    }

    public void onDisconnected() {
        if (!connected && state == State.HOLD) return;
        connected = false;
        hostOnline = null;
        hold("site broker disconnected");
    }

    // ---------------------------------------------------------------- 사이트 브로커 → 엣지

    public void onState(byte[] payload) {
        StatePayload s;
        try {
            s = Json.read(payload, StatePayload.class);
        } catch (Exception e) {
            log.warn("invalid STATE payload: {}", e.getMessage());
            return;
        }
        if (s.timestamp() < lastStateTs) return; // 이전 세션의 늦은 STATE (Sparkplug 3.0)
        boolean newer = s.timestamp() > lastStateTs;
        lastStateTs = s.timestamp();
        hostOnline = s.online();
        if (!connected) return;
        if (!s.online()) {
            hold("STATE offline");
        } else if (state == State.HOLD) {
            resume();
        } else if (newer) {
            log.info("primary host re-announced online, rebirth");
            birthAll();
        }
    }

    public void onNcmd(byte[] payload) {
        try {
            if (!SparkplugCodec.isRebirth(SparkplugCodec.decode(payload))) {
                log.warn("ignoring NCMD without Node Control/Rebirth=true");
                return;
            }
        } catch (Exception e) {
            log.warn("invalid NCMD: {}", e.getMessage());
            return;
        }
        if (state == State.HOLD) return;
        rebirths.incrementAndGet();
        log.info("Rebirth requested by NCMD");
        birthAll();
    }

    /** 명령 원문을 검증 없이 그대로 로컬 버스로 넘긴다 (스펙 03 §6.4). 검증은 C04가 한다. */
    public void onCmdReq(byte[] payload) {
        local.publish(Topics.Local.CMD_REQ, payload, 1, false);
        count("CMD_REQ");
    }

    public void onShadowDesired(byte[] payload) {
        local.publish(Topics.Local.SHADOW_DESIRED, payload, 1, true);
        count("SHADOW_DESIRED");
    }

    // ---------------------------------------------------------------- 로컬 버스 → 엣지

    public void onLocalBirth(String deviceId, byte[] payload) {
        localIn.incrementAndGet();
        LocalBirth b;
        try {
            b = Json.read(payload, LocalBirth.class);
        } catch (Exception e) {
            errors.incrementAndGet();
            return;
        }
        if (!deviceId.equals(b.deviceId()) || b.tags() == null) {
            errors.incrementAndGet();
            return;
        }
        boolean changed = applyBirth(b);
        Device d = devices.get(deviceId);
        d.connected = true;
        if (changed) {
            try {
                journal.putMeta(META_BIRTH + deviceId, new String(payload, StandardCharsets.UTF_8));
            } catch (Exception e) {
                log.warn("cannot persist definition of {}: {}", deviceId, e.toString());
            }
            log.info("device {} defined: {} tags ({})", deviceId, d.defs.size(), b.connector());
        }
        Payload.Builder p = Payload.newBuilder().setTimestamp(clock.getAsLong());
        for (TagDef t : d.defs.values()) {
            Metric.Builder m = Metric.newBuilder().setName(t.tag()).setDatatype(SparkplugCodec.dataType(t.type()).getNumber()).setIsNull(true);
            if (t.engUnit() != null) m.setProperties(SparkplugCodec.properties(null, t.engUnit()));
            p.addMetrics(m);
        }
        append(clock.getAsLong(), deviceId, Rec.KIND_BIRTH, p.build().toByteArray(), true);
        // 기동·재연결·태그 구성 변경마다 DBIRTH를 다시 보낸다 (스펙 03 §6.3)
        if (online() && !d.defs.isEmpty() && (changed || !d.birthed)) publishDbirth(d);
    }

    /** 정의를 적용한다. 바뀌었으면 true. */
    private boolean applyBirth(LocalBirth b) {
        LinkedHashMap<String, TagDef> defs = new LinkedHashMap<>();
        for (TagDef t : b.tags()) {
            if (t.type() == null || !IdRules.isMetricName(t.tag())) {
                errors.incrementAndGet();
                continue;
            }
            defs.put(t.tag(), t);
        }
        Device d = devices.computeIfAbsent(b.deviceId(), Device::new);
        if (defs.equals(d.defs)) return false;
        d.defs.clear();
        d.defs.putAll(defs);
        d.last.keySet().retainAll(defs.keySet());
        return true;
    }

    public void onLocalConn(String deviceId, byte[] payload) {
        localIn.incrementAndGet();
        LocalConn c;
        try {
            c = Json.read(payload, LocalConn.class);
        } catch (Exception e) {
            errors.incrementAndGet();
            return;
        }
        Device d = devices.get(deviceId);
        if (d == null || d.defs.isEmpty()) {
            if (c.connected()) errors.incrementAndGet(); // birth보다 conn이 먼저 왔다. birth가 오면 그때 DBIRTH를 보낸다
            return;
        }
        Metric.Builder m = Metric.newBuilder().setName("connected").setTimestamp(c.ts());
        SparkplugCodec.setValue(m, DataType.Boolean, c.connected());
        append(c.ts() > 0 ? c.ts() : clock.getAsLong(), deviceId, Rec.KIND_CONN,
                Payload.newBuilder().setTimestamp(c.ts()).addMetrics(m).build().toByteArray(), true);
        if (!c.connected() && d.connected) {
            d.connected = false;
            if (online() && d.birthed) publishDdeath(d);
            d.birthed = false;
        } else if (c.connected()) {
            d.connected = true;
            if (online() && !d.birthed) publishDbirth(d);
        }
    }

    public void onLocalRaw(String deviceId, byte[] payload) {
        localIn.incrementAndGet();
        Device d = devices.get(deviceId);
        if (d == null || d.defs.isEmpty()) {
            errors.incrementAndGet(); // birth를 받지 못한 장치의 DATA는 보내지 않는다 (스펙 03 §6.2-5)
            return;
        }
        List<LocalTagValue> values;
        try {
            values = Json.readList(payload, LocalTagValue.class);
        } catch (Exception e) {
            errors.incrementAndGet();
            return;
        }
        long ts = 0;
        Payload.Builder p = Payload.newBuilder();
        for (LocalTagValue v : values) {
            TagDef t = v.tag() == null ? null : d.defs.get(v.tag());
            if (t == null) {
                errors.incrementAndGet();
                continue;
            }
            Quality q = v.quality() == null ? Quality.GOOD : v.quality();
            Metric.Builder m = Metric.newBuilder().setName(t.tag()).setTimestamp(v.ts());
            try {
                SparkplugCodec.setValue(m, SparkplugCodec.dataType(t.type()), v.value());
            } catch (RuntimeException e) {
                errors.incrementAndGet();
                SparkplugCodec.setValue(m, SparkplugCodec.dataType(t.type()), null);
                q = Quality.BAD;
            }
            m.setProperties(SparkplugCodec.properties(q, null));
            Metric built = m.build();
            d.last.put(t.tag(), built);
            p.addMetrics(built);
            ts = Math.max(ts, v.ts());
        }
        if (p.getMetricsCount() == 0) return;
        if (ts <= 0) ts = clock.getAsLong();
        Payload norm = p.setTimestamp(ts).build();
        Pos pos = append(ts, deviceId, Rec.KIND_DATA, norm.toByteArray(), false);
        if (!online()) return;
        if (!d.birthed) publishDbirth(d); // conn(true)를 놓쳤어도 데이터가 오면 살아 있는 것이다
        d.connected = true;
        publishDdata(d, norm, false);
        if (state == State.LIVE && pos != null) cursor = pos;
    }

    public void onLocalSys(byte[] payload) {
        localIn.incrementAndGet();
        LocalSys s;
        try {
            s = Json.read(payload, LocalSys.class);
        } catch (Exception e) {
            errors.incrementAndGet();
            return;
        }
        if (s.metrics() == null || s.metrics().isEmpty()) return;
        long ts = s.ts() > 0 ? s.ts() : clock.getAsLong();
        Payload.Builder p = Payload.newBuilder().setTimestamp(ts);
        s.metrics().forEach((k, v) -> {
            if (v == null) return;
            String name = SysMetrics.sparkplugName(k);
            Metric.Builder m = Metric.newBuilder().setName(name).setTimestamp(ts);
            try {
                SparkplugCodec.setValue(m, SysTypes.of(k, v), v);
            } catch (RuntimeException e) {
                errors.incrementAndGet();
                return;
            }
            Metric built = m.build();
            sysLast.put(name, built);
            p.addMetrics(built);
        });
        Payload norm = p.build();
        Pos pos = append(ts, "", Rec.KIND_SYS, norm.toByteArray(), false);
        if (!online()) return;
        publishNdata(norm, false);
        if (state == State.LIVE && pos != null) cursor = pos;
    }

    /** 명령 ACK는 저널을 거치지 않는다 (스펙 03 §6.3). 끊겨 있으면 메모리에 잠시 두었다가 접속하면 보낸다. */
    public void onLocalCmdAck(byte[] payload) {
        localIn.incrementAndGet();
        if (connected) {
            forwardAck(payload);
        } else {
            if (pendingAcks.size() >= ACK_QUEUE_MAX) pendingAcks.poll();
            pendingAcks.add(payload);
        }
    }

    private void forwardAck(byte[] payload) {
        uplink.publish(Topics.Iiot.cmdAck(group, edge), payload, 1, false);
        count("CMD_ACK");
    }

    public void onLocalShadowReported(byte[] payload) {
        localIn.incrementAndGet();
        shadowReported = payload;
        if (connected) uplink.publish(Topics.Iiot.shadowReported(group, edge), payload, 1, true);
        count("SHADOW_REPORTED");
    }

    // ---------------------------------------------------------------- 상태 기계

    private boolean online() {
        return state != State.HOLD;
    }

    private void hold(String why) {
        if (state == State.HOLD) return;
        log.warn("{} → HOLD (cursor {})", why, cursor);
        state = State.HOLD;
        holdStartMs = clock.getAsLong();
        devices.values().forEach(d -> d.birthed = false);
        try {
            journal.saveCursor(cursor);
            pendingBytes = journal.bytesAfter(cursor);
        } catch (Exception e) {
            log.error("cursor save failed: {}", e.toString());
        }
        refreshStats();
    }

    /** STATE online 확인 뒤: NBIRTH·DBIRTH → 커서 되감기 → 밀린 분량이 있으면 REPLAY, 없으면 LIVE. */
    private void resume() {
        try {
            Pos before = cursor;
            if (cfg.rewindMs() > 0 && holdStartMs > 0) cursor = journal.rewindTo(cursor, holdStartMs - cfg.rewindMs());
            replayEnd = journal.head();
            pendingBytes = journal.bytesAfter(cursor);
            state = cursor.before(replayEnd) ? State.REPLAY : State.LIVE;
            tokens = 0;
            lastRefillMs = clock.getAsLong();
            birthAll();
            log.info("STATE online → {} (cursor {} → {}, replay end {})", state, before, cursor, replayEnd);
        } catch (Exception e) {
            log.error("resume failed, staying in HOLD: {}", e.toString());
            state = State.HOLD;
        }
        refreshStats();
    }

    /** 현재 재전송 허용 속도(건/초): 실시간 유입률 × replayFactor. 유입이 없을 때는 replayMinRate. */
    public double replayLimit() {
        return Math.max(cfg.replayMinRate(), inflow.perSecond(clock.getAsLong()) * cfg.replayFactor());
    }

    /** REPLAY일 때 밀린 기록을 제한 속도로 보낸다. 100ms마다 부른다. 보낸 건수를 돌려준다. */
    public int replayStep() {
        if (state != State.REPLAY) return 0;
        long now = clock.getAsLong();
        double limit = replayLimit();
        tokens = Math.min(limit, tokens + limit * (now - lastRefillMs) / 1000.0); // 몰아 보내기는 1초분까지
        lastRefillMs = now;
        int n = (int) Math.min(500, Math.floor(tokens));
        if (n <= 0) return 0;
        int sent = 0;
        try {
            List<Rec> recs = journal.read(cursor, n);
            for (Rec r : recs) {
                if (replayEnd.before(r.pos())) break;
                sendHistorical(r);
                cursor = r.pos();
                pendingBytes = Math.max(0, pendingBytes - r.payload().length);
                sent++;
            }
            tokens -= sent;
            replayed.addAndGet(sent);
            replayOut.add(now, sent);
            if (sent < n || !cursor.before(replayEnd)) finishReplay();
        } catch (Exception e) {
            log.error("replay failed: {}", e.toString());
        }
        return sent;
    }

    private void finishReplay() throws Exception {
        cursor = journal.head(); // replayEnd 뒤의 기록은 들어올 때 바로 보냈다
        pendingBytes = 0;
        state = State.LIVE;
        // 재전송 때문에 DBIRTH를 냈지만 지금은 끊겨 있는 장치는 DDEATH로 되돌린다
        for (Device d : devices.values()) {
            if (d.birthed && !d.connected) {
                publishDdeath(d);
                d.birthed = false;
            }
        }
        log.info("replay complete → LIVE (cursor {})", cursor);
        refreshStats();
    }

    private void sendHistorical(Rec r) throws Exception {
        switch (r.kind()) {
            case Rec.KIND_DATA -> {
                Device d = devices.get(r.deviceId());
                if (d == null || d.defs.isEmpty()) {
                    errors.incrementAndGet();
                    return;
                }
                if (!d.birthed) publishDbirth(d);
                publishDdata(d, Payload.parseFrom(r.payload()), true);
            }
            case Rec.KIND_SYS -> publishNdata(Payload.parseFrom(r.payload()), true);
            default -> { } // birth 정의와 conn은 현재 상태를 BIRTH·DEATH로 이미 알렸다
        }
    }

    /** 1초마다: 세그먼트 커밋 → 커서 저장 (스펙 03 §7.2). */
    public void tickSecond() {
        try {
            journal.saveCursor(cursor);
        } catch (Exception e) {
            log.error("journal commit failed: {}", e.toString());
        }
        refreshStats();
    }

    /** 보존 기간·용량 정리 (스펙 03 §7.1). */
    public void maintain() {
        try {
            Pos c = journal.maintain(cursor);
            if (!c.equals(cursor)) {
                cursor = c;
                pendingBytes = journal.bytesAfter(cursor);
            }
        } catch (Exception e) {
            log.error("journal maintenance failed: {}", e.toString());
        }
    }

    private Pos append(long ts, String deviceId, int kind, byte[] payload, boolean stateEvent) {
        long now = clock.getAsLong();
        try {
            Pos pos = journal.append(ts, deviceId, kind, payload);
            inflow.add(now, 1);
            writeBytes.add(now, payload.length);
            if (state == State.HOLD) pendingBytes += payload.length;
            else if (state == State.LIVE && stateEvent) cursor = pos;
            return pos;
        } catch (Exception e) {
            errors.incrementAndGet();
            log.error("journal append failed: {}", e.toString());
            return null;
        }
    }

    // ---------------------------------------------------------------- 지표

    private void refreshStats() {
        long now = clock.getAsLong();
        long oldestAge = 0;
        if (state != State.LIVE) {
            try {
                long ts = journal.oldestTsAfter(cursor);
                if (ts > 0) oldestAge = Math.max(0, (now - ts) / 1000);
            } catch (Exception ignored) {
                // 다음 주기에 다시
            }
        }
        double bytesPerSec = writeBytes.perSecond(now) * 1.5; // SQLite 행·페이지 오버헤드 어림
        double remainH = bytesPerSec <= 0 ? 9999 : Math.min(9999, journal.remainingBytes() / bytesPerSec / 3600.0);
        stats = new InternalApi.JournalStats(EdgeVersion.VERSION, state.name(), state == State.LIVE ? 0 : pendingBytes,
                Math.round(remainH * 10) / 10.0, oldestAge, journal.droppedTotal(),
                state == State.REPLAY ? Math.round(replayOut.perSecond(now) * 10) / 10.0 : 0, errors.get());
    }

    /** 스펙 03 §7.3 지표. C05가 가져간다. */
    public InternalApi.JournalStats stats() {
        return stats;
    }

    public Status status() {
        Map<String, Long> pub = new LinkedHashMap<>();
        published.forEach((k, v) -> pub.put(k, v.get()));
        Map<String, Boolean> dev = new LinkedHashMap<>();
        devices.values().forEach(d -> dev.put(d.id, d.birthed));
        long now = clock.getAsLong();
        return new Status(state, group, edge, connected, hostOnline, bdSeq, seq, cursor.toString(), replayEnd.toString(),
                dev, pendingBytes, journal.droppedTotal(), errors.get(), replayed.get(), rebirths.get(),
                inflow.perSecond(now), replayOut.perSecond(now), pub);
    }

    public State state() {
        return state;
    }

    public String group() {
        return group;
    }

    public String edge() {
        return edge;
    }

    Pos cursor() {
        return cursor;
    }

    // ---------------------------------------------------------------- Sparkplug 발행

    /** NBIRTH(seq 0) → 연결된 장치의 DBIRTH 전부 (스펙 03 §6.2-4, §6.4 Rebirth). */
    private void birthAll() {
        long now = clock.getAsLong();
        seq = 0;
        Payload.Builder nb = Payload.newBuilder().setTimestamp(now).setSeq(takeSeq());
        nb.addMetrics(SparkplugCodec.bdSeqMetric(bdSeq, now));
        nb.addMetrics(SparkplugCodec.setValue(Metric.newBuilder().setName(SparkplugCodec.REBIRTH).setTimestamp(now), DataType.Boolean, false));
        nbirthNames.clear();
        // 표준 헬스 메트릭은 값이 아직 없어도 정의한다
        Map<String, Metric> sys = new LinkedHashMap<>();
        SysTypes.TYPES.forEach((k, t) -> sys.put(SysMetrics.sparkplugName(k),
                Metric.newBuilder().setName(SysMetrics.sparkplugName(k)).setTimestamp(now).setDatatype(t.getNumber()).setIsNull(true).build()));
        sys.putAll(sysLast);
        sys.put(SysMetrics.sparkplugName(SysMetrics.JOURNAL_STATE), SparkplugCodec.setValue(Metric.newBuilder()
                .setName(SysMetrics.sparkplugName(SysMetrics.JOURNAL_STATE)).setTimestamp(now), DataType.String, state.name()).build());
        sys.put(SysMetrics.sparkplugName(SysMetrics.AGENT_VER), SparkplugCodec.setValue(Metric.newBuilder()
                .setName(SysMetrics.sparkplugName(SysMetrics.AGENT_VER)).setTimestamp(now), DataType.String, EdgeVersion.VERSION).build());
        sys.values().forEach(m -> {
            nb.addMetrics(m);
            nbirthNames.add(m.getName());
        });
        publish(Topics.Sparkplug.node(group, MsgType.NBIRTH, edge), nb.build().toByteArray(), MsgType.NBIRTH);
        for (Device d : devices.values()) {
            d.birthed = false;
            if (d.connected && !d.defs.isEmpty()) publishDbirth(d);
        }
    }

    private void publishDbirth(Device d) {
        long now = clock.getAsLong();
        Payload.Builder p = Payload.newBuilder().setTimestamp(now).setSeq(takeSeq());
        for (TagDef t : d.defs.values()) {
            Metric last = d.last.get(t.tag());
            DataType dt = SparkplugCodec.dataType(t.type());
            Metric.Builder m = last != null && last.getDatatype() == dt.getNumber()
                    ? Metric.newBuilder(last).clearProperties()
                    : Metric.newBuilder().setName(t.tag()).setTimestamp(now).setDatatype(dt.getNumber()).setIsNull(true);
            m.setAlias(alias(d.id, t));
            m.setProperties(SparkplugCodec.properties(last == null ? Quality.GOOD : SparkplugCodec.quality(last), t.engUnit()));
            p.addMetrics(m);
        }
        // DBIRTH는 나누지 않는다 (정의 전체가 한 메시지에 있어야 한다)
        publish(Topics.Sparkplug.device(group, MsgType.DBIRTH, edge, d.id), p.build().toByteArray(), MsgType.DBIRTH);
        d.birthed = true;
    }

    private void publishDdeath(Device d) {
        long now = clock.getAsLong();
        publish(Topics.Sparkplug.device(group, MsgType.DDEATH, edge, d.id),
                Payload.newBuilder().setTimestamp(now).setSeq(takeSeq()).build().toByteArray(), MsgType.DDEATH);
    }

    /** 한 수집 주기가 DDATA 1건. DATA는 alias만 싣는다. 256KB를 넘으면 나눈다 (스펙 03 §6.3). */
    private void publishDdata(Device d, Payload norm, boolean historical) {
        List<Metric> metrics = new ArrayList<>(norm.getMetricsCount());
        for (Metric src : norm.getMetricsList()) {
            TagDef t = d.defs.get(src.getName());
            if (t == null || SparkplugCodec.dataType(t.type()).getNumber() != src.getDatatype()) {
                errors.incrementAndGet(); // 기록된 뒤 태그 구성이 바뀌었다
                continue;
            }
            Metric.Builder m = Metric.newBuilder(src).clearName().setAlias(alias(d.id, t));
            if (historical) m.setIsHistorical(true);
            metrics.add(m.build());
        }
        if (metrics.isEmpty()) return;
        String topic = Topics.Sparkplug.device(group, MsgType.DDATA, edge, d.id);
        for (List<Metric> chunk : chunks(metrics)) {
            Payload p = Payload.newBuilder().setTimestamp(norm.getTimestamp()).setSeq(takeDataSeq()).addAllMetrics(chunk).build();
            publish(topic, p.toByteArray(), MsgType.DDATA);
        }
    }

    /** NDATA _sys/*. NBIRTH에 없는 이름이 나오면 먼저 BIRTH를 다시 낸다 (재전송분에서는 그 메트릭을 뺀다). */
    private void publishNdata(Payload norm, boolean historical) {
        List<Metric> metrics = new ArrayList<>();
        boolean unknown = false;
        for (Metric src : norm.getMetricsList()) {
            if (!nbirthNames.contains(src.getName())) {
                if (historical) continue;
                unknown = true;
            }
            metrics.add(historical ? Metric.newBuilder(src).setIsHistorical(true).build() : src);
        }
        if (metrics.isEmpty()) return;
        if (unknown) birthAll();
        Payload p = Payload.newBuilder().setTimestamp(norm.getTimestamp()).setSeq(takeDataSeq()).addAllMetrics(metrics).build();
        publish(Topics.Sparkplug.node(group, MsgType.NDATA, edge), p.toByteArray(), MsgType.NDATA);
    }

    static List<List<Metric>> chunks(List<Metric> metrics) {
        List<List<Metric>> out = new ArrayList<>();
        List<Metric> cur = new ArrayList<>();
        int size = 64; // 페이로드 머리 여유
        for (Metric m : metrics) {
            int s = m.getSerializedSize() + 4;
            if (!cur.isEmpty() && size + s > MAX_PAYLOAD) {
                out.add(cur);
                cur = new ArrayList<>();
                size = 64;
            }
            cur.add(m);
            size += s;
        }
        if (!cur.isEmpty()) out.add(cur);
        return out;
    }

    private void publish(String topic, byte[] payload, MsgType type) {
        count(type.name());
        uplink.publish(topic, payload, 0, false);
    }

    private void count(String type) {
        published.computeIfAbsent(type, k -> new AtomicLong()).incrementAndGet();
    }

    private int takeSeq() {
        int s = seq;
        seq = (seq + 1) % 256;
        return s;
    }

    /** DATA용 seq. 시험 모드에서는 N번째마다 한 값을 건너뛴다 (S3-07 seq 누락 주입). */
    private int takeDataSeq() {
        dataMsgCount++;
        if (cfg.seqSkipEvery() > 0 && dataMsgCount % cfg.seqSkipEvery() == 0) {
            seq = (seq + 1) % 256;
            log.warn("test mode: skipped one seq value");
        }
        return takeSeq();
    }

    /** alias는 노드 전체에서 유일하다 (장치·태그·타입 기준. 타입이 바뀌면 새 alias). */
    private long alias(String deviceId, TagDef t) {
        return aliases.computeIfAbsent(deviceId + '\u0000' + t.tag() + '\u0000' + t.type(), k -> nextAlias++);
    }

    /** 최근 N초의 초당 평균. */
    static final class Rate {
        private final long[] buckets;
        private long lastSec = -1;

        Rate(int windowSec) {
            buckets = new long[windowSec];
        }

        void add(long nowMs, long n) {
            roll(nowMs);
            buckets[(int) (lastSec % buckets.length)] += n;
        }

        double perSecond(long nowMs) {
            roll(nowMs);
            long sum = 0;
            for (long b : buckets) sum += b;
            return (double) sum / buckets.length;
        }

        private void roll(long nowMs) {
            long sec = nowMs / 1000;
            if (lastSec < 0 || sec - lastSec > buckets.length) {
                java.util.Arrays.fill(buckets, 0);
                lastSec = sec;
            }
            while (lastSec < sec) {
                lastSec++;
                buckets[(int) (lastSec % buckets.length)] = 0;
            }
        }
    }
}
