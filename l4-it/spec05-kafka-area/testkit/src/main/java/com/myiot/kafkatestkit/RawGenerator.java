package com.myiot.kafkatestkit;

import com.myiot.contracts.IdRules;
import com.myiot.contracts.Json;
import com.myiot.contracts.KafkaTopics;
import com.myiot.contracts.MsgType;
import com.myiot.kafkaarea.catalog.ClusterInspector;
import com.myiot.kafkaarea.catalog.KafkaTls;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.apache.kafka.common.serialization.StringSerializer;

/** raw 생성기 (스펙 05 §7). 브리지 없이 Kafka 영역을 단독으로 시험한다. */
final class RawGenerator {
    private RawGenerator() {}

    private static final class Edge {
        final String site, id, bridgeId;
        final List<String> devices = new ArrayList<>();
        long seq;
        long jid = 1;   // B02: 엣지별 저널 행 번호 흉내 (--jid)
        final long bdSeq = System.currentTimeMillis() / 1000 % 256;

        Edge(String site, String id, String bridgeId) {
            this.site = site;
            this.id = id;
            this.bridgeId = bridgeId;
        }

        long nextSeq() {
            long s = seq;
            seq = (seq + 1) % 256;
            return s;
        }
    }

    private static final class Stats {
        final AtomicLong sent = new AtomicLong(), acked = new AtomicLong(), errors = new AtomicLong(), bytes = new AtomicLong();
        long[] lat = new long[4096];
        int n;
        volatile String lastError;

        synchronized void latency(long ms) {
            if (n == lat.length) lat = Arrays.copyOf(lat, n * 2 > 2_000_000 ? n : n * 2);
            if (n < lat.length) lat[n++] = ms;
        }

        synchronized long pct(double p) {
            if (n == 0) return 0;
            long[] c = Arrays.copyOf(lat, n);
            Arrays.sort(c);
            return c[Math.min(n - 1, (int) Math.ceil(p * n) - 1)];
        }
    }

    static int run(Args a) throws Exception {
        String bootstrap = a.get("bootstrap", "KAFKA_BOOTSTRAP", "kafka-d01.hhi.local:9093");
        String cert = a.get("cert", "KAFKA_CERT", "/pki/bridge/client.crt");
        String key = a.get("key", "KAFKA_KEY", "/pki/bridge/client.key");
        String ca = a.get("ca", "KAFKA_CA", "/pki/ca.crt");
        List<String> sites = a.list("sites", "HHI-D01-P03");
        int edges = a.intOf("edges", 2), devices = a.intOf("devices", 1), tags = a.intOf("tags", 20);
        long periodMs = a.longOf("period-ms", 1000), healthPeriodS = a.longOf("health-period-s", 10), durationS = a.longOf("duration-s", 30);
        String bridgeIdOpt = a.get("bridge-id", null);
        String edgePrefix = a.get("edge-prefix", "GEN-EDGE-");
        boolean noDeath = a.flag("no-death");
        boolean jid = a.flag("jid");
        a.rejectUnknown();
        if (edges < 1 || devices < 1 || tags < 1 || periodMs < 1) throw new IllegalArgumentException("edges, devices, tags, period-ms 는 1 이상");

        List<Edge> all = new ArrayList<>();
        for (String site : sites) {
            IdRules.requireNodeId(site, "site");
            for (int e = 1; e <= edges; e++) {
                Edge edge = new Edge(site, IdRules.requireNodeId(String.format("%s%03d", edgePrefix, e), "edgeNodeId"),
                        bridgeIdOpt == null ? "bridge-" + site : bridgeIdOpt);
                for (int d = 1; d <= devices; d++) edge.devices.add(String.format("PLC-%02d", d));
                all.add(edge);
            }
        }

        Map<String, Object> p = KafkaTls.clientProps(bootstrap, cert, key, ca);
        p.put("client.id", "raw-generator");
        // 프로듀서 요구 (스펙 00 §6.4 MUST)
        p.put("acks", "all");
        p.put("enable.idempotence", true);
        p.put("compression.type", "lz4");
        p.put("linger.ms", 5);
        p.put("delivery.timeout.ms", 30_000);
        p.put("request.timeout.ms", 10_000);
        p.put("max.block.ms", 15_000);
        p.put("key.serializer", StringSerializer.class);
        p.put("value.serializer", ByteArraySerializer.class);

        Stats st = new Stats();
        AtomicBoolean stop = new AtomicBoolean();
        Thread main = Thread.currentThread();
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            stop.set(true);
            try {
                main.join(10_000);
            } catch (InterruptedException ignored) {
                // 종료 중
            }
        }));
        System.out.printf("raw-gen: bootstrap=%s sites=%s edges=%d devices=%d tags=%d period=%dms duration=%ds%n",
                bootstrap, sites, edges, devices, tags, periodMs, durationS);

        long started = System.currentTimeMillis();
        try (KafkaProducer<String, byte[]> producer = new KafkaProducer<>(p)) {
            // BIRTH
            for (Edge e : all) {
                long now = System.currentTimeMillis();
                send(producer, st, RawRecords.record(KafkaTopics.birth(e.site), KafkaTopics.deviceKey(e.id, null), RawRecords.nbirth(e.bdSeq, now),
                        e.site, e.id, null, MsgType.NBIRTH, 0, now, e.bridgeId));
                e.seq = 1;
                send(producer, st, RawRecords.record(KafkaTopics.LIFECYCLE, KafkaTopics.deviceKey(e.id, null),
                        RawRecords.lifecycle(MsgType.NBIRTH, e.site, e.id, null, e.bdSeq, now), e.site, e.id, null, MsgType.NBIRTH, 0, now, e.bridgeId));
                for (String d : e.devices) {
                    long seq = e.nextSeq();
                    byte[] birth = RawRecords.dbirth(tags, seq, now);
                    String k = KafkaTopics.deviceKey(e.id, d);
                    send(producer, st, RawRecords.record(KafkaTopics.raw(e.site), k, birth, e.site, e.id, d, MsgType.DBIRTH, seq, now, e.bridgeId));
                    send(producer, st, RawRecords.record(KafkaTopics.birth(e.site), k, birth, e.site, e.id, d, MsgType.DBIRTH, seq, now, e.bridgeId));
                    send(producer, st, RawRecords.record(KafkaTopics.LIFECYCLE, k, RawRecords.lifecycle(MsgType.DBIRTH, e.site, e.id, d, null, now),
                            e.site, e.id, d, MsgType.DBIRTH, seq, now, e.bridgeId));
                }
            }
            producer.flush();
            if (st.errors.get() > 0) {
                System.err.println("raw-gen: BIRTH 쓰기 실패: " + st.lastError);
                return finish(st, started, 1);
            }

            long tick = 0, nextReport = started + 5_000, nextHealth = started;
            while (!stop.get() && (durationS == 0 || System.currentTimeMillis() - started < durationS * 1000)) {
                long due = started + tick * periodMs;
                long wait = due - System.currentTimeMillis();
                if (wait > 0) {
                    try {
                        Thread.sleep(wait);
                    } catch (InterruptedException ie) {
                        break;
                    }
                }
                long now = System.currentTimeMillis();
                for (Edge e : all) {
                    for (String d : e.devices) {
                        long seq = e.nextSeq();
                        // 메트릭 시각은 수집 시각, brokerRecvTs 는 사이트 브로커 수신 시각. 그 사이의 수집 지연을 흉내 낸다
                        long metricTs = now - ThreadLocalRandom.current().nextLong(5, 40);
                        var rec = RawRecords.record(KafkaTopics.raw(e.site), KafkaTopics.deviceKey(e.id, d),
                                RawRecords.ddata(tags, seq, metricTs, tick), e.site, e.id, d, MsgType.DDATA, seq, now, e.bridgeId);
                        if (jid) RawRecords.jid(rec, e.jid++);
                        send(producer, st, rec);
                    }
                }
                if (now >= nextHealth) {
                    for (Edge e : all) {
                        send(producer, st, RawRecords.record(KafkaTopics.HEALTH, e.id, RawRecords.health(e.id, now, tick),
                                e.site, e.id, null, MsgType.NDATA, e.nextSeq(), now, e.bridgeId));
                    }
                    nextHealth = now + healthPeriodS * 1000;
                }
                if (now >= nextReport) {
                    System.out.printf("raw-gen: sent=%d acked=%d errors=%d p95=%dms%n", st.sent.get(), st.acked.get(), st.errors.get(), st.pct(0.95));
                    nextReport = now + 5_000;
                }
                tick++;
            }
            if (!noDeath) {
                long now = System.currentTimeMillis();
                for (Edge e : all) {
                    for (String d : e.devices) {
                        send(producer, st, RawRecords.record(KafkaTopics.LIFECYCLE, KafkaTopics.deviceKey(e.id, d),
                                RawRecords.lifecycle(MsgType.DDEATH, e.site, e.id, d, null, now), e.site, e.id, d, MsgType.DDEATH, e.nextSeq(), now, e.bridgeId));
                    }
                    send(producer, st, RawRecords.record(KafkaTopics.LIFECYCLE, e.id, RawRecords.lifecycle(MsgType.NDEATH, e.site, e.id, null, e.bdSeq, now),
                            e.site, e.id, null, MsgType.NDEATH, 0, now, e.bridgeId));
                }
            }
            producer.flush();
            producer.close(Duration.ofSeconds(10));
        }
        return finish(st, started, st.errors.get() > 0 || st.acked.get() != st.sent.get() ? 1 : 0);
    }

    private static void send(KafkaProducer<String, byte[]> producer, Stats st, ProducerRecord<String, byte[]> r) {
        long t0 = System.nanoTime();
        st.sent.incrementAndGet();
        st.bytes.addAndGet(r.value().length);
        try {
            producer.send(r, (md, ex) -> {
                if (ex != null) {
                    st.errors.incrementAndGet();
                    st.lastError = r.topic() + ": " + ClusterInspector.rootMessage(ex);
                } else {
                    st.acked.incrementAndGet();
                    st.latency((System.nanoTime() - t0) / 1_000_000);
                }
            });
        } catch (Exception ex) {
            st.errors.incrementAndGet();
            st.lastError = r.topic() + ": " + ClusterInspector.rootMessage(ex);
        }
    }

    private static int finish(Stats st, long started, int code) {
        double sec = Math.max(0.001, (System.currentTimeMillis() - started) / 1000.0);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("sent", st.sent.get());
        m.put("acked", st.acked.get());
        m.put("errors", st.errors.get());
        m.put("lost", st.sent.get() - st.acked.get() - st.errors.get());
        m.put("valueBytes", st.bytes.get());
        m.put("seconds", Math.round(sec * 10) / 10.0);
        m.put("recordsPerSec", Math.round(st.acked.get() / sec * 10) / 10.0);
        m.put("mbPerSec", Math.round(st.bytes.get() / sec / 1024 / 1024 * 1000) / 1000.0);
        m.put("ackLatencyMsP50", st.pct(0.50));
        m.put("ackLatencyMsP95", st.pct(0.95));
        m.put("ackLatencyMsMax", st.pct(1.0));
        m.put("lastError", st.lastError);
        m.put("result", code == 0 ? "OK" : "FAILED");
        System.out.println("raw-gen summary: " + Json.writeString(m));
        return code;
    }
}
