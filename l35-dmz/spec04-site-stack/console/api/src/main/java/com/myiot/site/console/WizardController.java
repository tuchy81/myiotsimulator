package com.myiot.site.console;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.Map;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

/** D1 설치 점검 (스펙 04 §3.3, §8.4). */
@RestController
@RequestMapping("/api")
public class WizardController {
    private final WizardService wizard;

    public WizardController(WizardService wizard) {
        this.wizard = wizard;
    }

    @GetMapping("/wizard")
    public Map<String, Object> state() { return wizard.state(); }

    @PostMapping("/preflight/run")
    public Map<String, Object> preflight(Authentication auth) {
        wizard.run("preflight", auth.getName());
        return wizard.state();
    }

    @PostMapping("/postflight/run")
    public Map<String, Object> postflight(Authentication auth) {
        wizard.run("postflight", auth.getName());
        return wizard.state();
    }

    @PostMapping("/wizard/steps/{step}/run")
    public Map<String, Object> step(@PathVariable String step, Authentication auth) {
        wizard.run(step, auth.getName());
        return wizard.state();
    }

    @PostMapping("/wizard/run")
    public Map<String, Object> runAll(Authentication auth) {
        wizard.runFromFirstFailed(auth.getName());
        return wizard.state();
    }

    @GetMapping("/kafka/package")
    public Map<String, Object> kafkaPackage() { return wizard.packageView(); }

    @PostMapping("/kafka/package")
    public Map<String, Object> importPackage(@RequestBody JsonNode body, Authentication auth) { return wizard.importPackage(body, auth.getName()); }
}
