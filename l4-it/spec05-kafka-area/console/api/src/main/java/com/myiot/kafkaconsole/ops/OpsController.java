package com.myiot.kafkaconsole.ops;

import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 운영 조작 (스펙 05 §6.6, admin 전용, 사유 필수)과 키 흐름 추적 (§6.7, operator).
 * 조작은 영향 범위를 먼저 보여주고 확인 토큰(confirmToken)을 받아야 실행한다. 토큰 없이 부르면 409 CONFIRM_REQUIRED.
 */
@RestController
public class OpsController {
    private final OffsetResetService offsets;
    private final PurgeService purge;
    private final RetireService retire;
    private final TraceService trace;

    public OpsController(OffsetResetService offsets, PurgeService purge, RetireService retire, TraceService trace) {
        this.offsets = offsets;
        this.purge = purge;
        this.retire = retire;
        this.trace = trace;
    }

    /** 오프셋 재설정 미리 보기 (영향 건수). 멤버가 있는 그룹과 bridge-* 그룹은 409. */
    @PostMapping("/api/groups/{id}/offsets/preview")
    public Map<String, Object> preview(@PathVariable String id, @RequestBody OffsetResetService.Request body) throws Exception {
        return offsets.preview(id, body);
    }

    /** 오프셋 재설정 (reason, 미리 보기의 confirmToken). */
    @PostMapping("/api/groups/{id}/offsets/reset")
    public Map<String, Object> reset(@PathVariable String id, @RequestBody OffsetResetService.Request body) throws Exception {
        return offsets.reset(id, body);
    }

    /** DLQ 레코드 삭제 (site, before, reason). iiot.dlq.* 만. */
    @PostMapping("/api/dlq/purge")
    public Map<String, Object> purgeDlq(@RequestBody PurgeService.Request body) throws Exception {
        return purge.purge("dlq", body);
    }

    /** 미매핑 레코드 삭제 (site, before, reason). iiot.unmapped.* 만. */
    @PostMapping("/api/unmapped/purge")
    public Map<String, Object> purgeUnmapped(@RequestBody PurgeService.Request body) throws Exception {
        return purge.purge("unmapped", body);
    }

    /** 폐기 엣지의 birth 키 정리 (reason). 그 엣지의 lifecycle 에 7일 이상 사건이 없을 때만. */
    @PostMapping("/api/edges/{site}/{edge}/retire")
    public Map<String, Object> retire(@PathVariable String site, @PathVariable String edge, @RequestBody RetireService.Request body) throws Exception {
        return retire.retire(site, edge, body);
    }

    /** 키 흐름 추적 (site, key = 엣지 또는 엣지/장치). 메트릭 이름과 값은 돌려주지 않는다. */
    @GetMapping("/api/trace")
    public Map<String, Object> trace(@RequestParam String site, @RequestParam String key) throws Exception {
        return trace.trace(site, key);
    }
}
