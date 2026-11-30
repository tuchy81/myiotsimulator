package com.myiot.contracts;

import java.util.List;

/** 번들 식별 상수 (스펙 00 §8). */
public final class BundleSpec {
    public static final String BUNDLE_REPO = "iiot/edge-bundle";
    public static final String BUNDLE_ARTIFACT_TYPE = "application/vnd.iiot.edge.bundle.v1";
    public static final List<String> RINGS = List.of("ring-5", "ring-25", "ring-100", "ring-cmd");
    public static final String CONFIG_REPO_PREFIX = "iiot/edge-config/";
    public static final String CONFIG_TAG = "current";
    public static final String CONFIG_ARTIFACT_TYPE = "application/vnd.iiot.edge.config.v1";
    public static final String CONFIG_FILE = "edge-config.yaml";
    /** .env에 쓸 수 있는 키 (스펙 00 §9). 엣지 ID는 넣지 않는다. */
    public static final List<String> ENV_KEYS = List.of("IIOT_REGISTRY", "IIOT_BROKER_URL", "COMPOSE_PROFILES",
            "IIOT_JOURNAL_RETAIN_HOURS", "IIOT_JOURNAL_REPLAY_FACTOR", "IIOT_JOURNAL_REWIND_SECONDS", "IIOT_CONTRACT_VER");
    public static final List<String> PROFILES = List.of("core", "cmd", "conn-opcua", "conn-modbus", "conn-lora");

    private BundleSpec() {}

    /** OCI 저장소 이름은 소문자만 허용한다. 엣지 ID를 소문자로 바꿔 쓴다 (iiot/edge-config/weld-edge-012). */
    public static String configRepo(String edgeNodeId) {
        return CONFIG_REPO_PREFIX + edgeNodeId.toLowerCase(java.util.Locale.ROOT);
    }
}
