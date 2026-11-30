package com.myiot.kafkaconsole.records;

import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** K8 DLQ·미매핑 (operator 이상). 표본 내보내기는 /api/records/export 를 쓴다. */
@RestController
public class DlqController {
    private final DlqService service;

    public DlqController(DlqService service) {
        this.service = service;
    }

    @GetMapping("/api/dlq/summary")
    public Map<String, Object> dlq(@RequestParam(required = false) String site, @RequestParam(defaultValue = "60") int minutes) {
        return service.summary("dlq", site, minutes);
    }

    @GetMapping("/api/unmapped/summary")
    public Map<String, Object> unmapped(@RequestParam(required = false) String site, @RequestParam(defaultValue = "60") int minutes) {
        return service.summary("unmapped", site, minutes);
    }
}
