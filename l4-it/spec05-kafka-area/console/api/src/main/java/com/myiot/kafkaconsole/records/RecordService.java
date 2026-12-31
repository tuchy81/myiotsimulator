package com.myiot.kafkaconsole.records;

import com.myiot.contracts.KafkaHeaderNames;
import com.myiot.contracts.KafkaTopics;
import com.myiot.kafkaconsole.common.ApiException;
import com.myiot.kafkaconsole.config.ConsoleProperties;
import com.myiot.kafkaconsole.config.KafkaClients;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.consumer.OffsetAndTimestamp;
import org.apache.kafka.common.PartitionInfo;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.header.Header;
import org.springframework.stereotype.Service;

/** 레코드 뷰어 (K7). 커밋하지 않는 임시 컨슈머(assign + seek)로 읽는다. */
@Service
public class RecordService {
    /** 한 번의 조회에서 훑어보는 레코드 수 상한 (key 필터가 있을 때의 보호 장치). */
    static final int MAX_SCAN = 50_000;
    static final long DEADLINE_MS = 8_000;

    public record Result(List<Map<String, Object>> records, int scanned, boolean truncated, Map<String, Object> query) {}

    private final KafkaClients clients;
    private final ConsoleProperties props;
    private final BirthCache births;

    public RecordService(KafkaClients clients, ConsoleProperties props, BirthCache births) {
        this.clients = clients;
        this.props = props;
        this.births = births;
    }

    public RecordQuery query(String topic, Integer partition, Long offset, Long from, Long to, String key, Integer limit) {
        return RecordQuery.of(topic, partition, offset, from, to, key, limit, props.recordMax(),
                props.recordWindowMinutes() * 60_000L, System.currentTimeMillis());
    }

    public Result search(RecordQuery q) {
        List<ConsumerRecord<String, byte[]>> raw = new ArrayList<>();
        int scanned = 0;
        boolean truncated = false;
        try (KafkaConsumer<String, byte[]> c = clients.viewerConsumer("kafka-console-viewer", 500)) {
            List<PartitionInfo> infos = c.partitionsFor(q.topic(), Duration.ofSeconds(10));
            if (infos == null || infos.isEmpty()) throw ApiException.notFound("토픽 " + q.topic());
            List<TopicPartition> tps = infos.stream().filter(p -> q.partition() == null || p.partition() == q.partition())
                    .map(p -> new TopicPartition(q.topic(), p.partition())).toList();
            if (tps.isEmpty()) throw ApiException.badRequest("PARTITION_INVALID", "파티션 " + q.partition() + " 이 없습니다");
            c.assign(tps);
            Map<TopicPartition, Long> begin = c.beginningOffsets(tps), end = c.endOffsets(tps);
            Map<TopicPartition, OffsetAndTimestamp> byTime = null;
            if (q.mode() == RecordQuery.Mode.TIME) {
                Map<TopicPartition, Long> ts = new HashMap<>();
                tps.forEach(tp -> ts.put(tp, q.from()));
                byTime = c.offsetsForTimes(ts);
            }
            Set<TopicPartition> open = new HashSet<>();
            for (TopicPartition tp : tps) {
                long b = begin.get(tp), e = end.get(tp);
                long start = switch (q.mode()) {
                    case OFFSET -> Math.max(b, Math.min(q.offset(), e));
                    case TIME -> byTime.get(tp) == null ? e : byTime.get(tp).offset();
                    case TAIL -> Math.max(b, e - (q.key() == null ? q.limit() : MAX_SCAN / tps.size()));
                };
                c.seek(tp, start);
                if (start < e) open.add(tp);
            }
            c.pause(tps.stream().filter(tp -> !open.contains(tp)).toList());
            long deadline = System.currentTimeMillis() + DEADLINE_MS;
            boolean capped = q.mode() != RecordQuery.Mode.TAIL;   // OFFSET·TIME 은 앞에서부터 limit 건에서 멈춘다
            outer:
            while (!open.isEmpty()) {
                if (System.currentTimeMillis() > deadline || scanned >= MAX_SCAN) {
                    truncated = true;
                    break;
                }
                for (ConsumerRecord<String, byte[]> r : c.poll(Duration.ofMillis(300))) {
                    TopicPartition tp = new TopicPartition(r.topic(), r.partition());
                    if (!open.contains(tp)) continue;
                    if (r.offset() >= end.get(tp) || (q.mode() == RecordQuery.Mode.TIME && r.timestamp() > q.to())) {
                        open.remove(tp);
                        c.pause(List.of(tp));
                        continue;
                    }
                    scanned++;
                    if (!q.keyMatches(r.key())) continue;
                    raw.add(r);
                    if (capped && raw.size() >= q.limit()) {
                        truncated = !open.isEmpty();
                        break outer;
                    }
                }
                open.removeIf(tp -> c.position(tp) >= end.get(tp));
            }
        }
        raw.sort(Comparator.<ConsumerRecord<String, byte[]>>comparingLong(ConsumerRecord::timestamp)
                .thenComparingLong(ConsumerRecord::offset).reversed());
        if (raw.size() > q.limit()) raw = raw.subList(0, q.limit());

        // raw 는 같은 key 의 최신 BIRTH 로 alias 를 이름으로 바꾼다
        String site = KafkaTopics.siteOf(q.topic());
        boolean resolve = q.topic().startsWith("iiot.raw.") && site != null;
        Map<String, AliasResolver.AliasTable> tables = new HashMap<>();
        List<Map<String, Object>> out = new ArrayList<>();
        for (ConsumerRecord<String, byte[]> r : raw) {
            AliasResolver.AliasTable t = null;
            if (resolve && r.key() != null) {
                if (!tables.containsKey(r.key())) tables.put(r.key(), births.lookup(site, r.key()));
                t = tables.get(r.key());
            }
            out.add(toMap(r, t));
        }
        Map<String, Object> qm = new LinkedHashMap<>();
        qm.put("topic", q.topic());
        qm.put("partition", q.partition());
        qm.put("offset", q.offset());
        qm.put("from", q.from());
        qm.put("to", q.to());
        qm.put("key", q.key());
        qm.put("limit", q.limit());
        qm.put("mode", q.mode().name());
        return new Result(out, scanned, truncated, qm);
    }

    public static Map<String, String> headers(ConsumerRecord<String, byte[]> r) {
        Map<String, String> h = new LinkedHashMap<>();
        for (Header x : r.headers()) h.put(x.key(), x.value() == null ? null : new String(x.value(), StandardCharsets.UTF_8));
        return h;
    }

    static Map<String, Object> toMap(ConsumerRecord<String, byte[]> r, AliasResolver.AliasTable aliases) {
        Map<String, Object> m = new LinkedHashMap<>();
        Map<String, String> h = headers(r);
        m.put("topic", r.topic());
        m.put("partition", r.partition());
        m.put("offset", r.offset());
        m.put("timestamp", r.timestamp());
        m.put("key", r.key());
        m.put("headers", h);
        m.put("msgType", h.get(KafkaHeaderNames.MSG_TYPE));
        m.put("seq", h.get(KafkaHeaderNames.SEQ));
        m.put("brokerRecvTs", RecordDecoder.parseLong(h.get(KafkaHeaderNames.BROKER_RECV_TS)));
        // B02: 저널 행 번호 범위와 전송 등급 (DDATA 만, 1.0 브리지에서는 없음)
        m.put("jid", h.get(KafkaHeaderNames.JID));
        m.put("tier", h.get(KafkaHeaderNames.TIER));
        m.put("size", r.value() == null ? 0 : r.value().length);
        m.putAll(RecordDecoder.decode(r.topic(), h, r.value(), aliases));
        return m;
    }
}
