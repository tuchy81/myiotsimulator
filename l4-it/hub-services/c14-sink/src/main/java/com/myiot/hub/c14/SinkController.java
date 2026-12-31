package com.myiot.hub.c14;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** C14 조회 API. */
@RestController
@RequestMapping("/api")
public class SinkController {
    private final SinkService svc;
    private final TimeSeriesSink sink;
    private final C14Application.StorageInfo storage;

    public SinkController(SinkService svc, JdbcTimeSeriesSink sink, C14Application.StorageInfo storage) {
        this.svc = svc;
        this.sink = sink;
        this.storage = storage;
    }

    @GetMapping("/overview")
    public Map<String, Object> overview() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("storage", storage.description());
        m.put("rows", sink.count());
        m.put("consumed", svc.consumed.get());
        m.put("upserted", svc.upserted.get());
        m.put("decodeErrors", svc.decodeErrors.get());
        m.put("kafkaConnected", svc.connected());
        return m;
    }

    /** 시계열 조회: 한 자산 키의 [from, to) 구간, 최대 5,000행. */
    @GetMapping("/series")
    public List<Map<String, Object>> series(@RequestParam String assetId, @RequestParam String metricId,
                                            @RequestParam(defaultValue = "0") long from,
                                            @RequestParam(defaultValue = "9223372036854775807") long to,
                                            @RequestParam(defaultValue = "1000") int limit) {
        return sink.query(assetId, metricId, from, to, Math.min(limit, 5000)).stream().map(r -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("tsMs", r.tsMs());
            m.put("value", r.value());
            m.put("quality", r.quality());
            m.put("unit", r.unit());
            m.put("historical", r.historical());
            m.put("sourceMetric", r.sourceMetric());
            return m;
        }).toList();
    }
}
