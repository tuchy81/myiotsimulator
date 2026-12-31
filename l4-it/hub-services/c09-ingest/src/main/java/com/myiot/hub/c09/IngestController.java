package com.myiot.hub.c09;

import com.myiot.hub.common.StdCodec;
import com.myiot.contracts.std.StdRecord;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** C09 조회·운영 API. */
@RestController
@RequestMapping("/api")
public class IngestController {
    private final IngestService svc;
    private final LatestCache latest;

    public IngestController(IngestService svc, LatestCache latest) {
        this.svc = svc;
        this.latest = latest;
    }

    @GetMapping("/overview")
    public Map<String, Object> overview() {
        Map<String, Object> m = svc.overview();
        m.put("latestValues", latest.size());
        return m;
    }

    /** 현재값 캐시 (is_historical 값 제외). */
    @GetMapping("/latest")
    public List<Map<String, Object>> latest() {
        return latest.all().stream().map(IngestController::view).toList();
    }

    static Map<String, Object> view(StdRecord r) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("assetId", r.getAssetId());
        m.put("metricId", r.getMetricId());
        m.put("tsMs", r.getTsMs());
        m.put("value", StdCodec.value(r));
        m.put("quality", r.getQuality());
        m.put("unit", r.getUnit());
        m.put("site", r.getSite());
        m.put("edgeNodeId", r.getEdgeNodeId());
        m.put("deviceId", r.getDeviceId());
        m.put("sourceMetric", r.getSourceMetric());
        return m;
    }

    /** 바인딩 다시 읽기 (operator). 보통은 iiot.registry.change 로 자동. */
    @PostMapping("/bindings/reload")
    public Map<String, Object> reload() throws Exception {
        return Map.of("bindings", svc.reloadBindings());
    }

    /** 미매핑 수동 재처리 (operator). source 를 주면 "site/edge/device/tag" 하나만, 없으면 지금 바인딩이 있는 전부. */
    @PostMapping("/reprocess")
    public Map<String, Object> reprocess(@RequestParam(required = false) String source) throws Exception {
        svc.reloadBindings();
        svc.triggerReprocess(source == null ? k -> true : source::equals, "수동 " + (source == null ? "전체" : source))
                .get(120, java.util.concurrent.TimeUnit.SECONDS);
        return svc.overview();
    }
}
