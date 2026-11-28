package com.myiot.hub.state;

import com.myiot.contracts.payload.DeviceState;
import java.util.List;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/state")
public class StateController {
    private final StateService svc;

    public StateController(StateService svc) {
        this.svc = svc;
    }

    @GetMapping
    public List<DeviceState> all(@RequestParam(required = false) String site) { return svc.all(site); }
}
