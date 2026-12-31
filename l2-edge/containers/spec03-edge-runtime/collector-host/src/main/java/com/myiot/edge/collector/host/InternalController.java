package com.myiot.edge.collector.host;

import com.myiot.edge.common.CollectorApi;
import com.myiot.edge.common.InternalApi;
import org.springframework.boot.logging.LogLevel;
import org.springframework.boot.logging.LoggingSystem;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** edge-internal 전용 API: C05가 장치별 수집 상태를 읽고(INTERFACES §1.4) 섀도 항목을 적용한다. C04는 allowWrite·writeProxy를 본다. */
@RestController
public class InternalController {
    private final HostRuntime runtime;
    private final LoggingSystem logging;

    public InternalController(HostRuntime runtime, LoggingSystem logging) {
        this.runtime = runtime;
        this.logging = logging;
    }

    @GetMapping(InternalApi.STATS)
    public CollectorApi.Stats stats() {
        return runtime.stats();
    }

    @PostMapping(InternalApi.SETTINGS)
    public InternalApi.Settings settings(@RequestBody InternalApi.Settings s) {
        if (s.logLevel() != null) {
            LogLevel l = LogLevel.valueOf(s.logLevel().toUpperCase());
            logging.setLogLevel("com.myiot", l);
            logging.setLogLevel("driver", l);
        }
        runtime.apply(s);
        return s;
    }
}
