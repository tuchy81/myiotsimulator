package com.myiot.edge.cmd;

import com.myiot.edge.common.InternalApi;
import java.util.List;
import java.util.Map;
import org.springframework.boot.logging.LogLevel;
import org.springframework.boot.logging.LoggingSystem;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** edge-internal 전용 API. 섀도로 바꿀 수 있는 것은 로그 수준뿐이다 (신뢰 키·화이트리스트·로컬 스위치는 바꾸지 않는다, 스펙 03 §9). */
@RestController
public class InternalController {
    private final CmdRuntime runtime;
    private final LoggingSystem logging;

    public InternalController(CmdRuntime runtime, LoggingSystem logging) {
        this.runtime = runtime;
        this.logging = logging;
    }

    @GetMapping(InternalApi.STATS)
    public InternalApi.CmdStats stats() {
        return runtime.stats();
    }

    @PostMapping(InternalApi.SETTINGS)
    public InternalApi.Settings settings(@RequestBody InternalApi.Settings s) {
        if (s.logLevel() != null) logging.setLogLevel("com.myiot", LogLevel.valueOf(s.logLevel().toUpperCase()));
        return s;
    }

    @GetMapping("/api/cmd/history")
    public List<Map<String, Object>> history() throws Exception {
        return runtime.history(100);
    }
}
