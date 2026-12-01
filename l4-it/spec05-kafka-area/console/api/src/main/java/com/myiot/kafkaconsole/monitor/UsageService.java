package com.myiot.kafkaconsole.monitor;

import com.myiot.kafkaconsole.catalog.CatalogService;
import com.myiot.kafkaconsole.config.ConsoleProperties;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * 토픽별 크기와 7일 추세 (스펙 05 K3, §6.4 토픽 크기 급증). 크기는 브로커 로그 디렉터리의 복제본 크기 합이다(복제 포함, 압축 뒤).
 * 표본을 DB 에 쌓아 콘솔을 다시 띄워도 추세가 남는다. 8일이 지난 표본은 지운다.
 */
@Service
public class UsageService {
    private static final Logger log = LoggerFactory.getLogger(UsageService.class);
    private static final long WEEK_MS = 7 * 86_400_000L;

    private final ClusterService cluster;
    private final CatalogService catalog;
    private final ConsoleProperties props;
    private final JdbcTemplate jdbc;

    public UsageService(ClusterService cluster, CatalogService catalog, ConsoleProperties props, JdbcTemplate jdbc) {
        this.cluster = cluster;
        this.catalog = catalog;
        this.props = props;
        this.jdbc = jdbc;
    }

    @Scheduled(fixedDelayString = "${iiot.console.usage-sample-seconds:3600}", initialDelay = 30, timeUnit = TimeUnit.SECONDS)
    public void sample() {
        try {
            ClusterService.Snapshot s = cluster.snapshot();
            if (!s.ok()) return;
            Timestamp now = new Timestamp(System.currentTimeMillis());
            List<Object[]> rows = new ArrayList<>();
            for (String t : s.descriptions().keySet()) {
                if (t.startsWith("__")) continue;
                rows.add(new Object[] {t, now, s.topicBytes().getOrDefault(t, 0L), s.topicEndOffsets().getOrDefault(t, 0L)});
            }
            if (!rows.isEmpty()) jdbc.batchUpdate("insert into topic_size_sample(topic, ts, size_bytes, end_offset) values (?,?,?,?)", rows);
            jdbc.update("delete from topic_size_sample where ts < now() - interval '8 days'");
        } catch (Exception e) {
            log.debug("usage sample failed: {}", e.toString());
        }
    }

    /** 토픽별 크기, 7일 평균, 급증 여부, 일별 추세. */
    public List<Map<String, Object>> usage() {
        ClusterService.Snapshot s = cluster.snapshot();
        if (!s.ok()) throw new org.apache.kafka.common.KafkaException(s.error());
        Timestamp since = new Timestamp(System.currentTimeMillis() - WEEK_MS);
        Map<String, Map<String, Object>> avg = new HashMap<>();
        for (Map<String, Object> r : jdbc.queryForList(
                "select topic, avg(size_bytes) as avg_bytes, count(*) as n, min(ts) as first_ts from topic_size_sample where ts >= ? group by topic", since)) {
            avg.put((String) r.get("topic"), r);
        }
        Map<String, List<Map<String, Object>>> trend = new HashMap<>();
        for (Map<String, Object> r : jdbc.queryForList(
                "select topic, date_trunc('day', ts) as day, max(size_bytes) as bytes, max(end_offset) as records from topic_size_sample "
                        + "where ts >= ? group by topic, date_trunc('day', ts) order by topic, day", since)) {
            Map<String, Object> p = new LinkedHashMap<>();
            p.put("day", ((Timestamp) r.get("day")).getTime());
            p.put("bytes", r.get("bytes"));
            p.put("records", r.get("records"));
            trend.computeIfAbsent((String) r.get("topic"), k -> new ArrayList<>()).add(p);
        }
        Set<String> inCatalog = catalog.expectedTopics().stream().map(t -> t.name()).collect(Collectors.toSet());
        List<Map<String, Object>> out = new ArrayList<>();
        for (String t : new TreeSet<>(s.descriptions().keySet())) {
            if (t.startsWith("__")) continue;
            long cur = s.topicBytes().getOrDefault(t, 0L);
            Map<String, Object> a = avg.get(t);
            Double avgBytes = a == null ? null : ((Number) a.get("avg_bytes")).doubleValue();
            int n = a == null ? 0 : ((Number) a.get("n")).intValue();
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("topic", t);
            m.put("inCatalog", inCatalog.contains(t));
            m.put("sizeBytes", cur);
            m.put("records", s.topicEndOffsets().getOrDefault(t, 0L));
            m.put("avg7dBytes", avgBytes == null ? null : Math.round(avgBytes));
            m.put("samples", n);
            m.put("ratio", UsageRules.ratio(cur, avgBytes));
            m.put("surge", UsageRules.surge(cur, avgBytes, n, props.usageMinSamples(), props.usageMinBytes()));
            m.put("trend", trend.getOrDefault(t, List.of()));
            out.add(m);
        }
        return out;
    }
}
