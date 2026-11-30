package com.myiot.sim;

import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.stereotype.Component;

/** /actuator/health 의 simulator 항목: 엔진 틱이 돌고 있는지와 규모. */
@Component("simulator")
public class SimHealth implements HealthIndicator {
    private final SimRuntime rt;

    public SimHealth(SimRuntime rt) { this.rt = rt; }

    @Override
    public Health health() {
        long since = rt.sinceLastTickMs();
        Health.Builder b = since < 5000 ? Health.up() : Health.down();
        return b.withDetail("plcs", rt.engine().plcs().size())
                .withDetail("tags", rt.engine().totalTags())
                .withDetail("tick", rt.engine().tick())
                .withDetail("tickJitterP95Ms", Math.round(rt.engine().jitterP95() * 10) / 10.0)
                .withDetail("activeFaults", rt.faults().list().size())
                .build();
    }
}
