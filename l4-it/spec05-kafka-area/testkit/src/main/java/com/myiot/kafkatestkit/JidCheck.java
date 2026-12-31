package com.myiot.kafkatestkit;

import com.myiot.contracts.IdRules;
import com.myiot.contracts.KafkaHeaderNames;
import com.myiot.contracts.KafkaTopics;
import com.myiot.contracts.payload.JidRanges;
import com.myiot.kafkaarea.catalog.KafkaTls;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.consumer.OffsetAndTimestamp;
import org.apache.kafka.common.PartitionInfo;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;

/**
 * jid-check: 엣지 jid 목록 파일과 iiot.raw.{site} 의 jid 헤더를 대조한다 (B02 유실 판정, F12·F13·F14·F16).
 * 컨슈머 그룹 없이 assign 으로 읽으므로 읽기 전용 계정(kafka-console)으로 충분하다. 시작 시점의 끝 오프셋까지만 읽는다.
 * 종료 코드: 0 유실 없음, 1 빠진 jid 있음, 2 오류.
 */
final class JidCheck {
    private JidCheck() {}

    static int run(Args a) throws Exception {
        String bootstrap = a.get("bootstrap", "KAFKA_BOOTSTRAP", "kafka-d01.hhi.local:9093");
        String cert = a.get("cert", "KAFKA_CERT", "/pki/kafka-clients/kafka-console/client.crt");
        String key = a.get("key", "KAFKA_KEY", "/pki/kafka-clients/kafka-console/client.key");
        String ca = a.get("ca", "KAFKA_CA", "/pki/ca.crt");
        String site = a.get("site", "HHI-D01-P03");
        String edge = a.get("edge", null);
        String file = a.get("jids", null);
        long fromTs = a.longOf("from-ts", 0);
        int show = a.intOf("show", 20);
        a.rejectUnknown();
        if (edge == null) throw new IllegalArgumentException("--edge 가 필요합니다 (jid 는 엣지마다 따로 매긴다)");
        if (file == null) throw new IllegalArgumentException("--jids <journal-inspect 가 내보낸 파일> 이 필요합니다");
        IdRules.requireNodeId(site, "site");
        IdRules.requireNodeId(edge, "edgeNodeId");

        JidReconciler rec = new JidReconciler();
        int ranges = 0;
        // "-" 이면 표준 입력 (iiot-kafka testkit 은 컨테이너에서 돌므로 파일 대신 리다이렉트로 넘긴다)
        List<String> lines = "-".equals(file)
                ? new java.io.BufferedReader(new java.io.InputStreamReader(System.in, StandardCharsets.UTF_8)).lines().toList()
                : Files.readAllLines(Path.of(file), StandardCharsets.UTF_8);
        for (String line : lines) ranges += rec.addExpectedLine(line);
        if (ranges == 0) throw new IllegalArgumentException("jid 목록 파일에 jid 가 없습니다: " + file);

        Map<String, Object> p = KafkaTls.clientProps(bootstrap, cert, key, ca);
        p.put("client.id", "jid-check");
        p.put("enable.auto.commit", false);
        p.put("max.poll.records", 2000);
        p.put("key.deserializer", ByteArrayDeserializer.class);
        p.put("value.deserializer", ByteArrayDeserializer.class);
        String topic = KafkaTopics.raw(site);
        long scanned = 0;
        try (KafkaConsumer<byte[], byte[]> c = new KafkaConsumer<>(p)) {
            List<TopicPartition> tps = new ArrayList<>();
            List<PartitionInfo> infos = c.partitionsFor(topic, Duration.ofSeconds(15));
            if (infos == null || infos.isEmpty()) throw new IllegalArgumentException("토픽이 없습니다: " + topic);
            for (PartitionInfo pi : infos) tps.add(new TopicPartition(topic, pi.partition()));
            c.assign(tps);
            Map<TopicPartition, Long> end = c.endOffsets(tps, Duration.ofSeconds(15));
            if (fromTs > 0) {
                Map<TopicPartition, Long> q = new HashMap<>();
                for (TopicPartition tp : tps) q.put(tp, fromTs);
                Map<TopicPartition, OffsetAndTimestamp> o = c.offsetsForTimes(q, Duration.ofSeconds(15));
                for (TopicPartition tp : tps) {
                    OffsetAndTimestamp x = o.get(tp);
                    c.seek(tp, x == null ? end.get(tp) : x.offset());
                }
            } else {
                c.seekToBeginning(tps);
            }
            Map<TopicPartition, Long> remaining = new HashMap<>(end);
            int idle = 0;
            while (!remaining.isEmpty() && idle < 10) {
                var batch = c.poll(Duration.ofMillis(500));
                if (batch.isEmpty()) idle++;
                else idle = 0;
                for (ConsumerRecord<byte[], byte[]> r : batch) {
                    scanned++;
                    String e = header(r, KafkaHeaderNames.EDGE_NODE_ID);
                    if (!edge.equals(e) || !"DDATA".equals(header(r, KafkaHeaderNames.MSG_TYPE))) continue;
                    rec.addSeen(header(r, KafkaHeaderNames.JID));
                }
                for (TopicPartition tp : new ArrayList<>(remaining.keySet())) {
                    if (c.position(tp) >= remaining.get(tp)) remaining.remove(tp);
                }
            }
        }
        JidReconciler.Report r = rec.report();
        System.out.printf("jid-check: %s edge=%s · 훑은 레코드 %d · 그 엣지의 DDATA %d (jid 없음 %d)%n", topic, edge, scanned, r.seenRecords(),
                r.recordsWithoutJid());
        System.out.printf("  기대 jid %d · Kafka 에서 본 jid %d (중복 %d) · 빠진 jid %d · 목록 밖 jid %d%n", r.expectedCount(), r.seenCount(),
                r.duplicates(), r.missingCount(), r.extraCount());
        if (!r.lossFree()) {
            List<long[]> m = r.missing().subList(0, Math.min(show, r.missing().size()));
            System.out.println("  빠진 범위" + (r.missing().size() > show ? " (앞 " + show + "개)" : "") + ": " + JidRanges.format(m));
            System.out.println("summary: LOSS missing=" + r.missingCount());
            return 1;
        }
        System.out.println("summary: OK missing=0 duplicates=" + r.duplicates());
        return 0;
    }

    private static String header(ConsumerRecord<?, ?> r, String name) {
        Header h = r.headers().lastHeader(name);
        return h == null || h.value() == null ? null : new String(h.value(), StandardCharsets.UTF_8);
    }
}
