package com.myiot.edge.uplink;

import com.myiot.contracts.IdRules;
import com.myiot.contracts.Json;
import com.myiot.contracts.MsgType;
import com.myiot.contracts.SysMetrics;
import com.myiot.contracts.Topics;
import com.myiot.contracts.edgeconfig.EdgeConfig;
import com.myiot.contracts.payload.DataAck;
import com.myiot.contracts.payload.JidRanges;
import com.myiot.contracts.payload.LocalBirth;
import com.myiot.contracts.payload.LocalConn;
import com.myiot.contracts.payload.LocalSys;
import com.myiot.contracts.payload.LocalTagValue;
import com.myiot.contracts.payload.Quality;
import com.myiot.contracts.payload.StatePayload;
import com.myiot.contracts.payload.TagDef;
import com.myiot.contracts.sparkplug.SparkplugCodec;
import com.myiot.edge.common.EdgeVersion;
import com.myiot.edge.uplink.flow.RttStats;
import com.myiot.edge.uplink.flow.Sampler;
import com.myiot.edge.uplink.flow.StageController;
import com.myiot.edge.uplink.flow.TagGroups;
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
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import org.eclipse.tahu.protobuf.SparkplugBProto.DataType;
import org.eclipse.tahu.protobuf.SparkplugBProto.Payload;
import org.eclipse.tahu.protobuf.SparkplugBProto.Payload.Metric;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * C03 업링크 핵심 로직 (스펙 03 §6, §7.2, B02). MQTT 연결과 떨어져 있어 브로커 없이 시험할 수 있다.
 * 모든 메서드는 엔진 실행기 한 스레드에서만 부른다. 카운터와 상태는 다른 스레드에서 읽어도 된다.
 *
 * <pre>
 * 로컬 버스에서 받은 것은 모두 저널에 먼저 쓴다 (명령·ACK·섀도는 저널을 거치지 않는다).
 * 로컬 버스 PUBACK은 저널 커밋 뒤에 보낸다 (LocalAckGate).
 * 행 상태: 0 미송신 → 1 송신·미확인 → 2 확인 / 3 송신 완료(확인 불필요). 확인받은 행만 지울 수 있다.
 *
 * LIVE      : 실시간 전송, 밀린 행 없음.
 * HOLD      : 연결 끊김 또는 STATE offline. 쓰기만 한다.
 * REPLAY    : 미송신 행을 is_historical=true(tier=backfill)로 제한 속도 전송. 새 행은 바로 보낸다.
 * CONGESTED : (ack 방식) 혼잡 단계 S1 이상 또는 송신 윈도우 포화. 실시간은 샘플링(1/N)만.
 *
 * ack 방식: 브리지에서 data/ack를 한 번이라도 받으면 켠다. DDATA에 jid·tier를 싣고, 미확인 행은 ackTimeout 뒤 재전송.
 * 커서 방식(N-1 브리지): data/ack를 못 받았으면 보낸 행을 바로 3(완료)으로 두고, 재접속 때 끊긴 시각 − 10초로 되감는다.
 * </pre>
 */
public final class UplinkEngine {
    private static final Logger log = LoggerFactory.getLogger(UplinkEngine.class);
    public static final int MAX_PAYLOAD = 256 * 1024;
    private static final String META_BIRTH = "birth:";
    private static final String META_BDSEQ = "bdSeq";
    private static final String META_ACK_CAPABLE = "ack_capable";
    private static final int ACK_QUEUE_MAX = 1000;
    public static final String TIER_LIVE = "live";
    public static final String TIER_BACKFILL = "backfill";

    public enum State { LIVE, HOLD, REPLAY, CONGESTED }

    /**
     * B02 흐름 제어 값.
     *
     * @param windowRows      송신 윈도우: 미확인 행 수 한도 (2,000)
     * @param windowBytes     송신 윈도우: 미확인 바이트 한도 (8MB)
     * @param realtimeReserve 윈도우 중 실시간 예약 비율 (0.2). 백필은 나머지만 쓴다
     * @param minAckTimeoutMs ackTimeout 하한 (30초)
     * @param maxAckTimeoutMs ackTimeout 상한 (300초)
     * @param ackFallbackMs   ack 방식에서 미확인 행이 있는데 이만큼 ack가 없으면 커서 방식으로 되돌린다 (브리지 하향)
     * @param historicalAfterMs 송신 시점에 메트릭 시각이 이보다 오래면 is_historical=true (5초)
     * @param localAckBatch   PUBACK 대기가 이만큼 쌓이면 1초를 기다리지 않고 커밋한다
     */
    public record Flow(int windowRows, long windowBytes, double realtimeReserve, long minAckTimeoutMs, long maxAckTimeoutMs,
                       long ackFallbackMs, long historicalAfterMs, StageController.Thresholds stages, int localAckBatch) {
        public static final Flow DEFAULT = new Flow(2000, 8L * 1024 * 1024, 0.2, 30_000, 300_000, 600_000, 5_000,
                StageController.Thresholds.DEFAULT, 50);
    }

    /** 저널·재전송 설정 (엣지 설정 번들의 journal, .env의 IIOT_JOURNAL_*) + B02 흐름 제어. */
    public record Config(long rewindMs, int replayFactor, double replayMinRate, int seqSkipEvery, Flow flow) {
        public static final Config DEFAULT = new Config(10_000, 5, 1, 0);

        public Config(long rewindMs, int replayFactor, double replayMinRate, int seqSkipEvery) {
            this(rewindMs, replayFactor, replayMinRate, seqSkipEvery, Flow.DEFAULT);
        }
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
                         long bdSeq, int nextSeq, boolean ackMode, String uplinkMode, long nextJid, long scanJid,
                         long unsent, long unacked, Map<String, Boolean> devices,
                         long pendingBytes, long dropped, long errors, long replayed, long resent, long rebirths,
                         double inflowRate, double replayRate, Integer backfillMaxKBps, Map<String, Long> published) {}

    private final String group;
    private final String edge;
    private final Publisher uplink;
    private final Publisher local;
    private final Journal journal;
    private final LongSupplier clock;
    private final Config cfg;
    private final Flow flow;

    private volatile State state = State.HOLD;
    private volatile boolean connected;
    private volatile Boolean hostOnline;
    private volatile long lastStateTs = -1;
    private volatile long bdSeq = -1;
    private int seq;
    private long dataMsgCount;

    private double tokens;
    private long lastRefillMs;
    private long holdStartMs; // HOLD에 들어간 시각. 커서 방식 복귀 때 이 시각 − rewindMs 이후를 다시 보낸다
    private long lastSentTs;
    private long savedLastSentTs;
    private long scanJid;     // 백필 읽기 위치 (이 jid 다음부터)

    // B02 ack 방식
    private volatile boolean ackMode;
    private long lastAckMs;
    private long trackedSinceAck; // 마지막 ack 뒤에 확인 대상으로 보낸 행 수 (브리지 하향 감지)
    private long onlineSinceMs;
    private volatile DataAck.Backfill grant;
    private final TreeMap<Long, long[]> inflight = new TreeMap<>(); // jid → {송신 시각, 바이트, 수집 시각}
    private long inflightBytes;
    private long liveBlockedMs = -1;
    private final RttStats rtt = new RttStats(512, 60_000); // 최근 60초
    private final StageController stages;
    private final Sampler sampler = new Sampler(TagGroups.NONE);
    private final LocalAckGate localAcks = new LocalAckGate();
    private volatile boolean subscribeCmd = true;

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
    final AtomicLong resent = new AtomicLong();
    final AtomicLong localbusDropped = new AtomicLong();
    final AtomicLong dataAcks = new AtomicLong();
    final Map<String, AtomicLong> published = new ConcurrentHashMap<>();
    private volatile UplinkStats stats;

    public UplinkEngine(String group, String edge, Publisher uplink, Publisher local, Journal journal,
                        LongSupplier clock, Config cfg) throws Exception {
        this.group = IdRules.requireNodeId(group, "group");
        this.edge = IdRules.requireNodeId(edge, "edgeNodeId");
        this.uplink = uplink;
        this.local = local;
        this.journal = journal;
        this.clock = clock;
        this.cfg = cfg;
        this.flow = cfg.flow() == null ? Flow.DEFAULT : cfg.flow();
        this.stages = new StageController(flow.stages());
        journal.onCommit(localAcks::release);
        this.lastSentTs = journal.lastSentTs();
        this.savedLastSentTs = lastSentTs;
        this.holdStartMs = lastSentTs; // 재기동: 마지막으로 보낸 기록의 시각을 끊긴 시각으로 본다
        this.ackMode = "1".equals(journal.meta(META_ACK_CAPABLE));
        this.lastRefillMs = clock.getAsLong();
        restoreDefinitions();
        refreshStats();
    }

    /** 업링크 설정 (B02 config.uplink): 태그 그룹, 명령 채널 구독 여부. */
    public void applySettings(EdgeConfig.Uplink u) {
        sampler.setGroups(TagGroups.from(u));
        subscribeCmd = u == null || u.subscribeCmd() == null || u.subscribeCmd();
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

    /** 접속 직후 구독할 토픽 (스펙 03 §6.2-3, B02 data/ack). subscribeCmd=false면 cmd/req를 구독하지 않는다 (B11 D형). */
    public List<String> uplinkSubscriptions() {
        List<String> out = new ArrayList<>(List.of(stateTopic(), Topics.Sparkplug.node(group, MsgType.NCMD, edge)));
        if (subscribeCmd) out.add(Topics.Iiot.cmdReq(group, edge));
        out.add(Topics.Iiot.shadowDesired(group, edge));
        out.add(Topics.Iiot.dataAck(group, edge));
        return out;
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

    /**
     * data/ack (B02): 브리지가 Kafka 적재를 끝낸 jid 범위. 처음 받으면 ack 방식으로 바꾼다.
     * 송신·미확인 행을 2(확인)로 두고 왕복 시간을 잰다. 시간 초과로 되돌린 행이 늦게 확인돼도 2로 둔다.
     */
    public void onDataAck(byte[] payload) {
        DataAck a;
        try {
            a = Json.read(payload, DataAck.class);
        } catch (Exception e) {
            log.warn("invalid data/ack: {}", e.getMessage());
            return;
        }
        if (a.edgeNodeId() != null && !edge.equals(a.edgeNodeId())) {
            log.warn("data/ack for {} ignored", a.edgeNodeId());
            return;
        }
        long now = clock.getAsLong();
        dataAcks.incrementAndGet();
        if (!ackMode) {
            ackMode = true;
            log.info("data/ack received from bridge → ack mode (B02)");
            try {
                journal.putMeta(META_ACK_CAPABLE, "1");
            } catch (Exception e) {
                log.warn("cannot persist ack mode: {}", e.toString());
            }
        }
        lastAckMs = now;
        trackedSinceAck = 0;
        grant = a.backfill();
        if (a.ranges() == null) return;
        try {
            List<long[]> valid = new ArrayList<>();
            for (long[] r : a.ranges()) if (r != null && r.length >= 2 && r[0] <= r[1]) valid.add(r);
            for (long[] r : JidRanges.merge(valid)) {
                var sub = inflight.subMap(r[0], true, r[1], true);
                for (long[] f : sub.values()) {
                    rtt.add(now, now - f[0]);
                    inflightBytes -= f[1];
                }
                sub.clear();
                journal.markAcked(r[0], r[1]);
            }
            if (inflight.isEmpty()) inflightBytes = 0;
        } catch (Exception e) {
            log.error("applying data/ack failed: {}", e.toString());
        }
        updateState();
    }

    // ---------------------------------------------------------------- 로컬 버스 → 엣지

    /**
     * 로컬 버스 메시지 1건 (B02 PUBACK 커밋 후 전송, F14). ack는 저널 커밋 뒤에 부른다.
     * 처리해도 커밋 대기 행이 없으면(저널 제외 메시지, 오류) 바로 내보낸다. 대기가 localAckBatch에 닿으면 바로 커밋한다.
     */
    public void localReceived(Runnable ack, Runnable handler) {
        localAcks.hold(ack);
        try {
            handler.run();
        } finally {
            if (journal.uncommitted() == 0) {
                localAcks.release();
            } else if (localAcks.size() >= flow.localAckBatch()) {
                commitJournal();
            }
        }
    }

    /** 주기 커밋 (엣지 설정 journal.commitMs, 기본 1초. 점검 B-05). 커밋 후크가 PUBACK을 내보낸다. */
    public void commitTick() {
        commitJournal();
    }

    /** commitMs / 10 (기본 100ms)마다: PUBACK이 기다리고 있으면 커밋한다 (Mosquitto max_inflight_messages 안에서 흐름이 멈추지 않게). */
    public void flushLocalAcks() {
        if (localAcks.size() > 0) commitJournal();
    }

    int pendingLocalAcks() {
        return localAcks.size();
    }

    private void commitJournal() {
        try {
            journal.commit(); // 커밋 후크가 PUBACK을 내보낸다
        } catch (Exception e) {
            log.error("journal commit failed: {}", e.toString());
        }
    }

    public void onLocalBirth(String deviceId, byte[] payload) {
        localIn.incrementAndGet();
        LocalBirth b;
        try {
            b = Json.read(payload, LocalBirth.class);
        } catch (Exception e) {
            errors.incrementAndGet();
            localbusDropped.incrementAndGet();
            return;
        }
        if (!deviceId.equals(b.deviceId()) || b.tags() == null) {
            errors.incrementAndGet();
            localbusDropped.incrementAndGet();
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
        // 정의·연결 기록은 재전송하지 않는다 (현재 상태를 BIRTH·DEATH로 알린다) → 바로 완료(3)
        append(clock.getAsLong(), deviceId, Rec.KIND_BIRTH, p.build().toByteArray(), Journal.DONE);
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
            localbusDropped.incrementAndGet();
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
                Payload.newBuilder().setTimestamp(c.ts()).addMetrics(m).build().toByteArray(), Journal.DONE);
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
            localbusDropped.incrementAndGet();
            return;
        }
        List<LocalTagValue> values;
        try {
            values = Json.readList(payload, LocalTagValue.class);
        } catch (Exception e) {
            errors.incrementAndGet();
            localbusDropped.incrementAndGet();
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
        byte[] bytes = norm.toByteArray();
        if (!online()) {
            append(ts, deviceId, Rec.KIND_DATA, bytes, Journal.UNSENT);
            return;
        }
        if (!d.birthed) publishDbirth(d); // conn(true)를 놓쳤어도 데이터가 오면 살아 있는 것이다
        d.connected = true;
        // 실시간으로 보낼 것을 먼저 고른다: 행 전체를 보내면 그 상태로 기록하고 jid를 싣는다
        Sampler.Pick pick = sampler.pick(d.id, norm.getMetricsList(), stages.divisor());
        boolean whole = pick.all() && windowAllows(bytes.length, false);
        if (pick.all() && !whole) liveBlockedMs = clock.getAsLong();
        int st = whole ? (ackMode ? Journal.SENT : Journal.DONE) : Journal.UNSENT;
        Pos pos = append(ts, deviceId, Rec.KIND_DATA, bytes, st);
        if (whole) {
            if (pos == null) {
                publishDdata(d, norm, false, Map.of("tier", TIER_LIVE)); // 저널 쓰기 실패: 실시간만이라도
            } else {
                publishDdata(d, norm, false, props(pos.id(), TIER_LIVE));
                sent(pos.id(), bytes.length, ts, st);
            }
        } else {
            // 일부만(샘플 또는 즉시 예외) jid 없이 보낸다. 행은 미송신으로 남아 백필된다 (중복만 생긴다)
            List<Metric> part = pick.all() ? pick.exceptions() : pick.metrics();
            if (!part.isEmpty()) publishDdata(d, norm.toBuilder().clearMetrics().addAllMetrics(part).build(), false, Map.of("tier", TIER_LIVE));
        }
        updateState();
    }

    public void onLocalSys(byte[] payload) {
        localIn.incrementAndGet();
        LocalSys s;
        try {
            s = Json.read(payload, LocalSys.class);
        } catch (Exception e) {
            errors.incrementAndGet();
            localbusDropped.incrementAndGet();
            return;
        }
        if (s.metrics() == null || s.metrics().isEmpty()) return;
        long ts = s.ts() > 0 ? s.ts() : clock.getAsLong();
        // B02 지표는 C03이 직접 채운다 (C05가 아직 모르는 값이어도 _sys/*로 나가게)
        Map<String, Object> metrics = new LinkedHashMap<>(s.metrics());
        refreshStats();
        metrics.putAll(b02Metrics(stats));
        Payload.Builder p = Payload.newBuilder().setTimestamp(ts);
        metrics.forEach((k, v) -> {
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
        boolean live = online();
        append(ts, "", Rec.KIND_SYS, norm.toByteArray(), live ? Journal.DONE : Journal.UNSENT);
        if (live) publishNdata(norm, false);
    }

    static Map<String, Object> b02Metrics(UplinkStats st) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put(SysMetrics.UPLINK_MODE, st.uplinkMode());
        m.put(SysMetrics.SAMPLING_DIVISOR, st.samplingDivisor());
        m.put(SysMetrics.JOURNAL_UNACKED, st.journalUnacked());
        m.put(SysMetrics.JOURNAL_UNSENT, st.journalUnsent());
        m.put(SysMetrics.JOURNAL_COMPLETE_UNTIL_TS, st.journalCompleteUntilTs());
        m.put(SysMetrics.JOURNAL_RESENT, st.journalResent());
        m.put(SysMetrics.ACK_RTT_P95_MS, st.ackRttP95Ms());
        m.put(SysMetrics.LOCALBUS_DROPPED, st.localbusDropped());
        m.put(SysMetrics.BUFFER_FULL_WARN, st.bufferFullWarn());
        m.put(SysMetrics.JOURNAL_STATE, st.journalState());
        return m;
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

    // ---------------------------------------------------------------- 송신 윈도우 · 행 상태

    private static Map<String, String> props(long jid, String tier) {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("jid", JidRanges.format(List.of(new long[] {jid, jid})));
        m.put("tier", tier);
        return m;
    }

    /** ack 방식일 때만 윈도우를 본다. 백필은 실시간 예약분(20%)을 남긴다. 비어 있으면 큰 행 1건은 보낸다. */
    private boolean windowAllows(long bytes, boolean backfill) {
        if (!ackMode) return true;
        if (inflight.isEmpty()) return true;
        double share = backfill ? 1.0 - flow.realtimeReserve() : 1.0;
        return inflight.size() < (long) (flow.windowRows() * share) && inflightBytes + bytes <= (long) (flow.windowBytes() * share);
    }

    private boolean windowFull() {
        return ackMode && (inflight.size() >= flow.windowRows() || inflightBytes >= flow.windowBytes());
    }

    /** 보낸 행을 기록한다 (상태는 이미 st로 바뀌어 있다). */
    private void sent(long jid, long bytes, long ts, int st) {
        if (st == Journal.SENT) {
            inflight.put(jid, new long[] {clock.getAsLong(), bytes, ts});
            inflightBytes += bytes;
            trackedSinceAck++;
        }
        lastSentTs = Math.max(lastSentTs, ts);
    }

    /** ackTimeout = min(300초, max(30초, ack 왕복 p95 × 3)) (B02). */
    public long ackTimeoutMs() {
        return Math.min(flow.maxAckTimeoutMs(), Math.max(flow.minAckTimeoutMs(), rtt.p95(clock.getAsLong()) * 3));
    }

    /** 시간 초과한 미확인 행을 미송신으로 되돌린다. 되돌린 행 수. */
    int resendTimedOut() {
        if (inflight.isEmpty()) return 0;
        long now = clock.getAsLong();
        long timeout = ackTimeoutMs();
        List<Long> expired = new ArrayList<>();
        for (Map.Entry<Long, long[]> e : inflight.entrySet()) if (now - e.getValue()[0] >= timeout) expired.add(e.getKey());
        if (expired.isEmpty()) return 0;
        for (Long j : expired) inflightBytes -= inflight.remove(j)[1];
        if (inflight.isEmpty()) inflightBytes = 0;
        try {
            for (long[] r : JidRanges.compress(expired)) journal.revertSent(r[0], r[1]);
        } catch (Exception e) {
            log.error("revert timed-out rows failed: {}", e.toString());
        }
        resent.addAndGet(expired.size());
        scanJid = Math.min(scanJid, expired.get(0) - 1);
        log.warn("{} rows not acknowledged within {} ms → resend", expired.size(), timeout);
        return expired.size();
    }

    /** 송신·미확인 전부를 미송신으로 (재접속). */
    private void revertAllInflight() throws Exception {
        if (inflight.isEmpty()) return;
        List<Long> all = new ArrayList<>(inflight.keySet());
        for (long[] r : JidRanges.compress(all)) journal.revertSent(r[0], r[1]);
        resent.addAndGet(all.size());
        inflight.clear();
        inflightBytes = 0;
    }

    // ---------------------------------------------------------------- 상태 기계

    private boolean online() {
        return state != State.HOLD;
    }

    private void hold(String why) {
        if (state == State.HOLD) return;
        log.warn("{} → HOLD", why);
        state = State.HOLD;
        holdStartMs = clock.getAsLong();
        devices.values().forEach(d -> d.birthed = false);
        try {
            journal.commit();
            saveLastSentTs();
        } catch (Exception e) {
            log.error("journal commit failed: {}", e.toString());
        }
        refreshStats();
    }

    /**
     * STATE online 확인 뒤: (ack 방식) 미확인 행을 미송신으로 되돌린다 / (커서 방식) 끊긴 시각 − rewindMs로 되감는다
     * → NBIRTH·DBIRTH → 밀린 행이 있으면 REPLAY, 없으면 LIVE.
     */
    private void resume() {
        try {
            long n0 = journal.unsentCount();
            if (ackMode) {
                revertAllInflight();
            } else if (cfg.rewindMs() > 0 && holdStartMs > 0) {
                journal.rewindDone(holdStartMs - cfg.rewindMs());
            }
            scanJid = 0;
            tokens = 0;
            lastRefillMs = clock.getAsLong();
            onlineSinceMs = clock.getAsLong();
            state = State.LIVE;
            birthAll();
            updateState();
            log.info("STATE online → {} (unsent {} → {}, ack mode {})", state, n0, journal.unsentCount(), ackMode);
        } catch (Exception e) {
            log.error("resume failed, staying in HOLD: {}", e.toString());
            state = State.HOLD;
        }
        refreshStats();
    }

    /** HOLD가 아닐 때 상태를 다시 정한다: CONGESTED > REPLAY > LIVE. */
    private void updateState() {
        if (state == State.HOLD) return;
        State next;
        if (ackMode && (stages.stage() > 0 || windowFull())) next = State.CONGESTED;
        else if (journal.unsentCount() > 0) next = State.REPLAY;
        else next = State.LIVE;
        if (next == state) return;
        State prev = state;
        state = next;
        if (next == State.LIVE) {
            // 재전송 때문에 DBIRTH를 냈지만 지금은 끊겨 있는 장치는 DDEATH로 되돌린다
            for (Device d : devices.values()) {
                if (d.birthed && !d.connected) {
                    publishDdeath(d);
                    d.birthed = false;
                }
            }
        }
        log.info("journal state {} → {} (unsent {}, unacked {}, mode {})", prev, next, journal.unsentCount(), inflight.size(), stages.mode());
        refreshStats();
    }

    /** 커서 방식 재전송 속도(건/초): 실시간 유입률 × replayFactor. 유입이 없을 때는 replayMinRate. */
    public double replayLimit() {
        return Math.max(cfg.replayMinRate(), inflow.perSecond(clock.getAsLong()) * cfg.replayFactor());
    }

    /**
     * 미송신 행을 제한 속도로 보낸다 (백필). 100ms마다 부른다. 보낸 건수를 돌려준다.
     * 속도: 브리지 허가(backfill.maxKBps)가 있으면 그 바이트 속도, 허가가 없거나 N-1 브리지면 실시간 유입률 × 5.
     * allowed=false면 보내지 않는다. ack 방식에서는 송신 윈도우의 80%까지만 쓴다.
     */
    public int replayStep() {
        if (state == State.HOLD) return 0;
        if (journal.unsentCount() <= 0) {
            updateState();
            return 0;
        }
        long now = clock.getAsLong();
        DataAck.Backfill g = ackMode ? grant : null;
        boolean byBytes = g != null;
        if (byBytes && !g.allowed()) {
            lastRefillMs = now;
            tokens = 0;
            return 0;
        }
        double limit = byBytes ? Math.max(1, g.maxKBps()) * 1024.0 : replayLimit();
        tokens = Math.min(limit, tokens + limit * (now - lastRefillMs) / 1000.0); // 몰아 보내기는 1초분까지
        lastRefillMs = now;
        int n = byBytes ? 500 : (int) Math.min(500, Math.floor(tokens));
        if (n <= 0 || tokens <= 0) return 0;
        int sent = 0;
        try {
            List<Rec> recs = journal.readUnsent(scanJid, n);
            if (recs.isEmpty()) {
                if (scanJid > 0) scanJid = 0; // 되돌린 행이 앞쪽에 있다. 다음 주기에 처음부터
                else updateState();
                return 0;
            }
            List<Rec> run = new ArrayList<>();
            int runState = -1;
            for (Rec r : recs) {
                int len = r.payload().length;
                if (byBytes ? (tokens < len && tokens < limit) : tokens < 1) break;
                boolean data = r.kind() == Rec.KIND_DATA;
                if (data && !windowAllows(len, true)) {
                    liveBlockedMs = now;
                    break;
                }
                boolean tracked = sendBackfill(r);
                int st = tracked && ackMode ? Journal.SENT : Journal.DONE;
                if (st != runState && !run.isEmpty()) {
                    journal.markSent(run, runState);
                    run.clear();
                }
                runState = st;
                run.add(r);
                if (tracked) sent(r.pos().id(), len, r.tsMs(), st);
                else lastSentTs = Math.max(lastSentTs, r.tsMs());
                tokens -= byBytes ? len : 1;
                scanJid = r.pos().id();
                sent++;
            }
            if (!run.isEmpty()) journal.markSent(run, runState);
            replayed.addAndGet(sent);
            replayOut.add(now, sent);
        } catch (Exception e) {
            log.error("replay failed: {}", e.toString());
        }
        updateState();
        return sent;
    }

    /** 백필 1건. jid를 실어 보냈으면(확인 대상) true. */
    private boolean sendBackfill(Rec r) throws Exception {
        switch (r.kind()) {
            case Rec.KIND_DATA -> {
                Device d = devices.get(r.deviceId());
                if (d == null || d.defs.isEmpty()) {
                    errors.incrementAndGet();
                    return false;
                }
                if (!d.birthed) publishDbirth(d);
                publishDdata(d, Payload.parseFrom(r.payload()), true, props(r.pos().id(), TIER_BACKFILL));
                return true;
            }
            case Rec.KIND_SYS -> publishNdata(Payload.parseFrom(r.payload()), true);
            default -> { } // birth 정의와 conn은 현재 상태를 BIRTH·DEATH로 이미 알렸다
        }
        return false;
    }

    /**
     * 1초마다: 저널 커밋(→ PUBACK) → ack 시간 초과 재전송 → ack 방식 유지 확인 → 혼잡 단계 → 상태 → 지표.
     */
    public void tickSecond() {
        tickSecond(true);
    }

    /** commit=false: 저널 커밋은 따로 도는 {@link #commitTick()}이 맡는다 (실행부가 journal.commitMs 간격으로 부른다). */
    public void tickSecond(boolean commit) {
        long now = clock.getAsLong();
        if (commit) commitJournal();
        resendTimedOut();
        if (ackMode && online() && trackedSinceAck > 0 && now - Math.max(lastAckMs, onlineSinceMs) > flow.ackFallbackMs()) {
            ackMode = false;
            log.warn("no data/ack for {} ms after {} tracked sends → cursor mode (N-1 bridge?)", flow.ackFallbackMs(), trackedSinceAck);
            try {
                journal.putMeta(META_ACK_CAPABLE, "0");
            } catch (Exception e) {
                log.warn("cannot persist ack mode: {}", e.toString());
            }
        }
        if (ackMode) {
            boolean saturated = windowFull() || (liveBlockedMs >= 0 && now - liveBlockedMs < 1000);
            int before = stages.stage();
            int after = stages.update(now, inflight.size(), rtt.p95(clock.getAsLong()), saturated);
            if (before != after) log.warn("uplink mode S{} → S{} (unacked {}, ack p95 {} ms, divisor {})", before, after,
                    inflight.size(), rtt.p95(clock.getAsLong()), stages.divisor());
        } else {
            stages.reset();
        }
        updateState();
        try {
            saveLastSentTs();
        } catch (Exception e) {
            log.error("journal meta write failed: {}", e.toString());
        }
        refreshStats();
    }

    private void saveLastSentTs() throws Exception {
        if (lastSentTs != savedLastSentTs) {
            journal.saveLastSentTs(lastSentTs);
            savedLastSentTs = lastSentTs;
        }
    }

    /** 보존 기간·전 행 확인·용량 정리 (스펙 03 §7.1, B02). */
    public void maintain() {
        try {
            if (journal.maintain(ackMode) > 0) {
                long first = journal.firstJid();
                var gone = inflight.headMap(first, false);
                for (long[] f : gone.values()) inflightBytes -= f[1];
                gone.clear();
                if (inflight.isEmpty()) inflightBytes = 0;
                refreshStats();
            }
        } catch (Exception e) {
            log.error("journal maintenance failed: {}", e.toString());
        }
    }

    private Pos append(long ts, String deviceId, int kind, byte[] payload, int st) {
        long now = clock.getAsLong();
        try {
            Pos pos = journal.append(ts, deviceId, kind, payload, st);
            inflow.add(now, 1);
            writeBytes.add(now, payload.length);
            return pos;
        } catch (Exception e) {
            errors.incrementAndGet();
            localbusDropped.incrementAndGet();
            log.error("journal append failed: {}", e.toString());
            return null;
        }
    }

    // ---------------------------------------------------------------- 지표

    private void refreshStats() {
        long now = clock.getAsLong();
        long oldest = 0;
        try {
            oldest = journal.oldestUnsentTs();
        } catch (Exception ignored) {
            // 다음 주기에 다시
        }
        for (long[] f : inflight.values()) if (oldest == 0 || f[2] < oldest) oldest = f[2];
        long oldestAge = oldest > 0 ? Math.max(0, (now - oldest) / 1000) : 0;
        long completeUntil = oldest > 0 ? oldest - 1 : now;
        double bytesPerSec = writeBytes.perSecond(now) * 1.5; // SQLite 행·페이지 오버헤드 어림
        double remainH = bytesPerSec <= 0 ? 9999 : Math.min(9999, journal.remainingBytes() / bytesPerSec / 3600.0);
        boolean replaying = state == State.REPLAY || state == State.CONGESTED;
        stats = new UplinkStats(EdgeVersion.VERSION, state.name(), journal.unsentBytes() + inflightBytes,
                Math.round(remainH * 10) / 10.0, oldestAge, journal.droppedTotal(),
                replaying ? Math.round(replayOut.perSecond(now) * 10) / 10.0 : 0, errors.get(),
                stages.mode(), stages.divisor(), inflight.size(), journal.unsentCount(), completeUntil, resent.get(),
                rtt.p95(clock.getAsLong()), localbusDropped.get(), journal.fullWarn(), ackMode);
    }

    /** 스펙 03 §7.3 + B02 지표. C05가 가져간다. */
    public UplinkStats stats() {
        return stats;
    }

    public Status status() {
        Map<String, Long> pub = new LinkedHashMap<>();
        published.forEach((k, v) -> pub.put(k, v.get()));
        Map<String, Boolean> dev = new LinkedHashMap<>();
        devices.values().forEach(d -> dev.put(d.id, d.birthed));
        long now = clock.getAsLong();
        DataAck.Backfill g = grant;
        return new Status(state, group, edge, connected, hostOnline, bdSeq, seq, ackMode, stages.mode(), journal.nextJid(), scanJid,
                journal.unsentCount(), inflight.size(), dev, journal.unsentBytes() + inflightBytes, journal.droppedTotal(),
                errors.get(), replayed.get(), resent.get(), rebirths.get(), inflow.perSecond(now), replayOut.perSecond(now),
                g == null ? null : (g.allowed() ? g.maxKBps() : 0), pub);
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

    boolean ackMode() {
        return ackMode;
    }

    int stage() {
        return stages.stage();
    }

    int unacked() {
        return inflight.size();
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
        publish(Topics.Sparkplug.node(group, MsgType.NBIRTH, edge), nb.build().toByteArray(), MsgType.NBIRTH, Map.of());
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
        // DBIRTH는 나누지 않는다 (정의 전체가 한 메시지에 있어야 한다). jid·tier는 붙이지 않는다 (INTERFACES §3)
        publish(Topics.Sparkplug.device(group, MsgType.DBIRTH, edge, d.id), p.build().toByteArray(), MsgType.DBIRTH, Map.of());
        d.birthed = true;
        sampler.birthed(d.id); // DBIRTH 직후 첫 행은 샘플링과 무관하게 즉시
    }

    private void publishDdeath(Device d) {
        long now = clock.getAsLong();
        publish(Topics.Sparkplug.device(group, MsgType.DDEATH, edge, d.id),
                Payload.newBuilder().setTimestamp(now).setSeq(takeSeq()).build().toByteArray(), MsgType.DDEATH, Map.of());
    }

    /**
     * 한 수집 주기가 DDATA 1건. DATA는 alias만 싣는다. 256KB를 넘으면 나눈다 (스펙 03 §6.3).
     * is_historical: 백필이면 늘, 실시간이면 송신 시점에 메트릭 시각이 5초보다 오래됐을 때 (B02).
     * userProperties(jid·tier)는 나눈 조각마다 똑같이 싣는다.
     */
    private void publishDdata(Device d, Payload norm, boolean backfill, Map<String, String> userProps) {
        long now = clock.getAsLong();
        List<Metric> metrics = new ArrayList<>(norm.getMetricsCount());
        for (Metric src : norm.getMetricsList()) {
            TagDef t = d.defs.get(src.getName());
            if (t == null || SparkplugCodec.dataType(t.type()).getNumber() != src.getDatatype()) {
                errors.incrementAndGet(); // 기록된 뒤 태그 구성이 바뀌었다
                continue;
            }
            Metric.Builder m = Metric.newBuilder(src).clearName().setAlias(alias(d.id, t));
            if (backfill || (src.hasTimestamp() && now - src.getTimestamp() > flow.historicalAfterMs())) m.setIsHistorical(true);
            metrics.add(m.build());
        }
        if (metrics.isEmpty()) return;
        String topic = Topics.Sparkplug.device(group, MsgType.DDATA, edge, d.id);
        for (List<Metric> chunk : chunks(metrics)) {
            Payload p = Payload.newBuilder().setTimestamp(norm.getTimestamp()).setSeq(takeDataSeq()).addAllMetrics(chunk).build();
            publish(topic, p.toByteArray(), MsgType.DDATA, userProps);
        }
    }

    /** NDATA _sys/*. NBIRTH에 없는 이름이 나오면 먼저 BIRTH를 다시 낸다 (재전송분에서는 그 메트릭을 뺀다). jid는 싣지 않는다. */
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
        publish(Topics.Sparkplug.node(group, MsgType.NDATA, edge), p.toByteArray(), MsgType.NDATA, Map.of());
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

    private void publish(String topic, byte[] payload, MsgType type, Map<String, String> userProps) {
        count(type.name());
        uplink.publish(topic, payload, 0, false, userProps);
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
