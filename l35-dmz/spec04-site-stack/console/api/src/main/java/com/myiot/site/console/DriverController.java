package com.myiot.site.console;

import java.util.Map;
import org.springframework.web.bind.annotation.*;

/**
 * D11 팩 카탈로그 (B05 (1), B16-8, INTERFACES-v2.3 §3). 조회만 한다 (viewer).
 * 팩 게시는 bundlectl push-driver·push-cmdlink (P3 CI). 수집 드라이버와 명령 링크를 따로 보여 준다.
 */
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

    /** 드라이버 하나: 버전별 driver.yaml 원문, 스키마 표, 서명 키, 검사 오류, 쓰는 엣지. */
    @GetMapping("/drivers/{name}")
    public Map<String, Object> detail(@PathVariable String name, @RequestParam(defaultValue = "false") boolean refresh) {
        return drivers.detail(name, refresh);
    }

    /** 미러의 iiot/edge-cmdlink/* : 버전·ring 태그·cmdlink.yaml 요약·서명(드라이버 서명 키, D-7)·종류 검사·쓰는 엣지 수. */
    @GetMapping("/cmdlinks")
    public Map<String, Object> cmdlinks(@RequestParam(defaultValue = "false") boolean refresh) {
        return drivers.list(DriverCatalog.Kind.CMDLINK, refresh);
    }

    /** 명령 링크 하나: 버전별 cmdlink.yaml 원문, 스키마 표, 검사 오류, 쓰는 엣지. */
    @GetMapping("/cmdlinks/{name}")
    public Map<String, Object> cmdlink(@PathVariable String name, @RequestParam(defaultValue = "false") boolean refresh) {
        return drivers.detail(DriverCatalog.Kind.CMDLINK, name, refresh);
    }
}
