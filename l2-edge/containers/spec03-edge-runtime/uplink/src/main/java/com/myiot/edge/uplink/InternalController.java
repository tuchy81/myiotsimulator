package com.myiot.edge.uplink;

import com.myiot.edge.common.InternalApi;
import org.springframework.boot.logging.LogLevel;
import org.springframework.boot.logging.LoggingSystem;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** edge-internal 전용 API: C05가 저널 지표를 읽고 로그 수준을 바꾼다. 디버깅용 상태 조회도 여기 둔다. */
@RestController
public class InternalController {
    private final UplinkRuntime runtime;
    private final LoggingSystem logging;

    public InternalController(UplinkRuntime runtime, LoggingSystem logging) {
        this.runtime = runtime;
        this.logging = logging;
    }

    @GetMapping(InternalApi.STATS)
    public InternalApi.JournalStats stats() {
        return runtime.stats();
    }

    @PostMapping(InternalApi.SETTINGS)
    public InternalApi.Settings settings(@RequestBody InternalApi.Settings s) {
        if (s.logLevel() != null) logging.setLogLevel("com.myiot", LogLevel.valueOf(s.logLevel().toUpperCase()));
        return s;
    }

    @GetMapping("/api/uplink/status")
    public UplinkEngine.Status status() throws Exception {
        return runtime.status();
    }
}
