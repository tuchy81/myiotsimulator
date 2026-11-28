package com.myiot.site.bridge;

import static org.junit.jupiter.api.Assertions.*;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.junit.jupiter.api.Test;

class KafkaUplinkTest {
    @Test
    void fullQueueSignalsBackpressureWhenKafkaUnreachable() throws Exception {
        var props = new BridgeProperties("HHI-D01-P03", "mqtts://h:8883", "127.0.0.1:1", "c", "k", "a", "t", 5, 10_000);
        var uplink = new KafkaUplink(props, new BridgeEvents(), new SimpleMeterRegistry());
        AtomicReference<Boolean> bp = new AtomicReference<>();
        uplink.onBackpressure(bp::set);
        uplink.start();
        try {
            int accepted = 0;
            for (int i = 0; i < 20; i++) {
                var rec = new ProducerRecord<String, byte[]>("iiot.raw.HHI-D01-P03", "k", new byte[] {1});
                if (uplink.offer(new KafkaUplink.Pending(List.of(rec), () -> {}))) accepted++;
            }
            // 큐 5 + 워커가 꺼내 재시도 중인 배치 일부만 받아들이고 나머지는 버린다
            assertTrue(accepted <= 10, "accepted " + accepted);
            assertEquals(Boolean.TRUE, bp.get());
            assertTrue(uplink.isBackpressure());
            assertTrue(uplink.dropped() > 0);
        } finally {
            new Thread(uplink::stop).start(); // 도달 불가 브로커로 종료 대기하지 않는다
        }
    }
}
