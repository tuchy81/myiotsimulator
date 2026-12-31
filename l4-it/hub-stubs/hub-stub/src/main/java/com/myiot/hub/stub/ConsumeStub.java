package com.myiot.hub.stub;

import com.myiot.contracts.Json;
import com.myiot.contracts.KafkaTopics;
import com.myiot.contracts.payload.StdRecord;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.atomic.AtomicLong;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 소비 계층 stub (아키텍처 §9.2). iiot.std에서 갈라져 나오는 세 갈래를 메모리 표로 흉내 낸다.
 *  - C14 싱크: asset_id + metric_id 별 최신값 (시계열 DB 없음)
 *  - C16→C17 UNS: UNS 경로 → JSON (MQTT 브로커 없음, REST로만 조회)
 *  - C18→C19 AAS: Shell urn:hhi:aas:{assetId} / Submodel OperationalData / Property idShort
 */
@Component
public class ConsumeStub {
    private static final Logger log = LoggerFactory.getLogger(ConsumeStub.class);
    public static final String SUBMODEL = "OperationalData";

    private final KafkaClients clients;
    private final Bindings bindings;
    final Map<String, StdRecord> latest = new ConcurrentSkipListMap<>();
    final Map<String, Map<String, Object>> uns = new ConcurrentSkipListMap<>();
    /** shellId → idShort → property */
    final Map<String, Map<String, Map<String, Object>>> aas = new ConcurrentSkipListMap<>();
    final AtomicLong consumed = new AtomicLong();
    private volatile boolean running = true;

    /** hub-services 모드면 C14 자리(최신값 표)는 쓰지 않는다 (C14 = l4-it/hub-services c14-sink). */
    private final boolean keepLatest;
    final AtomicLong protobuf = new AtomicLong(), json = new AtomicLong();

    public ConsumeStub(KafkaClients clients, Bindings bindings) {
        this(clients, bindings, true);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public ConsumeStub(KafkaClients clients, Bindings bindings, StubProperties props) {
        this(clients, bindings, !props.hubServices());
    }

    ConsumeStub(KafkaClients clients, Bindings bindings, boolean keepLatest) {
        this.clients = clients;
        this.bindings = bindings;
        this.keepLatest = keepLatest;
    }

    public boolean keepsLatest() { return keepLatest; }

    /** iiot.std 값 형식 헤더 (INTERFACES-v2.2 §6). 계약 KafkaHeaderNames 에 아직 없다. */
    static final String CONTENT_TYPE = "contentType";

    /**
     * 헤더 contentType 이 Protobuf 면 Protobuf StdRecord(허브 C09), 아니면 1차 JSON StdRecord(stub C09) 로 읽는다.
     */
    StdRecord decode(byte[] value, String contentType) {
        if (contentType != null && contentType.startsWith("application/x-protobuf")) {
            try {
                com.myiot.contracts.std.StdRecord p = com.myiot.contracts.std.StdRecord.parseFrom(value);
                protobuf.incrementAndGet();
                Object v = switch (p.getValueCase()) {
                    case D -> p.getD();
                    case I -> p.getI();
                    case B -> p.getB();
                    case S -> p.getS();
                    case VALUE_NOT_SET -> null;
                };
                com.myiot.contracts.payload.Quality q;
                try {
                    q = com.myiot.contracts.payload.Quality.valueOf(p.getQuality());
                } catch (IllegalArgumentException e) {
                    q = com.myiot.contracts.payload.Quality.GOOD;
                }
                return new StdRecord(p.getAssetId(), p.getMetricId(), p.getTsMs(), v, q, p.getUnit(), p.getIsHistorical(), p.getSite(),
                        p.getEdgeNodeId(), p.getDeviceId(), p.getSourceMetric(), p.getContractVer());
            } catch (com.google.protobuf.InvalidProtocolBufferException e) {
                throw new IllegalArgumentException("Protobuf StdRecord 아님: " + e.getMessage(), e);
            }
        }
        StdRecord r = Json.read(value, StdRecord.class);
        json.incrementAndGet();
        return r;
    }

    @PostConstruct
    void start() {
        Thread t = new Thread(this::loop, "c16-uns-stub");
        t.setDaemon(true);
        t.start();
    }

    @PreDestroy
    void stop() { running = false; }

    private void loop() {
        while (running) {
            try (KafkaConsumer<String, byte[]> c = clients.consumer("c16-uns-stub")) {
                c.subscribe(KafkaTopics.STD_PATTERN);
                while (running) {
                    for (ConsumerRecord<String, byte[]> r : c.poll(Duration.ofMillis(500))) {
                        try {
                            apply(decode(r.value(), IngestStub.header(r.headers().toArray(), CONTENT_TYPE)));
                        } catch (RuntimeException e) {
                            log.debug("skip std record: {}", e.getMessage());
                        }
                    }
                }
            } catch (Exception e) {
                log.warn("consume stub: {} — 5초 뒤 다시 시도", e.toString());
                IngestStub.sleep(5000);
            }
        }
    }

    void apply(StdRecord r) {
        consumed.incrementAndGet();
        String k = r.assetId() + "/" + r.metricId();
        StdRecord prev = latest.get(k);
        if (prev != null && prev.tsMs() > r.tsMs()) return;   // 재전송된 과거 값은 현재값을 덮지 않는다
        if (r.historical()) return;                             // is_historical 값은 현재값에 넣지 않는다 — 첫 값이어도 (B02)
        latest.put(k, r);                                       // hub-services 모드에서는 현재값 판정용으로만 쓰고 C14 자리로 내보이지 않는다
        Bindings.Binding b = bindings.byAsset(r.assetId(), r.metricId());
        if (b == null) return;
        if (b.unsPath() != null) {
            Map<String, Object> v = new LinkedHashMap<>();
            v.put("value", r.value());
            v.put("ts", r.tsMs());
            v.put("quality", r.quality());
            v.put("unit", r.unit());
            v.put("assetId", r.assetId());
            uns.put(b.unsPath(), v);
        }
        if (b.aasIdShort() != null) {
            Map<String, Object> p = new LinkedHashMap<>();
            p.put("modelType", "Property");
            p.put("idShort", b.aasIdShort());
            p.put("valueType", r.value() instanceof Number ? "xs:double" : r.value() instanceof Boolean ? "xs:boolean" : "xs:string");
            p.put("value", String.valueOf(r.value()));
            p.put("timestamp", r.tsMs());
            aas.computeIfAbsent("urn:hhi:aas:" + r.assetId(), x -> new ConcurrentSkipListMap<>()).put(b.aasIdShort(), p);
        }
    }
}
