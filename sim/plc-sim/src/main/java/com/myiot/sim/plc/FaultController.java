package com.myiot.sim.plc;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.*;

/**
 * 장애 주입 API.
 *   POST /faults {"delayMs":2000}                응답 지연
 *   POST /faults {"errorRegisters":["HR40005"]}  해당 주소 읽기 시 ILLEGAL ADDRESS 응답
 *   POST /faults {"disconnectSec":30}            30초간 리스너 중단
 *   DELETE /faults                               지연·오류 해제 (끊긴 리스너는 즉시 재개)
 */
@RestController
@RequestMapping("/faults")
public class FaultController {
    private final ModbusServer server;

    public FaultController(ModbusServer server) {
        this.server = server;
    }

    public record FaultRequest(Long delayMs, List<String> errorRegisters, Long disconnectSec) {}

    @GetMapping
    public Map<String, Object> get() {
        Faults f = server.faults();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("delayMs", f.delayMs);
        m.put("errorRegisters", f.errorAddresses);
        m.put("disconnectedUntil", f.disconnectedUntil);
        return m;
    }

    @PostMapping
    public Map<String, Object> set(@RequestBody FaultRequest r) {
        Faults f = server.faults();
        if (r.delayMs() != null) f.delayMs = r.delayMs();
        if (r.errorRegisters() != null) {
            for (String a : r.errorRegisters()) {
                Address ad = Address.parse(a);
                f.errorAddresses.add(ad.table() + ":" + ad.offset());
            }
        }
        if (r.disconnectSec() != null) server.disconnectFor(r.disconnectSec());
        return get();
    }

    @DeleteMapping
    public Map<String, Object> clear() {
        Faults f = server.faults();
        f.delayMs = 0;
        f.errorAddresses.clear();
        f.disconnectedUntil = 0;
        return get();
    }
}
