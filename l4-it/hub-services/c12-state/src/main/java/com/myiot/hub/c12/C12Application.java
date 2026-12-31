package com.myiot.hub.c12;

import com.myiot.hub.common.DevAuthFilter;
import com.myiot.hub.common.HubWebConfig;
import com.myiot.hub.common.KafkaClients;
import com.myiot.hub.common.KafkaSettings;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.Map;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** C12 장치 상태 (구현 사양서 B09). */
@SpringBootApplication
@EnableConfigurationProperties(KafkaSettings.class)
@Import(HubWebConfig.class)
public class C12Application {
    public static void main(String[] args) {
        SpringApplication.run(C12Application.class, args);
    }

    @Bean StateMachine stateMachine() { return new StateMachine(StateMachine.HEALTH_TIMEOUT_MS); }

    @Bean(initMethod = "start", destroyMethod = "stop")
    StateService stateService(KafkaSettings k, StateMachine sm, MeterRegistry meters) {
        return new StateService(new KafkaClients(k, "c12-state"), sm, meters, System::currentTimeMillis);
    }

    public record MaintenanceRequest(boolean on, String reason) {}

    @RestController
    @RequestMapping("/api")
    static class StateController {
        private final StateService svc;
        private final StateMachine sm;

        StateController(StateService svc, StateMachine sm) {
            this.svc = svc;
            this.sm = sm;
        }

        @GetMapping("/overview") public Map<String, Object> overview() { return svc.overview(); }

        @GetMapping("/state")
        public List<StateRecord> state(@RequestParam(required = false) String site) {
            return sm.snapshot().stream().filter(r -> site == null || site.equals(r.site())).toList();
        }

        /** 점검 표시 켜기·끄기 (operator). 감사: 사유와 사용자 이름을 maintenanceReason 에 남긴다. */
        @PutMapping("/state/{site}/{edge}/maintenance")
        public ResponseEntity<Object> maintenance(@PathVariable String site, @PathVariable String edge, @RequestBody MaintenanceRequest req,
                                                  HttpServletRequest http) throws Exception {
            String reason = (req.reason() == null ? "" : req.reason()) + " (" + DevAuthFilter.actor(http) + ")";
            List<StateRecord> out = svc.maintenance(site, edge, req.on(), reason.trim());
            if (out == null) return ResponseEntity.status(404).body(Map.of("message", "모르는 엣지입니다: " + site + "/" + edge));
            return ResponseEntity.ok(Map.of("changed", out));
        }
    }
}
