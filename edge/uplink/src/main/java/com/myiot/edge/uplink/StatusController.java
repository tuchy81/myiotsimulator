package com.myiot.edge.uplink;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class StatusController {
    private final UplinkRuntime runtime;

    public StatusController(UplinkRuntime runtime) {
        this.runtime = runtime;
    }

    @GetMapping("/api/uplink/status")
    public UplinkEngine.Status status() throws Exception {
        return runtime.status();
    }
}
