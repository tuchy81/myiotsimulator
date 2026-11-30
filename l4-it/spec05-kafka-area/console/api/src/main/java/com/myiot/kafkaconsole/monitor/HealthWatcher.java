package com.myiot.kafkaconsole.monitor;

import com.myiot.contracts.KafkaHeaderNames;
import com.myiot.contracts.KafkaTopics;
import com.myiot.kafkaarea.catalog.ClusterInspector;
import com.myiot.kafkaconsole.config.KafkaClients;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.consumer.OffsetAndTimestamp;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.header.Header;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * `iiot.device.health` 를 따라 읽으며 사이트별 마지막 수신 시각을 기억한다 (§6.4 사이트 무수신 경보).
 * 그룹 없는 컨슈머로 읽고 커밋하지 않는다.
 */
@Component
public class HealthWatcher implements Runnable {
    private static final Logger log = LoggerFactory.getLogger(HealthWatcher.class);
    private final KafkaClients clients;
    private final Map<String, Long> lastBySite = new ConcurrentHashMap<>();
    private final Map<String, Long> lastByEdge = new ConcurrentHashMap<>();
    private volatile boolean running = true;
    private volatile long watchingSince;
    private Thread thread;

    public HealthWatcher(KafkaClients clients) {
        this.clients = clients;
    }

    @PostConstruct
    void start() {
        thread = new Thread(this, "health-watcher");
        thread.setDaemon(true);
        thread.start();
    }

    @PreDestroy
    void stop() {
        running = false;
        if (thread != null) thread.interrupt();
    }

    /** 사이트의 마지막 health 레코드 시각 (없으면 null). */
    public Long lastHealth(String site) {
        return lastBySite.get(site);
    }

    public Map<String, Long> edges() {
        return lastByEdge;
    }

    /** 따라 읽기 시작한 시각. 0 이면 아직 붙지 못했다. */
    public long watchingSince() {
        return watchingSince;
    }

    @Override
    public void run() {
        while (running) {
            try (KafkaConsumer<String, byte[]> c = clients.viewerConsumer("kafka-console-health", 500)) {
                var infos = c.partitionsFor(KafkaTopics.HEALTH, Duration.ofSeconds(10));
                if (infos == null || infos.isEmpty()) throw new IllegalStateException("topic not found");
                List<TopicPartition> tps = infos.stream().map(p -> new TopicPartition(p.topic(), p.partition())).toList();
                c.assign(tps);
                // 최근 10분부터 읽어 재시작 직후에도 마지막 수신 시각을 안다
                long from = System.currentTimeMillis() - 10 * 60_000L;
                Map<TopicPartition, Long> q = new HashMap<>();
                tps.forEach(tp -> q.put(tp, from));
                Map<TopicPartition, OffsetAndTimestamp> at = c.offsetsForTimes(q);
                Map<TopicPartition, Long> end = c.endOffsets(tps);
                for (TopicPartition tp : tps) c.seek(tp, at.get(tp) == null ? end.get(tp) : at.get(tp).offset());
                watchingSince = System.currentTimeMillis();
                while (running) {
                    for (ConsumerRecord<String, byte[]> r : c.poll(Duration.ofSeconds(1))) {
                        Header h = r.headers().lastHeader(KafkaHeaderNames.SITE);
                        if (h != null && h.value() != null) lastBySite.merge(new String(h.value(), StandardCharsets.UTF_8), r.timestamp(), Math::max);
                        if (r.key() != null) lastByEdge.merge(r.key(), r.timestamp(), Math::max);
                    }
                }
            } catch (Exception e) {
                if (!running) return;
                // 카탈로그 적용 전에는 토픽이나 권한이 없다. 잠시 뒤 다시 시도한다
                log.debug("health watcher waiting: {}", ClusterInspector.rootMessage(e));
                watchingSince = 0;
                try {
                    Thread.sleep(10_000);
                } catch (InterruptedException ie) {
                    return;
                }
            }
        }
    }
}
