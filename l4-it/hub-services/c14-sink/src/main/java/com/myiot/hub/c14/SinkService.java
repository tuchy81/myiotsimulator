package com.myiot.hub.c14;

import com.myiot.hub.common.ConsumerLoop;
import com.myiot.hub.common.HubHeaders;
import com.myiot.hub.common.KafkaClients;
import com.myiot.hub.common.StdCodec;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * C14: iiot.std.* (그룹 c14-sink) → 시계열 upsert → 커밋. at-least-once 이지만 upsert 키 덕분에 다시 받아도 행이 늘지 않는다.
 * Protobuf(헤더 contentType)와 1차 JSON 을 모두 읽는다. 못 읽는 레코드는 세고 건너뛴다 (DLQ 는 C09 몫).
 */
public class SinkService {
    private static final Logger log = LoggerFactory.getLogger(SinkService.class);
    static final Pattern STD = Pattern.compile("iiot\\.std\\..*");

    private final KafkaClients clients;
    private final TimeSeriesSink sink;
    private final MeterRegistry meters;
    private final Timer batchTimer;
    final AtomicLong consumed = new AtomicLong(), upserted = new AtomicLong(), decodeErrors = new AtomicLong();
    private ConsumerLoop loop;

    public SinkService(KafkaClients clients, TimeSeriesSink sink, MeterRegistry meters) {
        this.clients = clients;
        this.sink = sink;
        this.meters = meters;
        this.batchTimer = Timer.builder("iiot.c14.upsert.latency").description("배치 upsert 시간").register(meters);
    }

    /** 배치 1개 → 행 목록 (단위 시험용으로 분리). */
    List<StdRow> rows(Iterable<ConsumerRecord<String, byte[]>> batch) {
        List<StdRow> rows = new ArrayList<>();
        for (ConsumerRecord<String, byte[]> r : batch) {
            consumed.incrementAndGet();
            try {
                rows.add(StdRow.of(StdCodec.decode(r.value(), HubHeaders.get(r.headers(), HubHeaders.CONTENT_TYPE))));
            } catch (IllegalArgumentException e) {
                decodeErrors.incrementAndGet();
                Counter.builder("iiot.c14.decode.errors").tag("topic", r.topic()).register(meters).increment();
            }
        }
        return rows;
    }

    public void start() {
        loop = new ConsumerLoop("c14-sink", () -> clients.consumer("c14-sink"), c -> c.subscribe(STD), batch -> {
            List<StdRow> rows = rows(batch);
            int n = batchTimer.recordCallable(() -> sink.upsert(rows));
            upserted.addAndGet(n);
            Counter.builder("iiot.c14.rows.upserted").register(meters).increment(n);
        }, true).start();
        log.info("C14 싱크 시작 (iiot.std.* → std_value)");
    }

    public boolean connected() { return loop != null && loop.connected(); }

    public void stop() {
        if (loop != null) loop.close();
    }
}
