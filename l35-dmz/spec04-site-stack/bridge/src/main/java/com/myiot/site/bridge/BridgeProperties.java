package com.myiot.site.bridge;

import com.myiot.contracts.IdRules;
import com.myiot.contracts.Topics;
import java.net.URI;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** 브리지 설정 (스펙 04 §3.2 site.yaml의 bridge.*). */
@ConfigurationProperties("bridge")
public record BridgeProperties(
        String site,
        String hostId,
        String mqttUrl,
        String cert,
        String key,
        String ca,
        String adminToken,
        int internalQueueMax,
        long rebirthMinIntervalMs,
        long kafkaOfflineAfterMs,
        long kafkaRecoverAfterMs,
        Kafka kafka,
        Ha ha,
        Uplink uplink) {

    /** packageFile: Kafka 콘솔이 내보낸 접속 패키지 (스펙 00 §6.5). cert·key: auth=mtls일 때 쓰는 PEM. */
    public record Kafka(String packageFile, String cert, String key) {}

    /**
     * 브리지 이중화 (B03). mode: single(인스턴스 1개, 항상 액티브) | kafka(Compose: Kafka 컨슈머 그룹 리더 선출) | k8s(Lease, 미구현).
     * instanceId: 같은 사이트의 두 인스턴스를 구별하는 이름(컨테이너 이름). MQTT Client ID는 두 인스턴스가 같다(bridge-{site}).
     * failoverHoldMs: POST /admin/failover 뒤 그룹에 다시 들어가기까지 기다리는 시간.
     * sessionTimeoutMs·heartbeatMs·maxPollMs: 리더 선출 컨슈머 설정 (B03: 10000·3000·15000).
     */
    public record Ha(String mode, String instanceId, long failoverHoldMs, int sessionTimeoutMs, int heartbeatMs, int maxPollMs) {
        public Ha {
            if (mode == null || mode.isBlank()) mode = "single";
            mode = mode.trim().toLowerCase();
            if (!mode.equals("single") && !mode.equals("kafka") && !mode.equals("k8s"))
                throw new IllegalArgumentException("bridge.ha.mode must be single | kafka | k8s: " + mode);
            if (instanceId == null || instanceId.isBlank()) instanceId = "bridge";
            if (failoverHoldMs <= 0) failoverHoldMs = 15_000;
            if (sessionTimeoutMs <= 0) sessionTimeoutMs = 10_000;
            if (heartbeatMs <= 0) heartbeatMs = 3_000;
            if (maxPollMs <= 0) maxPollMs = 15_000;
        }
    }

    /**
     * 업링크 신뢰성 (B02). ack는 flushMs(1초) 또는 엣지별 maxEntries(1,000건)마다 보낸다.
     * 백필 허가: 사이트 동시 backfillMaxEdges(10)대, 엣지당 backfillBaseKBps(256), Kafka 발행 지연 p95가 boostBelowMs(200) 미만이면
     * backfillBoostKBps(1024)까지. 실시간 지연 p95가 stopAtMs(1000) 이상이면 신규 허가 중단.
     * birthReorderWaitMs: BIRTH 없이 온 DDATA에 Rebirth를 요청하기 전 재정렬 대기(5초).
     */
    public record Uplink(long ackFlushMs, int ackMaxEntries, int backfillMaxEdges, int backfillBaseKBps, int backfillBoostKBps,
                         long backfillBoostBelowMs, long backfillStopAtMs, long birthReorderWaitMs) {
        public Uplink {
            if (ackFlushMs <= 0) ackFlushMs = 1_000;
            if (ackMaxEntries <= 0) ackMaxEntries = 1_000;
            if (backfillMaxEdges <= 0) backfillMaxEdges = 10;
            if (backfillBaseKBps <= 0) backfillBaseKBps = 256;
            if (backfillBoostKBps <= 0) backfillBoostKBps = 1024;
            if (backfillBoostBelowMs <= 0) backfillBoostBelowMs = 200;
            if (backfillStopAtMs <= 0) backfillStopAtMs = 1_000;
            if (birthReorderWaitMs < 0) birthReorderWaitMs = 5_000;
        }

        public static Uplink defaults() {
            return new Uplink(0, 0, 0, 0, 0, 0, 0, 5_000);
        }
    }

    public BridgeProperties {
        IdRules.requireNodeId(site, "BRIDGE_SITE");
        if (hostId == null || hostId.isBlank()) hostId = Topics.Sparkplug.hostId(site);
        if (!hostId.equals(Topics.Sparkplug.hostId(site))) {
            throw new IllegalArgumentException("bridge.hostId must be " + Topics.Sparkplug.hostId(site) + " (스펙 00 §2)");
        }
        if (rebirthMinIntervalMs <= 0) rebirthMinIntervalMs = 60_000;
        if (kafkaOfflineAfterMs <= 0) kafkaOfflineAfterMs = 5_000;
        if (kafkaRecoverAfterMs <= 0) kafkaRecoverAfterMs = 10_000;
        if (internalQueueMax <= 0) internalQueueMax = 50_000;
        if (ha == null) ha = new Ha(null, null, 0, 0, 0, 0);
        if (uplink == null) uplink = Uplink.defaults();
    }

    /** 1차 개발은 site = group_id. */
    public String group() {
        return site;
    }

    public URI mqttUri() {
        return URI.create(mqttUrl);
    }
}
