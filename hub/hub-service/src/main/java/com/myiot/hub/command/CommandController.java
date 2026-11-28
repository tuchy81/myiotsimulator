package com.myiot.hub.command;

import com.myiot.hub.common.AuditLog;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/commands")
public class CommandController {
    private final CommandService svc;

    public CommandController(CommandService svc) {
        this.svc = svc;
    }

    public record KillSwitchReq(String scope, boolean enabled) {}

    public record PolicyReq(String assetId, String metricId, Double min, Double max, Boolean enabled) {}

    @PostMapping
    @PreAuthorize("hasRole('OPERATOR')")
    public Map<String, Object> create(@RequestBody CommandService.CreateReq req) {
        return svc.create(req, AuditLog.currentUser());
    }

    @GetMapping
    public List<Map<String, Object>> list(@RequestParam(required = false) String site, @RequestParam(required = false) String status,
                                          @RequestParam(required = false) Instant from, @RequestParam(required = false) Instant to,
                                          @RequestParam(defaultValue = "100") int limit) {
        return svc.list(site, status, from == null ? null : Timestamp.from(from), to == null ? null : Timestamp.from(to), limit);
    }

    @GetMapping("/{id}")
    public Map<String, Object> get(@PathVariable UUID id) { return svc.get(id); }

    @GetMapping("/kill-switch")
    public List<Map<String, Object>> killSwitches() { return svc.killSwitches(); }

    @PutMapping("/kill-switch")
    @PreAuthorize("hasRole('ADMIN')")
    public Map<String, Object> setKillSwitch(@RequestBody KillSwitchReq r) {
        return svc.setKillSwitch(r.scope() == null ? "GLOBAL" : r.scope(), r.enabled(), AuditLog.currentUser());
    }

    @GetMapping("/write-policy")
    public List<Map<String, Object>> policies() { return svc.writePolicies(); }

    @PutMapping("/write-policy")
    @PreAuthorize("hasRole('ADMIN')")
    public Map<String, Object> upsertPolicy(@RequestBody PolicyReq r) {
        return svc.upsertWritePolicy(r.assetId(), r.metricId(), r.min(), r.max(), r.enabled() == null || r.enabled());
    }

    @GetMapping("/signing-key")
    public Map<String, Object> signingKey() throws Exception { return svc.signingKey(); }
}
