package com.myiot.site.bridge;

import java.util.Map;
import java.util.Properties;
import java.util.function.Consumer;

/**
 * 리더 선출 (B03). 액티브만 MQTT를 구독하고 STATE를 발행한다.
 * 구현: {@link AlwaysLeader}(single, 인스턴스 1개), {@link KafkaGroupLeaderElector}(kafka, Compose 2개).
 * Kubernetes(Lease) 구현은 이 저장소에 없다(Helm 범위) — bridge.ha.mode=k8s 는 기동 시 거부한다 ({@link LeaderElectorConfig}).
 */
public interface LeaderElector {
    boolean isLeader();

    /** single | kafka | k8s */
    default String mode() { return "single"; }

    /** 리더 여부가 바뀔 때 (순서대로, 별도 스레드에서) 불린다. 등록 시점에 이미 리더면 start()에서 true가 온다. */
    default void addListener(Consumer<Boolean> listener) {}

    /** Kafka 접속 설정이 준비된 뒤 BridgeLifecycle이 부른다. */
    default void start(Properties kafkaCommon) {}

    default void stop() {}

    /** POST /admin/failover. */
    default FailoverResult failover() {
        return new FailoverResult(409, false, "이 설치는 브리지가 단일 인스턴스라 전환 대상이 없습니다 (bridge.ha.mode=" + mode() + ")");
    }

    default Map<String, Object> status() {
        return BridgeEvents.map("mode", mode(), "leader", isLeader());
    }

    record FailoverResult(int httpStatus, boolean ok, String message) {}
}
