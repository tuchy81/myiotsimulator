package com.myiot.hub.registry;

import java.util.List;
import java.util.Map;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/registry")
public class RegistryController {
    private final RegistryService svc;

    public RegistryController(RegistryService svc) {
        this.svc = svc;
    }

    public record SiteReq(String siteCode, String name, String brokerEndpoint, String status) {}

    public record EdgeReq(String edgeNodeId, String siteCode, String description, String status) {}

    public record DeviceReq(String deviceId, String protocol, String description) {}

    public record CertReq(RegistryService.CertKind kind, String siteCode, String edgeNodeId) {}

    @GetMapping("/sites")
    public List<Map<String, Object>> sites() { return svc.sites(); }

    @GetMapping("/sites/{code}")
    public Map<String, Object> site(@PathVariable String code) { return svc.site(code); }

    @PostMapping("/sites")
    @PreAuthorize("hasRole('ADMIN')")
    public Map<String, Object> createSite(@RequestBody SiteReq r) { return svc.createSite(r.siteCode(), r.name(), r.brokerEndpoint()); }

    @PutMapping("/sites/{code}")
    @PreAuthorize("hasRole('ADMIN')")
    public Map<String, Object> updateSite(@PathVariable String code, @RequestBody SiteReq r) {
        return svc.updateSite(code, r.name(), r.brokerEndpoint(), r.status());
    }

    @PostMapping("/sites/{code}/provision")
    @PreAuthorize("hasRole('ADMIN')")
    public List<TopicProvisioner.Result> provision(@PathVariable String code) { return svc.provision(code); }

    @GetMapping("/edges")
    public List<Map<String, Object>> edges(@RequestParam(required = false) String site) { return svc.edges(site); }

    @GetMapping("/edges/{id}")
    public Map<String, Object> edge(@PathVariable String id) { return svc.edge(id); }

    @PostMapping("/edges")
    @PreAuthorize("hasRole('ADMIN')")
    public Map<String, Object> createEdge(@RequestBody EdgeReq r) { return svc.createEdge(r.edgeNodeId(), r.siteCode(), r.description()); }

    @PutMapping("/edges/{id}")
    @PreAuthorize("hasRole('ADMIN')")
    public Map<String, Object> updateEdge(@PathVariable String id, @RequestBody EdgeReq r) { return svc.updateEdge(id, r.description(), r.status()); }

    @PostMapping("/edges/{id}/retire")
    @PreAuthorize("hasRole('ADMIN')")
    public Map<String, Object> retireEdge(@PathVariable String id) { return svc.updateEdge(id, null, "RETIRED"); }

    @GetMapping("/devices")
    public List<Map<String, Object>> devices(@RequestParam(required = false) String edge) { return svc.devices(edge); }

    @PostMapping("/edges/{edge}/devices")
    @PreAuthorize("hasRole('ADMIN')")
    public Map<String, Object> createDevice(@PathVariable String edge, @RequestBody DeviceReq r) {
        return svc.createDevice(edge, r.deviceId(), r.protocol(), r.description());
    }

    @PostMapping("/devices/{edge}/{device}/approve")
    @PreAuthorize("hasRole('ADMIN')")
    public Map<String, Object> approve(@PathVariable String edge, @PathVariable String device) {
        return svc.setDeviceStatus(edge, device, "REGISTERED");
    }

    @PostMapping("/devices/{edge}/{device}/retire")
    @PreAuthorize("hasRole('ADMIN')")
    public Map<String, Object> retireDevice(@PathVariable String edge, @PathVariable String device) {
        return svc.setDeviceStatus(edge, device, "RETIRED");
    }

    @GetMapping("/certs")
    public List<Map<String, Object>> certs(@RequestParam(required = false) String site) { return svc.certs(site); }

    @PostMapping("/certs")
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<byte[]> issue(@RequestBody CertReq r) throws Exception {
        RegistryService.Bundle b = svc.issue(r.kind(), r.siteCode(), r.edgeNodeId());
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType("application/zip"))
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename(b.filename()).build().toString())
                .body(b.zip());
    }

    @PostMapping("/certs/{serial}/revoke")
    @PreAuthorize("hasRole('ADMIN')")
    public Map<String, Boolean> revoke(@PathVariable String serial) {
        svc.revokeCert(serial);
        return Map.of("ok", true);
    }
}
