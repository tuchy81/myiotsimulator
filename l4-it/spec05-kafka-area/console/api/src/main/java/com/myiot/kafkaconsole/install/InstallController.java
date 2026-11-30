package com.myiot.kafkaconsole.install;

import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

/** K1 설치 점검 (admin). */
@RestController
public class InstallController {
    private final InstallService service;

    public InstallController(InstallService service) {
        this.service = service;
    }

    /** 클러스터 연결, 브로커 수, 설정 기준 충족 여부, 카탈로그 적용 상태. */
    @GetMapping("/api/install/check")
    public Map<String, Object> check() {
        return service.check();
    }

    /** 초기 설정 마법사의 '카탈로그 최초 적용'. */
    @PostMapping("/api/install/apply")
    public Map<String, Object> apply() throws Exception {
        return service.apply();
    }
}
