package com.myiot.edge.health;

import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** 디버깅용: 마지막으로 낸 local/v1/sys의 metrics. */
@RestController
public class DebugController {
    private final HealthRuntime runtime;

    public DebugController(HealthRuntime runtime) {
        this.runtime = runtime;
    }

    @GetMapping("/api/health/sys")
    public Map<String, Object> sys() {
        return runtime.lastSys();
    }
}
