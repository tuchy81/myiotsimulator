package com.myiot.site.console;

import java.util.Map;
import org.springframework.web.bind.annotation.*;

/** D11 드라이버 카탈로그 (B05 (1), INTERFACES §5). 조회만 한다 (viewer). 팩 게시는 bundlectl push-driver (P3 CI). */
@RestController
@RequestMapping("/api")
public class DriverController {
    private final DriverService drivers;

    public DriverController(DriverService drivers) {
        this.drivers = drivers;
    }

    /** 미러의 iiot/edge-driver/* : 버전·ring 태그·driver.yaml 요약·서명 검증 결과·쓰는 엣지 수. refresh=true면 캐시를 건너뛴다. */
    @GetMapping("/drivers")
    public Map<String, Object> list(@RequestParam(defaultValue = "false") boolean refresh) {
        return drivers.list(refresh);
    }

    /** 드라이버 하나: 버전별 driver.yaml 원문, 서명 키, 검사 오류, 쓰는 엣지. */
    @GetMapping("/drivers/{name}")
    public Map<String, Object> detail(@PathVariable String name, @RequestParam(defaultValue = "false") boolean refresh) {
        return drivers.detail(name, refresh);
    }
}
