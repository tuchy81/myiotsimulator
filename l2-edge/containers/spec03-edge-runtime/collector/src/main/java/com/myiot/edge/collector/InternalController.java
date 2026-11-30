package com.myiot.edge.collector;

import com.myiot.edge.common.InternalApi;
import org.springframework.boot.logging.LogLevel;
import org.springframework.boot.logging.LoggingSystem;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** edge-internal 전용 API: C05가 오류 수·수집 시각을 읽고 섀도 항목(수집 주기, 로그 수준)을 적용한다. */
@RestController
public class InternalController {
    private final CollectorRuntime runtime;
    private final LoggingSystem logging;

    public InternalController(CollectorRuntime runtime, LoggingSystem logging) {
        this.runtime = runtime;
        this.logging = logging;
    }

    @GetMapping(InternalApi.STATS)
    public InternalApi.CollectorStats stats() {
        return runtime.stats();
    }

    @PostMapping(InternalApi.SETTINGS)
    public InternalApi.Settings settings(@RequestBody InternalApi.Settings s) {
        if (s.logLevel() != null) logging.setLogLevel("com.myiot", LogLevel.valueOf(s.logLevel().toUpperCase()));
        runtime.apply(s);
        return s;
    }
}
