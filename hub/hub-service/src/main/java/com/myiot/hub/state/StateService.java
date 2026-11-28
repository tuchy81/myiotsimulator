package com.myiot.hub.state;

import com.myiot.contracts.Json;
import com.myiot.contracts.KafkaHeaderNames;
import com.myiot.contracts.KafkaTopics;
import com.myiot.contracts.MsgType;
import com.myiot.contracts.payload.DeviceState;
import com.myiot.contracts.payload.DeviceState.Kind;
import com.myiot.contracts.payload.DeviceState.State;
import com.myiot.contracts.sparkplug.SparkplugCodec;
import com.myiot.hub.common.Alerts;
import com.myiot.hub.common.KafkaHeaders2;
import jakarta.annotation.PostConstruct;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.eclipse.tahu.protobuf.SparkplugBProto.Payload;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.kafka.KafkaProperties;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * C12 상태: lifecycle + health → iiot.device.state (compacted) + 메모리 캐시 (01 §2.4).
 * 기동 시 compacted 토픽을 처음부터 읽어 캐시를 복원한 뒤 소비를 시작한다.
 */
@Service
public class StateService {
    private static final Logger log = LoggerFactory.getLogger(StateService.class);
    static final long HEALTH_TIMEOUT_MS = 180_000;

    private final KafkaTemplate<String, byte[]> kafka;
    private final KafkaProperties kafkaProps;
    private final Alerts alerts;
    private final Map<String, DeviceState> states = new ConcurrentHashMap<>();

    public StateService(KafkaTemplate<String, byte[]> kafka, KafkaProperties kafkaProps, Alerts alerts,
                        com.myiot.hub.common.KafkaBootstrap topicsReady) {
        this.kafka = kafka;
        this.kafkaProps = kafkaProps;
        this.alerts = alerts;
    }

    @PostConstruct
    void restore() {
        Map<String, Object> cfg = new HashMap<>(kafkaProps.buildConsumerProperties(null));
        cfg.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        cfg.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, ByteArrayDeserializer.class);
        cfg.remove(ConsumerConfig.GROUP_ID_CONFIG);
        try (KafkaConsumer<String, byte[]> c = new KafkaConsumer<>(cfg)) {
            var parts = c.partitionsFor(KafkaTopics.DEVICE_STATE, Duration.ofSeconds(10));
            if (parts == null || parts.isEmpty()) return;
            List<TopicPartition> tps = parts.stream().map(p -> new TopicPartition(p.topic(), p.partition())).toList();
            c.assign(tps);
            c.seekToBeginning(tps);
            Map<TopicPartition, Long> end = c.endOffsets(tps);
            long deadline = System.currentTimeMillis() + 30_000;
            while (tps.stream().anyMatch(tp -> c.position(tp) < end.get(tp)) && System.currentTimeMillis() < deadline) {
                for (ConsumerRecord<String, byte[]> r : c.poll(Duration.ofMillis(500))) {
                    if (r.value() == null) states.remove(r.key());
                    else states.put(r.key(), Json.read(r.value(), DeviceState.class));
                }
            }
            // 복원된 lastSeen은 마지막 '상태 변경' 시각이라 오래됐을 수 있다. 타임아웃 판정이 바로 일어나지 않도록 유예를 준다.
            long now = System.currentTimeMillis();
            states.replaceAll((k, d) -> d.state() == State.ONLINE
                    ? new DeviceState(d.kind(), d.site(), d.edgeNodeId(), d.deviceId(), d.state(), d.reason(), d.bdSeq(), d.buffering(), d.since(), now, d.health())
                    : d);
            log.info("restored {} device states", states.size());
        } catch (Exception e) {
            log.warn("device state restore failed: {}", e.toString());
        }
    }

    @KafkaListener(id = "hub-c12-state", groupId = "hub-c12-state", topics = {KafkaTopics.LIFECYCLE, KafkaTopics.HEALTH})
    public void onEvent(ConsumerRecord<String, byte[]> rec) {
        try {
            handle(rec);
        } catch (Exception e) {
            log.warn("state event {}-{}@{} ignored: {}", rec.topic(), rec.partition(), rec.offset(), e.toString());
        }
    }

    synchronized void handle(ConsumerRecord<String, byte[]> rec) throws Exception {
        var h = rec.headers();
        String site = KafkaHeaders2.get(h, KafkaHeaderNames.SITE);
        String edge = KafkaHeaders2.get(h, KafkaHeaderNames.EDGE_NODE_ID);
        String device = KafkaHeaders2.get(h, KafkaHeaderNames.DEVICE_ID);
        String type = KafkaHeaders2.get(h, KafkaHeaderNames.MSG_TYPE);
        if (site == null || edge == null || type == null) return;
        String ts = KafkaHeaders2.get(h, KafkaHeaderNames.BROKER_RECV_TS);
        long now = ts == null ? rec.timestamp() : Long.parseLong(ts);
        Payload p = SparkplugCodec.decode(rec.value());
        String ek = DeviceState.key(site, edge, null);
        DeviceState e = states.get(ek);

        switch (MsgType.valueOf(type)) {
            case NBIRTH -> {
                Long bd = SparkplugCodec.bdSeq(p);
                put(ek, new DeviceState(Kind.EDGE, site, edge, null, State.ONLINE, "NBIRTH", bd, false,
                        now, now, e == null ? Map.of() : e.health()));
            }
            case NDEATH -> {
                Long bd = SparkplugCodec.bdSeq(p);
                if (e != null && e.bdSeq() != null && bd != null && !e.bdSeq().equals(bd)) {
                    log.info("ignore stale NDEATH {} bdSeq {} (current {})", edge, bd, e.bdSeq());
                    return;
                }
                put(ek, new DeviceState(Kind.EDGE, site, edge, null, State.OFFLINE, "NDEATH", bd, false,
                        now, now, e == null ? Map.of() : e.health()));
                devicesOf(site, edge).forEach(d -> put(DeviceState.key(site, edge, d.deviceId()), with(d, State.OFFLINE, "NDEATH", now)));
            }
            case DBIRTH -> {
                if (device == null) return;
                DeviceState d = states.get(DeviceState.key(site, edge, device));
                put(DeviceState.key(site, edge, device), new DeviceState(Kind.DEVICE, site, edge, device, State.ONLINE, "DBIRTH", null, false,
                        d != null && d.state() == State.ONLINE ? d.since() : now, now, Map.of()));
                if (e != null) touch(ek, e, now);
            }
            case DDEATH -> {
                if (device == null) return;
                DeviceState d = states.get(DeviceState.key(site, edge, device));
                put(DeviceState.key(site, edge, device), new DeviceState(Kind.DEVICE, site, edge, device, State.OFFLINE, "DDEATH", null, false,
                        now, now, d == null ? Map.of() : d.health()));
            }
            case NDATA -> health(site, edge, ek, e, p, now);
            default -> { }
        }
    }

    private void health(String site, String edge, String ek, DeviceState e, Payload p, long now) {
        Map<String, Object> hm = new LinkedHashMap<>(e == null || e.health() == null ? Map.of() : e.health());
        for (Payload.Metric m : p.getMetricsList()) {
            if (m.hasName() && m.getName().startsWith("_sys/")) hm.put(m.getName().substring(5), SparkplugCodec.getValue(m));
        }
        Object bb = hm.get("buffer_bytes");
        boolean buffering = bb instanceof Number n && n.longValue() > 0;
        State st = State.ONLINE;
        String reason = e == null || e.state() != State.ONLINE ? "HEALTH" : e.reason();
        long since = e != null && e.state() == State.ONLINE ? e.since() : now;
        DeviceState next = new DeviceState(Kind.EDGE, site, edge, null, st, reason, e == null ? null : e.bdSeq(), buffering, since, now, hm);
        boolean changed = e == null || e.state() != st || e.buffering() != buffering;
        if (changed) put(ek, next);
        else states.put(ek, next); // health만 바뀌면 캐시만 갱신
        if (e != null && e.state() != State.ONLINE) {
            devicesOf(site, edge).filter(d -> d.state() == State.STALE)
                    .forEach(d -> put(DeviceState.key(site, edge, d.deviceId()), with(d, State.ONLINE, "HEALTH", now)));
        }
    }

    private void touch(String ek, DeviceState e, long now) {
        states.put(ek, new DeviceState(e.kind(), e.site(), e.edgeNodeId(), null, e.state(), e.reason(), e.bdSeq(), e.buffering(), e.since(), now, e.health()));
    }

    /** 10초 주기: health 180초 무수신이면 OFFLINE, 소속 장치는 STALE. */
    @Scheduled(fixedDelay = 10_000)
    public synchronized void checkTimeouts() {
        long now = System.currentTimeMillis();
        for (DeviceState e : List.copyOf(states.values())) {
            if (e.kind() == Kind.EDGE && e.state() == State.ONLINE && now - e.lastSeen() > HEALTH_TIMEOUT_MS) {
                put(DeviceState.key(e.site(), e.edgeNodeId(), null), with(e, State.OFFLINE, "HEALTH_TIMEOUT", now));
                devicesOf(e.site(), e.edgeNodeId()).filter(d -> d.state() == State.ONLINE)
                        .forEach(d -> put(DeviceState.key(d.site(), d.edgeNodeId(), d.deviceId()), with(d, State.STALE, "HEALTH_TIMEOUT", now)));
            }
        }
    }

    private static DeviceState with(DeviceState d, State st, String reason, long now) {
        return new DeviceState(d.kind(), d.site(), d.edgeNodeId(), d.deviceId(), st, reason, d.bdSeq(),
                st == State.ONLINE && d.buffering(), now, d.lastSeen(), d.health());
    }

    private java.util.stream.Stream<DeviceState> devicesOf(String site, String edge) {
        return states.values().stream().filter(d -> d.kind() == Kind.DEVICE && site.equals(d.site()) && edge.equals(d.edgeNodeId()));
    }

    /** 상태가 바뀔 때 발행. */
    private void put(String key, DeviceState s) {
        DeviceState old = states.put(key, s);
        if (old == null || old.state() != s.state() || old.buffering() != s.buffering()) {
            kafka.send(KafkaTopics.DEVICE_STATE, key, Json.write(s));
            if (s.state() != State.ONLINE) {
                alerts.add(s.state() == State.OFFLINE ? "error" : "warning", "C12", key + " → " + s.state() + " (" + s.reason() + ")");
            } else if (old != null && old.state() != State.ONLINE) {
                alerts.add("info", "C12", key + " → ONLINE (" + s.reason() + ")");
            }
        }
    }

    // ---------- 조회 ----------

    public List<DeviceState> all(String site) {
        return states.values().stream().filter(s -> site == null || site.equals(s.site()))
                .sorted(Comparator.comparing(DeviceState::edgeNodeId).thenComparing(s -> s.deviceId() == null ? "" : s.deviceId()))
                .toList();
    }

    public Optional<DeviceState> edge(String site, String edge) {
        return Optional.ofNullable(states.get(DeviceState.key(site, edge, null)));
    }
}
