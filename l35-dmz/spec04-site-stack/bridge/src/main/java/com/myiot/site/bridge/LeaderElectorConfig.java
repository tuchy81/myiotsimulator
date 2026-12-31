package com.myiot.site.bridge;

import com.myiot.contracts.KafkaTopics;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** bridge.ha.mode에 따라 리더 선출 구현을 고른다 (B03). */
@Configuration
public class LeaderElectorConfig {
    @Bean
    public LeaderElector leaderElector(BridgeProperties props, BridgeEvents events, MeterRegistry meters) {
        LeaderElector le = switch (props.ha().mode()) {
            case "kafka" -> new KafkaGroupLeaderElector(KafkaTopics.bridgeLeader(props.site()), "bridge-" + props.site() + "-leader",
                    props.ha(), events);
            case "k8s" -> throw new IllegalStateException(
                    "bridge.ha.mode=k8s: Kubernetes Lease 리더 선출은 이 저장소에 구현되어 있지 않습니다(Helm 범위). single 또는 kafka를 쓰세요");
            default -> new AlwaysLeader();
        };
        meters.gauge("iiot.bridge.leader", le, l -> l.isLeader() ? 1 : 0);
        return le;
    }
}
