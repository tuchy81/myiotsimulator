package com.myiot.site.extadapter;

import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** 관리 API (내부 전용, 콘솔 D9가 읽는다). */
@RestController
public class AdminController {
    private final AdapterService adapter;

    public AdminController(AdapterService adapter) {
        this.adapter = adapter;
    }

    @GetMapping("/admin/status")
    public Map<String, Object> status() {
        return adapter.status();
    }
}
