package com.myiot.edge.uplink;

import com.myiot.contracts.IdRules;
import com.myiot.contracts.Json;
import com.myiot.contracts.MsgType;
import com.myiot.contracts.Topics;
import com.myiot.contracts.payload.LocalBirth;
import com.myiot.contracts.payload.LocalConn;
import com.myiot.contracts.payload.LocalTagValue;
import com.myiot.contracts.payload.Quality;
import com.myiot.contracts.payload.StatePayload;
import com.myiot.contracts.payload.TagDef;
import com.myiot.contracts.sparkplug.SparkplugCodec;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import org.eclipse.tahu.protobuf.SparkplugBProto.DataType;
import org.eclipse.tahu.protobuf.SparkplugBProto.Payload;
import org.eclipse.tahu.protobuf.SparkplugBProto.Payload.Metric;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * C03 업링크 핵심 로직 (03-edge §3). MQTT 연결과 분리되어 있어 브로커 없이 시험할 수 있다.
 * 모든 메서드는 한 스레드(엔진 실행기)에서만 호출해야 한다. 카운터는 다른 스레드에서 읽어도 된다.
 *
 * <pre>
 * DISCONNECTED → (CONNECT) → WAIT_STATE → (STATE online) → BIRTHING → ONLINE | REPLAYING
 * ONLINE/REPLAYING → (STATE offline) → BUFFERING → (STATE online) → BIRTHING → …
 * 연결이 끊기면 어디서든 DISCONNECTED. ONLINE이 아닐 때 생긴 DDATA는 모두 디스크 버퍼로 간다.
 * </pre>
 */
public final class UplinkEngine {
    private static final Logger log = LoggerFactory.getLogger(UplinkEngine.class);
    public static final int MAX_PAYLOAD = 256 * 1024;
    private static final String BIRTH_META = "birth:";

    public enum State { DISCONNECTED, WAIT_STATE, BIRTHING, ONLINE, BUFFERING, REPLAYING }

    static final class Device {
        final String id;
        String protocol;
        final LinkedHashMap<String, TagDef> defs = new LinkedHashMap<>();
        final Map<String, LocalTagValue> last = new HashMap<>();
        boolean online = true;  // local/v1/conn 기준
        boolean birthed;        // 현재 세션에서 DBIRTH를 보냈는지

        Device(String id) {
            this.id = id;
        }
    }

    public record Status(State state, String group, String edgeNodeId, boolean connected, long bdSeq, int nextSeq,
                         Boolean hostOnline, long lastStateTs, int devices, int metrics, Map<String, Boolean> deviceOnline,
                         long bufferRows, long bufferBytes, long bufferDropped, long collectErrors, long replayed,
                         long rebirths, Map<String, Long> published) {}

    private final String group;
    private final String edge;
    private final Publisher uplink;
    private final Publisher local;
    private final BufferStore buffer;
    private final LongSupplier clock;
    private final int seqSkipEvery;
    private final long certNotAfterMs;
    private final long startMs;

    private volatile State state = State.DISCONNECTED;
    private volatile boolean connected;
    private volatile long bdSeq = -1;
    private volatile Boolean hostOnline;
    private volatile long lastStateTs = -1;
    private int seq;
    private long dataMsgCount;

    private final Map<String, Device> devices = new LinkedHashMap<>();
    private final Map<String, Long> aliases = new HashMap<>();
    private long nextAlias = 1;
    private final Map<String, Object> sysExtra = new LinkedHashMap<>();

    // 지표
    final AtomicLong collectErrors = new AtomicLong();
    final AtomicLong replayed = new AtomicLong();
    final AtomicLong rebirths = new AtomicLong();
    final AtomicLong localIn = new AtomicLong();
    final Map<String, AtomicLong> published = new ConcurrentHashMap<>();
    // 최근 10분 생산량(바이트), 1분 버킷 — buffer_remain_h 계산용
    private final long[] producedBuckets = new long[10];
    private long producedBucketMinute = -1;

    public UplinkEngine(String group, String edge, Publisher uplink, Publisher local, BufferStore buffer,
                        LongSupplier clock, int seqSkipEvery, long certNotAfterMs) {
        this.group = IdRules.requireNodeId(group, "group");
        this.edge = IdRules.requireNodeId(edge, "edgeNodeId");
        this.uplink = uplink;
        this.local = local;
        this.buffer = buffer;
        this.clock = clock;
        this.seqSkipEvery = seqSkipEvery;
        this.certNotAfterMs = certNotAfterMs;
        this.startMs = clock.getAsLong();
        restoreDefinitions();
    }

    /**
     * 재기동 직후 로컬 버스가 쌓아 둔 raw가 retained birth보다 먼저 도착한다(영속 세션 큐 → 구독 순).
     * 장치 정의를 디스크에 두었다가 되살려, 그 raw를 버리지 않게 한다.
     */
    private void restoreDefinitions() {
        try {
            buffer.metaWithPrefix(BIRTH_META).forEach((k, v) -> {
                try {
                    applyBirth(Json.read(v.getBytes(java.nio.charset.StandardCharsets.UTF_8), LocalBirth.class));
                } catch (RuntimeException e) {
                    log.warn("ignoring stored definition {}: {}", k, e.getMessage());
                }
            });
            if (!devices.isEmpty()) log.info("restored {} device definitions from disk", devices.size());
        } catch (Exception e) {
            log.warn("cannot restore device definitions: {}", e.toString());
        }
    }

    // ---------------------------------------------------------------- 연결

    /** 접속 시도마다 1 증가(0~255 순환), 디스크에 저장해 재기동 후에도 이어 간다. */
    public long nextBdSeq() {
        try {
            String v = buffer.getMeta("bdSeq");
            long next = v == null ? 0 : (Long.parseLong(v) + 1) % 256;
            buffer.putMeta("bdSeq", String.valueOf(next));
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

    /** 접속 직후 구독할 토픽. */
    public List<String> uplinkSubscriptions() {
        return List.of(stateTopic(), Topics.Sparkplug.node(group, MsgType.NCMD, edge),
                Topics.Iiot.cmdReq(group, edge), Topics.Iiot.shadowDesired(group, edge));
    }

    public void onConnected(long bdSeq) {
        this.connected = true;
        this.bdSeq = bdSeq;
        this.hostOnline = null;
        devices.values().forEach(d -> d.birthed = false);
        state = State.WAIT_STATE;
        log.info("connected (bdSeq={}), waiting for STATE online", bdSeq);
    }

    public void onDisconnected() {
        if (!connected && state == State.DISCONNECTED) return;
        connected = false;
        hostOnline = null;
        devices.values().forEach(d -> d.birthed = false);
        state = State.DISCONNECTED;
        log.warn("disconnected from site broker, buffering");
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
        if (s.online()) {
            if (state == State.WAIT_STATE || state == State.BUFFERING || (newer && (state == State.ONLINE || state == State.REPLAYING))) {
                birthAll();
                log.info("primary host online → {}", state);
            }
        } else if (state == State.ONLINE || state == State.REPLAYING || state == State.BIRTHING) {
            state = State.BUFFERING;
            log.warn("primary host offline → BUFFERING");
        }
    }

    public void onNcmd(byte[] payload) {
        try {
            Payload p = SparkplugCodec.decode(payload);
            if (!SparkplugCodec.isRebirth(p)) {
                log.warn("ignoring NCMD without Node Control/Rebirth=true");
                return;
            }
        } catch (Exception e) {
            log.warn("invalid NCMD: {}", e.getMessage());
            return;
        }
        if (!connected || state == State.WAIT_STATE || state == State.DISCONNECTED) return;
        rebirths.incrementAndGet();
        log.info("Rebirth requested");
        birthAll();
    }

    /** 명령 원문을 검증 없이 그대로 로컬 버스로 넘긴다(검증은 C04 책임). */
    public void onCmdReq(byte[] payload) {
        local.publish(Topics.Local.CMD_REQ, payload, 1, false);
        count("CMD_REQ");
    }

    // ---------------------------------------------------------------- 로컬 버스 → 엣지

    public void onLocalBirth(String deviceId, byte[] payload) {
        localIn.incrementAndGet();
        LocalBirth b;
        try {
            b = Json.read(payload, LocalBirth.class);
        } catch (Exception e) {
            collectErrors.incrementAndGet();
            return;
        }
        if (!deviceId.equals(b.deviceId()) || b.tags() == null) {
            collectErrors.incrementAndGet();
            return;
        }
        Device d = applyBirth(b);
        if (d == null) return; // 변화 없음
        try {
            buffer.putMeta(BIRTH_META + deviceId, new String(payload, java.nio.charset.StandardCharsets.UTF_8));
        } catch (Exception e) {
            log.warn("cannot persist definition of {}: {}", deviceId, e.toString());
        }
        log.info("device {} defined: {} metrics", deviceId, d.defs.size());
        if (isLive() && d.online) publishDbirth(d);
    }

    /** 정의를 적용한다. 바뀌었으면 장치를, 같으면 null을 돌려준다. */
    private Device applyBirth(LocalBirth b) {
        LinkedHashMap<String, TagDef> defs = new LinkedHashMap<>();
        for (TagDef t : b.tags()) {
            if (t.type() == null || !IdRules.isMetricName(t.name())) {
                collectErrors.incrementAndGet();
                continue;
            }
            defs.put(t.name(), t);
        }
        Device d = devices.computeIfAbsent(b.deviceId(), Device::new);
        d.protocol = b.protocol();
        if (defs.equals(d.defs)) return null;
        d.defs.clear();
        d.defs.putAll(defs);
        d.last.keySet().retainAll(defs.keySet());
        return d;
    }

    public void onLocalConn(String deviceId, byte[] payload) {
        localIn.incrementAndGet();
        LocalConn c;
        try {
            c = Json.read(payload, LocalConn.class);
        } catch (Exception e) {
            collectErrors.incrementAndGet();
            return;
        }
        Device d = devices.computeIfAbsent(deviceId, Device::new);
        if (!c.online() && d.online) {
            d.online = false;
            if (isLive() && d.birthed) publishSimple(Topics.Sparkplug.device(group, MsgType.DDEATH, edge, deviceId), MsgType.DDEATH);
            d.birthed = false;
        } else if (c.online() && !d.online) {
            d.online = true;
            if (isLive() && !d.defs.isEmpty()) publishDbirth(d);
        }
    }

    public void onLocalRaw(String deviceId, byte[] payload) {
        localIn.incrementAndGet();
        Device d = devices.get(deviceId);
        if (d == null || d.defs.isEmpty()) {
            collectErrors.incrementAndGet(); // birth 없는 장치
            return;
        }
        List<LocalTagValue> values;
        try {
            values = Json.readList(payload, LocalTagValue.class);
        } catch (Exception e) {
            collectErrors.incrementAndGet();
            return;
        }
        List<LocalTagValue> changed = new ArrayList<>();
        for (LocalTagValue v : values) {
            if (v.tag() == null || !d.defs.containsKey(v.tag())) {
                collectErrors.incrementAndGet();
                continue;
            }
            LocalTagValue prev = d.last.get(v.tag());
            if (prev != null && Objects.equals(prev.value(), v.value()) && prev.quality() == v.quality()) continue; // RBE
            d.last.put(v.tag(), v);
            changed.add(v);
        }
        if (changed.isEmpty()) return;
        byte[] json = Json.write(changed);
        recordProduced(json.length);
        if (state == State.ONLINE && d.birthed) {
            publishDdata(d, changed, false);
        } else {
            try {
                buffer.append(deviceId, clock.getAsLong(), json);
            } catch (Exception e) {
                log.error("buffer append failed: {}", e.toString());
            }
            if (state == State.ONLINE) state = State.REPLAYING; // 버퍼에 남은 행이 갇히지 않게
        }
    }

    public void onLocalCmdAck(byte[] payload) {
        localIn.incrementAndGet();
        if (!connected) {
            log.warn("dropping cmd/ack while disconnected");
            return;
        }
        uplink.publish(Topics.Iiot.cmdAck(group, edge), payload, 1, false);
        count("CMD_ACK");
    }

    /** C05(2차)의 local/v1/sys 값. NDATA _sys/* 에 합친다. */
    @SuppressWarnings("unchecked")
    public void onLocalSys(byte[] payload) {
        localIn.incrementAndGet();
        try {
            Map<String, Object> m = Json.read(payload, Map.class);
            m.forEach((k, v) -> {
                if (v instanceof Number || v instanceof Boolean || v instanceof String) sysExtra.put(k, v);
            });
        } catch (Exception e) {
            collectErrors.incrementAndGet();
        }
    }

    // ---------------------------------------------------------------- 재전송 · 헬스

    /** REPLAYING일 때 버퍼에서 최대 max건을 오래된 순서로 is_historical=true로 보낸다. 보낸 건수를 돌려준다. */
    public int replayStep(int max) {
        if (state != State.REPLAYING) return 0;
        List<BufferStore.Row> rows;
        try {
            rows = buffer.peek(max);
        } catch (Exception e) {
            log.error("buffer read failed: {}", e.toString());
            return 0;
        }
        if (rows.isEmpty()) {
            state = State.ONLINE;
            log.info("replay complete → ONLINE");
            return 0;
        }
        List<CompletableFuture<?>> futures = new ArrayList<>();
        for (BufferStore.Row r : rows) {
            Device d = devices.get(r.deviceId());
            List<LocalTagValue> values;
            try {
                values = Json.readList(r.payload(), LocalTagValue.class);
            } catch (Exception e) {
                collectErrors.incrementAndGet();
                continue;
            }
            if (d == null || !d.birthed) {
                collectErrors.incrementAndGet(); // 장치가 사라졌거나 오프라인이라 alias 기준이 없다
                continue;
            }
            List<LocalTagValue> known = values.stream().filter(v -> d.defs.containsKey(v.tag())).toList();
            if (!known.isEmpty()) futures.addAll(publishDdata(d, known, true));
        }
        try {
            CompletableFuture.allOf(futures.toArray(new CompletableFuture[0])).get(10, TimeUnit.SECONDS);
            buffer.deleteUpTo(rows.get(rows.size() - 1).id());
            replayed.addAndGet(rows.size());
        } catch (Exception e) {
            log.warn("replay publish failed, keeping rows: {}", e.toString());
            return 0;
        }
        if (buffer.isEmpty()) {
            state = State.ONLINE;
            log.info("replay complete → ONLINE");
        }
        return rows.size();
    }

    /** 60초 주기 NDATA _sys/* (MVP는 C05 대신 C03가 직접 만든다). 이름으로 보낸다(노드 메트릭은 alias 없음). */
    public void publishHealth() {
        if (state != State.ONLINE && state != State.REPLAYING) return;
        long now = clock.getAsLong();
        Payload.Builder p = Payload.newBuilder().setTimestamp(now);
        sysMetrics().forEach((k, v) -> p.addMetrics(metric("_sys/" + k, v, now)));
        p.setSeq(takeDataSeq());
        publish(Topics.Sparkplug.node(group, MsgType.NDATA, edge), p.build().toByteArray(), MsgType.NDATA);
    }

    Map<String, Object> sysMetrics() {
        long now = clock.getAsLong();
        long online = devices.values().stream().filter(d -> d.online && !d.defs.isEmpty()).count();
        long total = devices.values().stream().filter(d -> !d.defs.isEmpty()).count();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("uptime_s", (now - startMs) / 1000);
        m.put("buffer_bytes", buffer.bytes());
        m.put("buffer_rows", buffer.rows());
        m.put("buffer_remain_h", bufferRemainHours());
        m.put("buffer_dropped_cnt", buffer.dropped());
        m.put("buffer_alarm", buffer.bytes() >= buffer.maxBytes() * 0.9);
        m.put("collect_err_cnt", collectErrors.get());
        m.put("plc_conn", online + "/" + total);
        m.put("cert_days_left", certNotAfterMs <= 0 ? -1L : (certNotAfterMs - now) / 86_400_000L);
        m.put("uplink_state", state.name());
        m.putAll(sysExtra);
        return m;
    }

    /** (최대 - 현재) / 최근 10분 평균 생산 속도. 생산이 없으면 9999. */
    double bufferRemainHours() {
        rollBuckets();
        long sum = 0;
        for (long b : producedBuckets) sum += b;
        double perSec = sum / 600.0;
        if (perSec <= 0) return 9999;
        double h = (buffer.maxBytes() - buffer.bytes()) / perSec / 3600.0;
        return Math.max(0, Math.min(9999, Math.round(h * 10) / 10.0));
    }

    public Status status() {
        Map<String, Long> pub = new LinkedHashMap<>();
        published.forEach((k, v) -> pub.put(k, v.get()));
        Map<String, Boolean> devOnline = new LinkedHashMap<>();
        devices.values().forEach(d -> devOnline.put(d.id, d.online));
        return new Status(state, group, edge, connected, bdSeq, seq, hostOnline, lastStateTs, devices.size(),
                devices.values().stream().mapToInt(d -> d.defs.size()).sum(), devOnline,
                buffer.rows(), buffer.bytes(), buffer.dropped(), collectErrors.get(), replayed.get(), rebirths.get(), pub);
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

    // ---------------------------------------------------------------- 발행

    private boolean isLive() {
        return connected && (state == State.ONLINE || state == State.REPLAYING || state == State.BIRTHING);
    }

    /** NBIRTH(seq=0) + 온라인 장치 DBIRTH 전부. 끝나면 버퍼 유무에 따라 ONLINE 또는 REPLAYING. */
    private void birthAll() {
        state = State.BIRTHING;
        long now = clock.getAsLong();
        seq = 0;
        Payload.Builder nb = Payload.newBuilder().setTimestamp(now).setSeq(takeSeq());
        nb.addMetrics(SparkplugCodec.bdSeqMetric(bdSeq, now));
        nb.addMetrics(metric(SparkplugCodec.REBIRTH, false, now));
        sysMetrics().forEach((k, v) -> nb.addMetrics(metric("_sys/" + k, v, now)));
        publish(Topics.Sparkplug.node(group, MsgType.NBIRTH, edge), nb.build().toByteArray(), MsgType.NBIRTH);
        for (Device d : devices.values()) {
            d.birthed = false;
            if (d.online && !d.defs.isEmpty()) publishDbirth(d);
        }
        state = buffer.isEmpty() ? State.ONLINE : State.REPLAYING;
    }

    private void publishDbirth(Device d) {
        long now = clock.getAsLong();
        List<Metric> metrics = new ArrayList<>();
        for (TagDef t : d.defs.values()) {
            LocalTagValue last = d.last.get(t.name());
            DataType dt = SparkplugCodec.dataType(t.type());
            Metric.Builder m = Metric.newBuilder().setName(t.name()).setAlias(alias(d.id, t))
                    .setTimestamp(last != null ? last.ts() : now);
            setValueSafe(m, dt, last == null ? null : last.value());
            Quality q = last == null || last.quality() == Quality.GOOD ? null : last.quality();
            if (t.unit() != null || q != null) m.setProperties(SparkplugCodec.properties(q, t.unit()));
            metrics.add(m.build());
        }
        // DBIRTH는 나누지 않는다(정의 전체가 한 메시지에 있어야 한다). 장치당 태그 수 한도로 256KB 안에 든다.
        Payload p = Payload.newBuilder().setTimestamp(now).setSeq(takeSeq()).addAllMetrics(metrics).build();
        publish(Topics.Sparkplug.device(group, MsgType.DBIRTH, edge, d.id), p.toByteArray(), MsgType.DBIRTH);
        d.birthed = true;
    }

    /** DATA는 alias만 싣는다. 256KB를 넘으면 여러 DDATA로 나눈다. */
    private List<CompletableFuture<?>> publishDdata(Device d, List<LocalTagValue> values, boolean historical) {
        List<Metric> metrics = new ArrayList<>(values.size());
        for (LocalTagValue v : values) {
            TagDef t = d.defs.get(v.tag());
            Metric.Builder m = Metric.newBuilder().setAlias(alias(d.id, t)).setTimestamp(v.ts());
            setValueSafe(m, SparkplugCodec.dataType(t.type()), v.value());
            if (historical) m.setIsHistorical(true);
            if (v.quality() != null && v.quality() != Quality.GOOD) m.setProperties(SparkplugCodec.properties(v.quality(), null));
            metrics.add(m.build());
        }
        String topic = Topics.Sparkplug.device(group, MsgType.DDATA, edge, d.id);
        List<CompletableFuture<?>> futures = new ArrayList<>();
        for (List<Metric> chunk : chunks(metrics)) {
            Payload p = Payload.newBuilder().setTimestamp(clock.getAsLong()).setSeq(takeDataSeq()).addAllMetrics(chunk).build();
            futures.add(publish(topic, p.toByteArray(), MsgType.DDATA));
        }
        return futures;
    }

    static List<List<Metric>> chunks(List<Metric> metrics) {
        List<List<Metric>> out = new ArrayList<>();
        List<Metric> cur = new ArrayList<>();
        int size = 64; // 페이로드 헤더 여유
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

    private void publishSimple(String topic, MsgType type) {
        long now = clock.getAsLong();
        publish(topic, Payload.newBuilder().setTimestamp(now).setSeq(takeSeq()).build().toByteArray(), type);
    }

    private CompletableFuture<?> publish(String topic, byte[] payload, MsgType type) {
        count(type.name());
        return uplink.publish(topic, payload, 0, false);
    }

    private void count(String type) {
        published.computeIfAbsent(type, k -> new AtomicLong()).incrementAndGet();
    }

    private int takeSeq() {
        int s = seq;
        seq = (seq + 1) % 256;
        return s;
    }

    /** DDATA·NDATA용 seq. 테스트 모드에서는 N번째마다 한 값을 건너뛴다(Rebirth 시험, 05 §4 C1). */
    private int takeDataSeq() {
        dataMsgCount++;
        if (seqSkipEvery > 0 && dataMsgCount % seqSkipEvery == 0) {
            seq = (seq + 1) % 256;
            log.info("test mode: skipping one seq value");
        }
        return takeSeq();
    }

    /** alias는 엣지 노드 전체에서 유일하게 매긴다(장치·이름·타입 기준, 타입이 바뀌면 새 alias). */
    private long alias(String deviceId, TagDef t) {
        return aliases.computeIfAbsent(deviceId + '\u0000' + t.name() + '\u0000' + t.type(), k -> nextAlias++);
    }

    private static Metric metric(String name, Object v, long ts) {
        Metric.Builder m = Metric.newBuilder().setName(name).setTimestamp(ts);
        DataType dt = v instanceof Boolean ? DataType.Boolean
                : v instanceof Double || v instanceof Float ? DataType.Double
                : v instanceof Number ? DataType.Int64 : DataType.String;
        return SparkplugCodec.setValue(m, dt, v).build();
    }

    private void setValueSafe(Metric.Builder m, DataType dt, Object v) {
        try {
            SparkplugCodec.setValue(m, dt, v);
        } catch (RuntimeException e) {
            collectErrors.incrementAndGet();
            SparkplugCodec.setValue(m, dt, null);
        }
    }

    private void recordProduced(long bytes) {
        rollBuckets();
        producedBuckets[(int) (producedBucketMinute % producedBuckets.length)] += bytes;
    }

    private void rollBuckets() {
        long minute = clock.getAsLong() / 60_000;
        if (producedBucketMinute < 0) producedBucketMinute = minute;
        while (producedBucketMinute < minute) {
            producedBucketMinute++;
            producedBuckets[(int) (producedBucketMinute % producedBuckets.length)] = 0;
        }
    }
}
