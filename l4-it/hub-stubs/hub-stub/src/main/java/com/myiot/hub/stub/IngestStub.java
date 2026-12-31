package com.myiot.hub.stub;

import com.myiot.contracts.ContractVersion;
import com.myiot.contracts.Json;
import com.myiot.contracts.KafkaHeaderNames;
import com.myiot.contracts.KafkaTopics;
import com.myiot.contracts.payload.StdRecord;
import com.myiot.contracts.sparkplug.SparkplugCodec;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.header.Header;
import org.eclipse.tahu.protobuf.SparkplugBProto.Payload;
import org.eclipse.tahu.protobuf.SparkplugBProto.Payload.Metric;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * C09 stub (아키텍처 §4.1 6단계, §9.2). iiot.raw·birth를 읽어 alias를 이름으로 풀고, 정적 바인딩으로 StdRecord를 만든다.
 * 바인딩 없는 메트릭은 iiot.unmapped, 풀 수 없는 레코드는 iiot.dlq로 보낸다. 재처리·등록 이벤트는 없다.
 */
@Component
public class IngestStub {
    private static final Logger log = LoggerFactory.getLogger(IngestStub.class);
    static final Pattern SOURCE = Pattern.compile("iiot\\.(raw|device\\.birth)\\..*");
    /** iiot.unmapped.{site} 헤더: 그 레코드의 미매핑 메트릭 이름 목록 (쉼표). hub-services HubHeaders.UNMAPPED_METRICS 와 같다. */
    static final String UNMAPPED_METRICS = "unmappedMetrics";

    private final KafkaClients clients;
    private final Bindings bindings;
    /** key(edge/device) → alias → [이름, 단위]. birth 토픽(compact)으로 복원된다. */
    private final Map<String, Map<Long, String[]>> aliases = new ConcurrentHashMap<>();
    final AtomicLong std = new AtomicLong(), unmapped = new AtomicLong(), dlq = new AtomicLong(), raw = new AtomicLong();
    private volatile boolean running = true;
    private Thread thread;

    private final boolean enabled;

    public IngestStub(KafkaClients clients, Bindings bindings) {
        this(clients, bindings, true);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public IngestStub(KafkaClients clients, Bindings bindings, StubProperties props) {
        this(clients, bindings, !props.hubServices());
    }

    IngestStub(KafkaClients clients, Bindings bindings, boolean enabled) {
        this.clients = clients;
        this.bindings = bindings;
        this.enabled = enabled;
    }

    public boolean enabled() { return enabled; }

    @PostConstruct
    void start() {
        if (!enabled) {
            log.info("hub-services 모드: stub 의 C09 는 돌리지 않습니다 (l4-it/hub-services c09-ingest 가 맡음)");
            return;
        }
        thread = new Thread(this::loop, "c09-ingest-stub");
        thread.setDaemon(true);
        thread.start();
    }

    @PreDestroy
    void stop() { running = false; }

    private void loop() {
        while (running) {
            try (KafkaConsumer<String, byte[]> c = clients.consumer("c09-ingest-stub");
                 KafkaProducer<String, byte[]> p = clients.producer()) {
                c.subscribe(SOURCE);
                while (running) {
                    for (ConsumerRecord<String, byte[]> r : c.poll(Duration.ofMillis(500))) {
                        for (ProducerRecord<String, byte[]> out : handle(r.topic(), r.key(), r.value(), r.headers().toArray())) p.send(out);
                    }
                }
            } catch (Exception e) {
                log.warn("ingest stub: {} — 5초 뒤 다시 시도", e.toString());
                sleep(5000);
            }
        }
    }

    /** 레코드 1건 처리. 내보낼 레코드를 돌려준다 (시험하기 쉽게 Kafka와 분리). */
    List<ProducerRecord<String, byte[]>> handle(String topic, String key, byte[] value, Header[] headers) {
        List<ProducerRecord<String, byte[]>> out = new ArrayList<>();
        String site = KafkaTopics.siteOf(topic);
        String msgType = header(headers, KafkaHeaderNames.MSG_TYPE);
        String edge = header(headers, KafkaHeaderNames.EDGE_NODE_ID);
        String device = header(headers, KafkaHeaderNames.DEVICE_ID);
        if (site == null || key == null || value == null) return out;
        Payload payload;
        try {
            payload = SparkplugCodec.decode(value);
        } catch (Exception e) {
            if (topic.startsWith("iiot.raw.")) { dlq.incrementAndGet(); out.add(copy(KafkaTopics.dlq(site), key, value, headers, "E_DECODE")); }
            return out;
        }
        if ("DBIRTH".equals(msgType) || (msgType == null && topic.startsWith("iiot.device.birth.") && key.contains("/"))) {
            Map<Long, String[]> table = new ConcurrentHashMap<>();
            for (Metric m : payload.getMetricsList()) {
                if (m.hasAlias() && m.hasName()) table.put(m.getAlias(), new String[] {m.getName(), SparkplugCodec.engUnit(m)});
            }
            aliases.put(key, table);
        }
        if (!topic.startsWith("iiot.raw.") || device == null || edge == null) return out; // birth 토픽은 alias 복원에만 쓴다
        raw.incrementAndGet();
        Map<Long, String[]> table = aliases.getOrDefault(key, Map.of());
        List<String> unmappedNames = new ArrayList<>();
        boolean birth = "DBIRTH".equals(msgType);
        for (Metric m : payload.getMetricsList()) {
            // DBIRTH 의 값 없는 메트릭은 정의일 뿐이다 (값으로 내면 시계열 첫 값이 null 이 된다)
            if (birth && (m.getIsNull() || m.getValueCase() == Metric.ValueCase.VALUE_NOT_SET)) continue;
            String[] def = m.hasName() ? new String[] {m.getName(), SparkplugCodec.engUnit(m)} : table.get(m.getAlias());
            if (def == null) { unmappedNames.add("alias:" + m.getAlias()); continue; }   // BIRTH를 아직 못 봄
            Bindings.Binding b = bindings.find(site, edge, device, def[0]);
            if (b == null) { unmappedNames.add(def[0]); continue; }
            StdRecord rec = new StdRecord(b.assetId(), b.metricId(), m.getTimestamp(), SparkplugCodec.getValue(m),
                    SparkplugCodec.quality(m), b.unit() != null ? b.unit() : def[1], m.getIsHistorical(),
                    site, edge, device, def[0], ContractVersion.CURRENT);
            std.incrementAndGet();
            out.add(new ProducerRecord<>(KafkaTopics.std(site), b.assetId(), Json.write(rec)));
        }
        if (!unmappedNames.isEmpty()) {
            unmapped.incrementAndGet();
            ProducerRecord<String, byte[]> u = copy(KafkaTopics.unmapped(site), key, value, headers, null);
            // 허브 C09 와 같은 헤더 (Kafka 콘솔 K8 이 메트릭별로 묶는다)
            u.headers().add(UNMAPPED_METRICS, String.join(",", unmappedNames).getBytes(StandardCharsets.UTF_8));
            out.add(u);
        }
        return out;
    }

    private static ProducerRecord<String, byte[]> copy(String topic, String key, byte[] value, Header[] headers, String reason) {
        ProducerRecord<String, byte[]> r = new ProducerRecord<>(topic, key, value);
        for (Header h : headers) r.headers().add(h);
        if (reason != null) r.headers().add(KafkaHeaderNames.DLQ_REASON, reason.getBytes(StandardCharsets.UTF_8));
        return r;
    }

    static String header(Header[] headers, String name) {
        for (Header h : headers) if (h.key().equals(name) && h.value() != null) return new String(h.value(), StandardCharsets.UTF_8);
        return null;
    }

    static void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }
}
